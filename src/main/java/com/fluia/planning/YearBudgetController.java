package com.fluia.planning;

import static com.fluia.engine.Money.ZERO;

import com.fluia.engine.Amortization;
import com.fluia.engine.Money;
import com.fluia.engine.Recurrence;
import com.fluia.ledger.AccountRepository;
import com.fluia.ledger.AccountRow;
import com.fluia.ledger.AccountService;
import com.fluia.ledger.AccountType;
import com.fluia.shared.Access;
import com.fluia.shared.ApiException;
import com.fluia.shared.Member;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Digits;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.PositiveOrZero;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/households/{hid}/budgets/years/{year}")
class YearBudgetController {
    /** amount nulo quita el presupuesto de esos meses. */
    record Range(@NotNull UUID id, @Min(1) @Max(12) int fromMonth, @Min(1) @Max(12) int toMonth, @PositiveOrZero @Digits(integer = 15, fraction = 2) BigDecimal amount) {}

    private final Access access;
    private final YearBudgetService service;

    YearBudgetController(Access access, YearBudgetService service) { this.access = access; this.service = service; }

    private static int valid(int year) { if (year < 2000 || year > 2100) throw ApiException.invalid("El año no es válido"); return year; }

    @GetMapping YearBudgetService.Year get(@PathVariable UUID hid, @PathVariable int year) { return service.year(access.view(hid), valid(year)); }
    @PostMapping("/from-recurring") int fromRecurring(@PathVariable UUID hid, @PathVariable int year) { return service.fromRecurring(access.edit(hid), valid(year)); }
    @PostMapping("/refresh-loans") int refreshLoans(@PathVariable UUID hid, @PathVariable int year) { return service.refreshLoans(access.edit(hid), valid(year)); }
    @PostMapping("/copy-categories") int copy(@PathVariable UUID hid, @PathVariable int year) { return service.copyCategories(access.edit(hid), valid(year)); }
    @PutMapping("/recurring") void recurring(@PathVariable UUID hid, @PathVariable int year, @Valid @RequestBody Range r) { service.saveRecurring(access.edit(hid), valid(year), r); }
    @PutMapping("/category") void category(@PathVariable UUID hid, @PathVariable int year, @Valid @RequestBody Range r) { service.saveCategory(access.edit(hid), valid(year), r); }
}

/** Presupuesto de un año completo: cada compromiso y cada categoría contra lo que se pagó. */
@Service
class YearBudgetService {
    enum Status { NONE, PENDING, LATE, PARTIAL, SKIPPED, PAID }

    record Cell(int month, BigDecimal budget, BigDecimal actual, BigDecimal interest, BigDecimal insurance, Status status) {}

    /**
     * difference: pagado menos presupuestado, solo en meses ya pagados. change: último pago menos el anterior.
     * estimated: lo pagado más lo que falta según el presupuesto o, si no hay, según el valor del recurrente.
     */
    record Commitment(UUID id, RecurringService.Kind kind, String name, String detail, boolean active, BigDecimal budgeted, BigDecimal actual, BigDecimal difference, BigDecimal change,
                      BigDecimal changePercent, BigDecimal estimated, List<Cell> cells) {}

    /** fixed: lo que suman los recurrentes presupuestados de la categoría; el presupuesto debe incluirlos. */
    record CategoryCell(int month, BigDecimal budget, BigDecimal actual, BigDecimal fixed) {}
    record CategoryYear(UUID id, String name, BigDecimal budgeted, BigDecimal actual, BigDecimal difference, BigDecimal estimated, List<CategoryCell> cells) {}

    record MonthTotal(int month, BigDecimal incomeBudget, BigDecimal incomeActual, BigDecimal expenseBudget, BigDecimal expenseActual, BigDecimal debtBudget, BigDecimal debtActual) {}

    /**
     * currentMonth: 0 si el año no ha empezado y 12 si ya terminó. missing: recurrentes con meses sin presupuestar.
     * Antes de que empiece el año: loanDebt es la deuda de créditos estimada al 31 de diciembre anterior y staleLoans, los créditos cuyo presupuesto ya no coincide con ella.
     */
    record Year(int year, int currentMonth, int missing, BigDecimal expenseDifference, BigDecimal expenseEstimated, List<MonthTotal> months, List<Commitment> commitments, List<CategoryYear> categories, BigDecimal loanDebt, int staleLoans) {}

    private record Plan(UUID recurringId, LocalDate month, BigDecimal amount) {}
    private record Paid(UUID recurringId, LocalDate dueDate, String status, BigDecimal amount, BigDecimal interest, BigDecimal insurance) {}
    private record Cost(LocalDate month, UUID categoryId, BigDecimal amount) {}
    private record Parent(UUID id, UUID parentId) {}

