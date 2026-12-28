package com.fluia.planning;

import static com.fluia.engine.Money.ZERO;

import com.fluia.engine.Amortization;
import com.fluia.engine.CardProjection;
import com.fluia.engine.CardPurchase;
import com.fluia.engine.CashFlow;
import com.fluia.ledger.AccountRepository;
import com.fluia.ledger.AccountRow;
import com.fluia.ledger.AccountService;
import com.fluia.ledger.AccountType;
import com.fluia.shared.Member;
import com.fluia.shared.Dates;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.format.TextStyle;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Collectors;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

/** Reúne ingresos esperados, compromisos, cuotas y tarjetas sin contar dos veces la misma salida. */
@Service
public class CashFlowService {
    public record Result(CashFlow.Projection projection, BigDecimal reserved, List<String> notes) {}

    private record Purchase(UUID accountId, LocalDate date, BigDecimal amount, int installments) {}

    private final AccountRepository accounts;
    private final RecurringService recurring;
    private record Child(UUID id, UUID parentId) {}

    private final BudgetService budgets;
    private final JdbcClient db;

    CashFlowService(AccountRepository accounts, RecurringService recurring, BudgetService budgets, JdbcClient db) { this.accounts = accounts; this.recurring = recurring; this.budgets = budgets; this.db = db; }

    public Result project(Member m, int days) { return project(m, days, false); }

    /** withBudget agrega lo que queda por gastar del presupuesto y no está ya programado como recurrente. */
    public Result project(Member m, int days, boolean withBudget) {
        LocalDate today = m.today(), to = today.plusDays(days);
        List<AccountRow> all = accounts.active(m);
        Map<UUID, AccountRow> byId = all.stream().collect(Collectors.toMap(AccountRow::id, a -> a));
        List<CashFlow.Event> events = new ArrayList<>();
        List<String> notes = new ArrayList<>();
        BigDecimal opening = all.stream().filter(a -> !a.type().debt()).map(AccountRow::available).reduce(ZERO, BigDecimal::add);
        BigDecimal reserved = all.stream().map(AccountRow::reserved).reduce(ZERO, BigDecimal::add);

        // Una deuda con obligación recurrente vinculada se proyecta por esa obligación.
        var linked = recurring.list(m).stream().filter(r -> r.active() && r.debtAccountId() != null).map(RecurringService.Item::debtAccountId).collect(Collectors.toSet());
        Map<UUID, BigDecimal> debtLeft = new HashMap<>();
        all.forEach(a -> debtLeft.put(a.id(), a.debt()));

        // El último extracto manda sobre el pago estimado de ese período.
        for (AccountRow a : all) if (a.statementOpen(today)) {
            boolean late = a.statementDue().isBefore(today);
            if (!a.statementDue().isAfter(to))
                events.add(new CashFlow.Event(late ? today : a.statementDue(), "Pago " + a.name(), "OBLIGATION", a.statementPending().negate(), late ? "Venció el " + Dates.day(a.statementDue()) + " y sigue pendiente" : "Valor del extracto"));
            debtLeft.merge(a.id(), a.statementPending().negate(), BigDecimal::add);
        }

        Map<UUID, Optional<Amortization.Plan>> plans = new HashMap<>();
        for (var due : recurring.dues(m, to)) {
            AccountRow billed = due.debtAccountId() == null ? null : byId.get(due.debtAccountId());
            if (billed != null && billed.statementCut() != null && due.dueDate().isAfter(billed.statementCut()) && !due.dueDate().isAfter(billed.statementCut().plusMonths(1))) continue;
            if (due.amount().signum() == 0) { notes.add("«" + due.name() + "» no tiene valor definido y no entra en la proyección"); continue; }
            LocalDate date = due.dueDate().isBefore(today) ? today : due.dueDate();
            String assumption = due.overdue() ? "Venció el " + Dates.day(due.dueDate()) + " y sigue pendiente" : due.needsReview() ? "Valor por confirmar" : null;
            BigDecimal amount = due.kind() == RecurringService.Kind.INCOME ? due.amount() : due.amount().negate();
            if (due.debtAccountId() != null) {
                // No se proyecta pagar más de lo que se debe.
                AccountRow debt = byId.get(due.debtAccountId());
                if (debt != null && debt.type() == AccountType.CREDIT_CARD) {
                    BigDecimal pay = due.amount().min(debtLeft.get(debt.id()));
                    debtLeft.merge(debt.id(), pay.negate(), BigDecimal::add);
                    if (pay.signum() == 0) continue;
                    amount = pay.negate();
                } else if (debt != null) {
                    if (debt.debt().signum() == 0) continue;
                    var plan = plans.computeIfAbsent(debt.id(), k -> plan(debt, today)).orElse(null);
                    YearMonth month = YearMonth.from(due.dueDate()), end = plan == null ? null : YearMonth.from(plan.endDate());
                    if (end != null && month.isAfter(end)) continue;
                    if (month.equals(end)) amount = due.amount().min(plan.rows().getLast().totalPaid()).negate();
                }
            }
            AccountRow source = due.accountId() == null ? null : byId.get(due.accountId());
            if (due.kind() == RecurringService.Kind.EXPENSE && source != null && source.type() == AccountType.CREDIT_CARD) {
                if (source.dueDay() == null) { notes.add("«" + source.name() + "» no tiene día de pago: «" + due.name() + "» no se proyecta"); continue; }
                date = CardPurchase.dueDateFor(date, source.cutDay() == null ? source.dueDay() : source.cutDay(), source.dueDay());
                assumption = "Se paga con la tarjeta " + source.name();
                if (date.isAfter(to)) continue;
            }
            events.add(new CashFlow.Event(date, due.name(), due.kind().name(), amount, assumption));
        }

        var purchases = db.sql("SELECT from_account_id account_id,effective_date date,amount,installments FROM txn WHERE household_id=? AND status='POSTED' AND type='EXPENSE' AND installments>1")
                .param(m.householdId()).query(Purchase.class).list().stream().collect(Collectors.groupingBy(Purchase::accountId));
        for (AccountRow a : all) {
            if (!a.type().debt() || debtLeft.get(a.id()).signum() == 0 || linked.contains(a.id())) continue;
            if (a.type() == AccountType.LOAN) loan(a, today, to, events, notes);
            else card(a, debtLeft.get(a.id()), purchases.getOrDefault(a.id(), List.of()), today, to, events, notes);
        }
        if (withBudget) budget(m, today, to, events, notes);
        if (reserved.signum() > 0) notes.add("El dinero reservado en bolsillos no se cuenta como disponible");
        return new Result(CashFlow.project(opening, today, to, events), reserved, notes.stream().distinct().toList());
    }

