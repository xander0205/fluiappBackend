package com.fluia.planning;

import static com.fluia.engine.Money.ZERO;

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
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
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
    private final JdbcClient db;

    CashFlowService(AccountRepository accounts, RecurringService recurring, JdbcClient db) { this.accounts = accounts; this.recurring = recurring; this.db = db; }

    public Result project(Member m, int days) {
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

        for (var due : recurring.dues(m, to)) {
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
            if (!a.type().debt() || a.debt().signum() == 0 || linked.contains(a.id())) continue;
            if (a.type() == AccountType.LOAN) loan(a, today, to, events, notes);
            else card(a, purchases.getOrDefault(a.id(), List.of()), today, to, events, notes);
        }
        if (reserved.signum() > 0) notes.add("El dinero reservado en bolsillos no se cuenta como disponible");
        return new Result(CashFlow.project(opening, today, to, events), reserved, notes.stream().distinct().toList());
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

    private static void card(AccountRow a, List<Purchase> purchases, LocalDate today, LocalDate to, List<CashFlow.Event> events, List<String> notes) {
        if (a.dueDay() == null) { notes.add("«" + a.name() + "» no tiene día de pago: su deuda no aparece en la proyección"); return; }
        String assumption = a.plannedPayment() != null && a.plannedPayment().signum() > 0 ? "Según tu pago mensual previsto, sin intereses futuros" : "Cuotas registradas y pago total del resto";
        var list = purchases.stream().map(p -> new CardProjection.Purchase(p.date(), p.amount(), p.installments())).toList();
        LocalDate from = AccountService.nextDue(a, today);
        for (var p : CardProjection.project(a.debt(), list, a.monthlyRate(), a.cutDay(), a.dueDay(), a.plannedPayment(), from.isAfter(today) ? from : today, to))
            events.add(new CashFlow.Event(p.date(), "Pago " + a.name(), "OBLIGATION", p.total().negate(), assumption));
    }
}