    private final JdbcClient db;
    private final RecurringService recurring;
    private final BudgetService budgets;
    private final AccountRepository accounts;

    YearBudgetService(JdbcClient db, RecurringService recurring, BudgetService budgets, AccountRepository accounts) { this.accounts = accounts; this.db = db; this.recurring = recurring; this.budgets = budgets; }

    private Map<UUID, BigDecimal[]> plans(Member m, int year) {
        Map<UUID, BigDecimal[]> result = new HashMap<>();
        for (Plan p : db.sql("SELECT b.* FROM recurring_budget b JOIN recurring r ON r.id=b.recurring_id WHERE r.household_id=? AND b.month BETWEEN ? AND ?")
                .params(m.householdId(), LocalDate.of(year, 1, 1), LocalDate.of(year, 12, 1)).query(Plan.class).list())
            result.computeIfAbsent(p.recurringId(), k -> new BigDecimal[13])[p.month().getMonthValue()] = p.amount();
        return result;
    }

    private Map<UUID, UUID> parents(Member m) {
        return db.sql("SELECT id,parent_id FROM category WHERE household_id=? AND parent_id IS NOT NULL").param(m.householdId()).query(Parent.class).list().stream().collect(Collectors.toMap(Parent::id, Parent::parentId));
    }

    /** Intereses, seguros y cargos pagados con las cuotas. Ya van en el pago de la deuda; no se repiten como gasto. */
    private Map<YearMonth, Cost> debtCosts(Member m, int year) {
        return db.sql("""
                SELECT date_trunc('month',r.effective_date)::date AS month,r.category_id,sum(r.amount) amount FROM v_result r JOIN txn t ON t.id=r.txn_id JOIN account a ON a.id=r.account_id
                WHERE r.household_id=? AND t.type='DEBT_PAYMENT' AND (NOT a.is_private OR a.owner_id=?) AND r.effective_date BETWEEN ? AND ? GROUP BY 1,2""")
                .params(m.householdId(), m.userId(), LocalDate.of(year, 1, 1), LocalDate.of(year, 12, 31)).query(Cost.class).list().stream().collect(Collectors.toMap(c -> YearMonth.from(c.month()), c -> c));
    }

    /** Mes en que termina de pagarse un crédito con la deuda y la cuota de hoy, y el valor de ese último pago. */
    private record Payoff(YearMonth month, BigDecimal last, Amortization.Plan plan) {}

    private Map<UUID, Payoff> payoffs(Member m) {
        Map<UUID, Payoff> result = new HashMap<>();
        for (AccountRow a : accounts.active(m)) if (a.type() == AccountType.LOAN) {
            if (a.debt().signum() == 0) { result.put(a.id(), new Payoff(YearMonth.from(m.today()).minusMonths(1), ZERO, null)); continue; }
            try {
                var plan = AccountService.schedule(a, m.today());
                result.put(a.id(), new Payoff(YearMonth.from(plan.endDate()), plan.rows().getLast().totalPaid(), plan));
            } catch (IllegalArgumentException e) { /* la cuota no alcanza: se presupuesta sin fecha final */ }
        }
        return result;
    }

    /** Cobros del mes; un crédito deja de tenerlos cuando se termina de pagar. */
    private static List<LocalDate> dates(RecurringService.Item r, YearMonth month, Map<UUID, Payoff> payoffs) {
        Payoff end = r.debtAccountId() == null ? null : payoffs.get(r.debtAccountId());
        return end != null && month.isAfter(end.month()) ? List.of() : dates(r, month);
    }

    /** Valor estimado del mes. El último pago de un crédito solo cubre lo que falte. */
    private static BigDecimal amount(RecurringService.Item r, YearMonth month, int times, Map<UUID, Payoff> payoffs) {
        BigDecimal value = r.amount().multiply(BigDecimal.valueOf(times));
        Payoff end = r.debtAccountId() == null ? null : payoffs.get(r.debtAccountId());
        return end != null && end.plan() != null && month.equals(end.month()) ? value.min(end.last()) : value;
    }

    private static List<LocalDate> dates(RecurringService.Item r, YearMonth month) { return Recurrence.between(r.startDate(), r.endDate(), r.frequency(), month.atDay(1), month.atEndOfMonth()); }