    private void budget(Member m, LocalDate today, LocalDate to, List<CashFlow.Event> events, List<String> notes) {
        Map<UUID, UUID> parents = db.sql("SELECT id,parent_id FROM category WHERE household_id=? AND parent_id IS NOT NULL").param(m.householdId()).query(Child.class).list().stream().collect(Collectors.toMap(Child::id, Child::parentId));
        var dues = recurring.dues(m, YearMonth.from(to).atEndOfMonth()).stream().filter(d -> d.kind() == RecurringService.Kind.EXPENSE && d.categoryId() != null).toList();
        List<YearMonth> missing = new ArrayList<>();
        boolean any = false;
        for (YearMonth month = YearMonth.from(today); !month.atDay(1).isAfter(to); month = month.plusMonths(1)) {
            YearMonth current = month;
            var rows = budgets.month(m, month).rows();
            if (rows.isEmpty()) { missing.add(month); continue; }
            any = true;
            var household = rows.stream().filter(r -> r.userId() == null).map(BudgetService.Row::categoryId).collect(Collectors.toSet());
            var all = rows.stream().map(BudgetService.Row::categoryId).collect(Collectors.toSet());
            // El presupuesto del hogar incluye los individuales, y el de un grupo incluye sus subcategorías.
            var used = rows.stream().filter(r -> (r.userId() == null || !household.contains(r.categoryId())) && !household.contains(parents.get(r.categoryId()))).toList();
            Map<UUID, BigDecimal> left = new LinkedHashMap<>();
            Map<UUID, String> names = new HashMap<>();
            for (var r : used) { left.merge(r.categoryId(), r.remaining().max(ZERO), BigDecimal::add); names.put(r.categoryId(), r.category()); }
            for (var d : dues) if (YearMonth.from(d.dueDate()).equals(current)) {
                UUID key = all.contains(d.categoryId()) && left.containsKey(d.categoryId()) ? d.categoryId() : parents.get(d.categoryId());
                if (key != null) left.computeIfPresent(key, (k, v) -> v.subtract(d.amount()).max(ZERO));
            }
            left.values().removeIf(v -> v.signum() == 0);
            BigDecimal total = left.values().stream().reduce(ZERO, BigDecimal::add);
            if (total.signum() == 0) continue;
            String detail = "Lo que queda de " + left.keySet().stream().map(names::get).sorted().collect(Collectors.joining(", "));
            // Se reparte por semanas para que un faltante a mitad de mes no quede oculto.
            LocalDate start = month.atDay(1).isBefore(today) ? today : month.atDay(1), end = month.atEndOfMonth();
            long span = ChronoUnit.DAYS.between(start, end) + 1;
            BigDecimal before = ZERO;
            for (LocalDate week = start; !week.isAfter(end); week = week.plusDays(7)) {
                LocalDate last = week.plusDays(6).isAfter(end) ? end : week.plusDays(6);
                LocalDate until = last.isAfter(to) ? to : last;
                if (until.isBefore(week)) break;
                BigDecimal upTo = total.multiply(BigDecimal.valueOf(ChronoUnit.DAYS.between(start, until) + 1)).divide(BigDecimal.valueOf(span), 2, RoundingMode.HALF_UP);
                events.add(new CashFlow.Event(until, "Gastos del presupuesto", "BUDGET", before.subtract(upTo), detail));
                before = upTo;
            }
        }
        if (any && !missing.isEmpty()) notes.add("Sin presupuesto para " + missing.stream().map(CashFlowService::name).collect(Collectors.joining(", ")) + ": en esos meses solo cuentan los recurrentes y las deudas");
    }