    Year year(Member m, int year) {
        LocalDate today = m.today();
        int current = year < today.getYear() ? 12 : year > today.getYear() ? 0 : today.getMonthValue();
        var plans = plans(m, year);
        // Se lee también el año anterior para comparar enero con diciembre.
        var paid = db.sql("""
                SELECT o.recurring_id,o.due_date,o.status,t.amount,t.interest,t.insurance FROM recurring_occurrence o JOIN recurring r ON r.id=o.recurring_id LEFT JOIN txn t ON t.id=o.txn_id AND t.status='POSTED'
                WHERE r.household_id=? AND o.due_date BETWEEN ? AND ? ORDER BY o.due_date""").params(m.householdId(), LocalDate.of(year - 1, 1, 1), LocalDate.of(year, 12, 31))
                .query(Paid.class).list().stream().collect(Collectors.groupingBy(Paid::recurringId));
        var payoffs = payoffs(m);
        int missing = 0, stale = 0;
        List<Commitment> commitments = new ArrayList<>();
        var items = recurring.list(m);
        for (var r : items) {
            BigDecimal[] plan = plans.getOrDefault(r.id(), new BigDecimal[13]);
            var payments = paid.getOrDefault(r.id(), List.of());
            boolean gap = false, relevant = false, changed = false, defined = false;
            BigDecimal budgeted = ZERO, actual = ZERO, difference = null, estimated = ZERO;
            List<Cell> cells = new ArrayList<>();
            for (int n = 1; n <= 12; n++) {
                YearMonth month = YearMonth.of(year, n);
                var here = payments.stream().filter(p -> YearMonth.from(p.dueDate()).equals(month)).toList();
                var done = here.stream().filter(p -> p.amount() != null).toList();
                var due = r.active() ? dates(r, month, payoffs) : List.<LocalDate>of();
                int expected = Math.max(due.size(), here.size());
                BigDecimal sum = done.stream().map(Paid::amount).reduce(ZERO, BigDecimal::add), budget = plan[n];
                Status status = expected == 0 ? Status.NONE : here.size() >= expected ? done.isEmpty() ? Status.SKIPPED : Status.PAID : !here.isEmpty() ? Status.PARTIAL
                        : due.getLast().isBefore(today) ? Status.LATE : Status.PENDING;
                BigDecimal planned = budget != null ? budget : amount(r, month, due.size(), payoffs);
                defined |= budget != null;
                changed |= Money.orZero(budget).compareTo(amount(r, month, due.size(), payoffs)) != 0;
                boolean settled = status == Status.PAID || status == Status.SKIPPED;
                estimated = estimated.add(settled ? sum : planned.max(sum));
                if (budget != null) {
                    budgeted = budgeted.add(budget);
                    if (settled) difference = Money.orZero(difference).add(sum).subtract(budget);
                } else if (!due.isEmpty() && r.amount().signum() > 0) gap = true;
                actual = actual.add(sum);
                relevant |= budget != null || expected > 0;
                cells.add(new Cell(n, budget, here.isEmpty() ? null : sum, done.stream().map(Paid::interest).reduce(ZERO, BigDecimal::add), done.stream().map(Paid::insurance).reduce(ZERO, BigDecimal::add), status));
            }
            if (!relevant) continue;
            if (gap && !(current == 0 && defined && payoffs.containsKey(r.debtAccountId()))) missing++;
            if (current == 0 && r.active() && defined && changed && payoffs.containsKey(r.debtAccountId())) stale++;
            var last = payments.stream().filter(p -> p.amount() != null).toList();
            BigDecimal change = last.size() < 2 || last.getLast().dueDate().getYear() != year ? null : last.getLast().amount().subtract(last.get(last.size() - 2).amount());
            commitments.add(new Commitment(r.id(), r.kind(), r.name(), r.debtAccount() != null ? r.debtAccount() : r.category(), r.active(), budgeted, actual, difference, change,
                    change == null ? null : Money.percent(change, last.get(last.size() - 2).amount()), estimated, cells));
        }

        var parents = parents(m);
        Map<UUID, String> names = new LinkedHashMap<>();
        Map<UUID, CategoryCell[]> grid = new HashMap<>();
        var costs = debtCosts(m, year);
        List<MonthTotal> months = new ArrayList<>();
        BigDecimal expenseDifference = ZERO, expenseEstimated = ZERO;
        for (int n = 1; n <= 12; n++) {
            int at = n;
            var month = budgets.month(m, YearMonth.of(year, n));
            Cost cost = costs.get(YearMonth.of(year, n));
            // Si la persona presupuestó los costos financieros como categoría, se respetan allí.
            BigDecimal spent = cost == null || month.rows().stream().anyMatch(r -> r.categoryId().equals(cost.categoryId())) ? month.spent() : month.spent().subtract(cost.amount());
            for (var row : month.rows()) {
                if (row.userId() != null) continue; // los individuales se ven en la vista del mes
                names.put(row.categoryId(), row.category());
                BigDecimal fixed = items.stream().filter(r -> r.kind() == RecurringService.Kind.EXPENSE && r.categoryId() != null && (r.categoryId().equals(row.categoryId()) || row.categoryId().equals(parents.get(r.categoryId()))))
                        .map(r -> plans.getOrDefault(r.id(), new BigDecimal[13])[at]).map(Money::orZero).reduce(ZERO, BigDecimal::add);
                grid.computeIfAbsent(row.categoryId(), k -> new CategoryCell[12])[n - 1] = new CategoryCell(n, row.amount(), row.spent(), fixed);
            }
            if (n <= current) expenseDifference = expenseDifference.add(spent).subtract(month.budgeted());
            expenseEstimated = expenseEstimated.add(estimate(n, year < today.getYear() ? 13 : current, month.budgeted(), spent));
            months.add(new MonthTotal(n, sum(commitments, RecurringService.Kind.INCOME, n, true), sum(commitments, RecurringService.Kind.INCOME, n, false), month.budgeted(), spent,
                    sum(commitments, RecurringService.Kind.OBLIGATION, n, true), sum(commitments, RecurringService.Kind.OBLIGATION, n, false)));
        }
        List<CategoryYear> categories = names.entrySet().stream().map(e -> {
            BigDecimal budgeted = ZERO, actual = ZERO, difference = ZERO, estimated = ZERO;
            List<CategoryCell> cells = new ArrayList<>();
            for (CategoryCell c : grid.get(e.getKey())) if (c != null) {
                budgeted = budgeted.add(c.budget()); actual = actual.add(c.actual());
                if (c.month() <= current) difference = difference.add(c.actual()).subtract(c.budget());
                estimated = estimated.add(estimate(c.month(), year < today.getYear() ? 13 : current, c.budget(), c.actual()));
                cells.add(c);
            }
            return new CategoryYear(e.getKey(), e.getValue(), budgeted, actual, difference, estimated, cells);
        }).sorted(java.util.Comparator.comparing(CategoryYear::name, String.CASE_INSENSITIVE_ORDER)).toList();
        return new Year(year, current, missing, expenseDifference, expenseEstimated, months, commitments, categories, current == 0 ? debtAt(payoffs, LocalDate.of(year - 1, 12, 31), m) : null, stale);
    }