    private static String name(YearMonth m) { return m.getMonth().getDisplayName(TextStyle.FULL, Locale.of("es", "CO")) + " de " + m.getYear(); }

    private static Optional<Amortization.Plan> plan(AccountRow a, LocalDate today) {
        try { return Optional.of(AccountService.schedule(a, today)); } catch (IllegalArgumentException e) { return Optional.empty(); }
    }

    private static void loan(AccountRow a, LocalDate today, LocalDate to, List<CashFlow.Event> events, List<String> notes) {
        try {
            for (var row : AccountService.schedule(a, today).rows()) {
                if (row.dueDate().isAfter(to)) break;
                boolean late = row.dueDate().isBefore(today);
                events.add(new CashFlow.Event(late ? today : row.dueDate(), "Cuota " + a.name(), "OBLIGATION", row.totalPaid().negate(), late ? "Venció el " + Dates.day(row.dueDate()) + " y no tiene pago registrado" : null));
            }
        } catch (IllegalArgumentException e) { notes.add(a.name() + ": " + e.getMessage()); }
    }

    private static void card(AccountRow a, BigDecimal debt, List<Purchase> purchases, LocalDate today, LocalDate to, List<CashFlow.Event> events, List<String> notes) {
        if (a.dueDay() == null) { notes.add("«" + a.name() + "» no tiene día de pago: su deuda no aparece en la proyección"); return; }
        String assumption = a.plannedPayment() != null && a.plannedPayment().signum() > 0 ? "Según tu pago mensual previsto, sin intereses futuros" : "Cuotas registradas y pago total del resto";
        var list = purchases.stream().map(p -> new CardProjection.Purchase(p.date(), p.amount(), p.installments())).toList();
        LocalDate from = AccountService.nextDue(a, today);
        if (a.statementOpen(today)) from = a.statementDue().plusDays(15); // ese pago ya se contó con el extracto
        for (var p : CardProjection.project(debt, list, a.monthlyRate(), a.cutDay(), a.dueDay(), a.plannedPayment(), from.isAfter(today) ? from : today, to))
            events.add(new CashFlow.Event(p.date(), "Pago " + a.name(), "OBLIGATION", p.total().negate(), assumption));
    }
}