    private BigDecimal debtAt(Map<UUID, Payoff> payoffs, LocalDate cut, Member m) {
        BigDecimal total = ZERO;
        for (AccountRow a : accounts.active(m)) if (a.type() == AccountType.LOAN) {
            var plan = payoffs.containsKey(a.id()) ? payoffs.get(a.id()).plan() : null;
            total = total.add(plan == null ? a.debt() : plan.rows().stream().filter(r -> !r.dueDate().isAfter(cut)).reduce((x, y) -> y).map(Amortization.Row::closing).orElse(a.debt()));
        }
        return total;
    }

    /** Antes de que empiece el año, vuelve a estimar los créditos con la deuda y la cuota de hoy. Empezado el año, el presupuesto queda fijo para comparar. */
    @Transactional
    int refreshLoans(Member m, int year) {
        if (year <= m.today().getYear()) throw ApiException.invalid("El presupuesto de " + year + " ya empezó. Cambia el compromiso que necesites");
        var payoffs = payoffs(m);
        int count = 0;
        for (var r : recurring.list(m)) if (r.active() && r.debtAccountId() != null && payoffs.containsKey(r.debtAccountId())) {
            db.sql("DELETE FROM recurring_budget WHERE recurring_id=? AND month BETWEEN ? AND ?").params(r.id(), LocalDate.of(year, 1, 1), LocalDate.of(year, 12, 1)).update();
            fill(r, year, payoffs);
            count++;
        }
        return count;
    }

    @Transactional
    void fillOne(Member m, UUID id, int year) { fill(recurring.get(m, id), year, payoffs(m)); }

    private void fill(RecurringService.Item r, int year, Map<UUID, Payoff> payoffs) {
        for (int n = 1; n <= 12; n++) {
            YearMonth month = YearMonth.of(year, n);
            int times = dates(r, month, payoffs).size();
            if (times > 0) db.sql("INSERT INTO recurring_budget (recurring_id,month,amount) VALUES (?,?,?) ON CONFLICT DO NOTHING").params(r.id(), month.atDay(1), amount(r, month, times, payoffs)).update();
        }
    }

    /** Mes cerrado: lo gastado. Mes en curso: lo mayor entre gasto y presupuesto. Mes futuro: el presupuesto. */
    private static BigDecimal estimate(int month, int current, BigDecimal budget, BigDecimal actual) { return month < current ? actual : month == current ? actual.max(budget) : budget; }

    private static BigDecimal sum(List<Commitment> list, RecurringService.Kind kind, int month, boolean budget) {
        return list.stream().filter(c -> c.kind() == kind).map(c -> c.cells().get(month - 1)).map(c -> Money.orZero(budget ? c.budget() : c.actual())).reduce(ZERO, BigDecimal::add);
    }

    /** Completa los meses sin presupuesto con el valor de cada recurrente. Nunca cambia un valor ya definido. */
    @Transactional
    int fromRecurring(Member m, int year) {
        var plans = plans(m, year);
        var parents = parents(m);
        var payoffs = payoffs(m);
        Map<YearMonth, Map<UUID, BigDecimal>> byCategory = new HashMap<>();
        int added = 0;
        for (var r : recurring.list(m)) {
            if (!r.active() || r.amount().signum() == 0) continue;
            boolean any = false;
            for (int n = 1; n <= 12; n++) {
                YearMonth month = YearMonth.of(year, n);
                int times = dates(r, month, payoffs).size();
                BigDecimal value = plans.getOrDefault(r.id(), new BigDecimal[13])[n];
                if (value == null) {
                    if (times == 0) continue;
                    value = amount(r, month, times, payoffs);
                    any |= db.sql("INSERT INTO recurring_budget (recurring_id,month,amount) VALUES (?,?,?) ON CONFLICT DO NOTHING").params(r.id(), month.atDay(1), value).update() > 0;
                }
                // Un recurrente privado no se suma al presupuesto que ve todo el hogar.
                if (r.kind() == RecurringService.Kind.EXPENSE && r.categoryId() != null && !r.isPrivate()) byCategory.computeIfAbsent(month, k -> new HashMap<>()).merge(r.categoryId(), value, BigDecimal::add);
            }
            if (any) added++;
        }
        for (var month : byCategory.entrySet()) {
            var defined = budgets.month(m, month.getKey()).rows().stream().filter(r -> r.userId() == null).map(BudgetService.Row::categoryId).collect(Collectors.toSet());
            for (var c : month.getValue().entrySet())
                if (!defined.contains(c.getKey()) && !defined.contains(parents.get(c.getKey()))) budgets.save(m.householdId(), month.getKey(), c.getKey(), null, c.getValue());
        }
        return added;
    }

    @Transactional
    int copyCategories(Member m, int year) {
        return db.sql("INSERT INTO budget (household_id,month,category_id,user_id,amount) SELECT household_id,(month + interval '1 year')::date,category_id,user_id,amount FROM budget WHERE household_id=? AND month BETWEEN ? AND ? ON CONFLICT DO NOTHING")
                .params(m.householdId(), LocalDate.of(year - 1, 1, 1), LocalDate.of(year - 1, 12, 1)).update();
    }

    @Transactional
    void saveRecurring(Member m, int year, YearBudgetController.Range range) {
        check(range);
        var r = recurring.get(m, range.id());
        int saved = 0;
        for (int n = range.fromMonth(); n <= range.toMonth(); n++) {
            YearMonth month = YearMonth.of(year, n);
            if (range.amount() == null) saved += db.sql("DELETE FROM recurring_budget WHERE recurring_id=? AND month=?").params(r.id(), month.atDay(1)).update();
            else if (!dates(r, month).isEmpty())
                saved += db.sql("INSERT INTO recurring_budget (recurring_id,month,amount) VALUES (?,?,?) ON CONFLICT (recurring_id,month) DO UPDATE SET amount=excluded.amount").params(r.id(), month.atDay(1), range.amount()).update();
        }
        if (saved == 0 && range.amount() != null) throw ApiException.invalid("«" + r.name() + "» no tiene cobros en esos meses");
    }

    @Transactional
    void saveCategory(Member m, int year, YearBudgetController.Range range) {
        check(range);
        for (int n = range.fromMonth(); n <= range.toMonth(); n++) {
            YearMonth month = YearMonth.of(year, n);
            if (range.amount() == null) db.sql("DELETE FROM budget WHERE household_id=? AND month=? AND category_id=? AND user_id IS NULL").params(m.householdId(), month.atDay(1), range.id()).update();
            else budgets.save(m.householdId(), month, range.id(), null, range.amount());
        }
    }

    private static void check(YearBudgetController.Range r) { if (r.toMonth() < r.fromMonth()) throw ApiException.invalid("El mes final es anterior al inicial"); }
}
