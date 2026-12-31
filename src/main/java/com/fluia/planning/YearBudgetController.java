package com.fluia.planning;

import static com.fluia.engine.Money.ZERO;

import com.fluia.engine.Amortization;
import com.fluia.engine.Money;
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
     * estimated: lo pagado más lo que falta según el presupuesto. card: paga una tarjeta, así que no suma en el total. endDate: último día en que se repite, si lo tiene.
     */
    record Commitment(UUID id, RecurringService.Kind kind, String name, String detail, boolean active, boolean card, LocalDate endDate, BigDecimal budgeted, BigDecimal actual, BigDecimal difference, BigDecimal change,
                      BigDecimal changePercent, BigDecimal estimated, List<Cell> cells) {}

    /** own: lo que definió la persona, o null. fixed: lo que suman sus recurrentes. budget: el mayor de los dos. */
    record CategoryCell(int month, BigDecimal budget, BigDecimal own, BigDecimal actual, BigDecimal fixed) {}
    record CategoryYear(UUID id, String name, BigDecimal budgeted, BigDecimal actual, BigDecimal difference, BigDecimal estimated, List<CategoryCell> cells) {}

    /** Cada parte de un mes. La suma de las partes de un tipo es su total. */
    record Line(RecurringService.Kind kind, String name, List<String> includes, BigDecimal budget, BigDecimal actual) {}

    /** cardBudget: pagos previstos a tarjetas. No se suman porque cubren compras que ya cuentan como gasto. */
    record MonthTotal(int month, BigDecimal incomeBudget, BigDecimal incomeActual, BigDecimal expenseBudget, BigDecimal expenseActual, BigDecimal debtBudget, BigDecimal debtActual, BigDecimal cardBudget, List<Line> lines) {}

    /**
     * currentMonth: 0 si el año no ha empezado y 12 si ya terminó. loanDebt: deuda de créditos estimada al 31 de diciembre de este año, null si ya pasó.
     * staleLoans: antes de que empiece el año, créditos con valores guardados que ya no coinciden con su deuda y su cuota.
     */
    record Year(int year, int currentMonth, BigDecimal expenseDifference, BigDecimal expenseEstimated, List<MonthTotal> months, List<Commitment> commitments, List<CategoryYear> categories, BigDecimal loanDebt, int staleLoans) {}

    private record Paid(UUID recurringId, LocalDate dueDate, String status, BigDecimal amount, BigDecimal interest, BigDecimal insurance) {}
    private record Cost(LocalDate month, UUID categoryId, BigDecimal amount) {}
    private record Other(LocalDate month, String type, BigDecimal amount) {}

    private final JdbcClient db;
    private final RecurringService recurring;
    private final BudgetService budgets;
    private final CommitmentBudget plan;
    private final AccountRepository accounts;

    YearBudgetService(JdbcClient db, RecurringService recurring, BudgetService budgets, CommitmentBudget plan, AccountRepository accounts) { this.plan = plan; this.accounts = accounts; this.db = db; this.recurring = recurring; this.budgets = budgets; }

    /** Ingresos y pagos de créditos registrados sin un recurrente. Los pagos de tarjetas no se cuentan: cubren compras que ya son gasto. */
    private Map<String, BigDecimal> others(Member m, int year) {
        return db.sql("""
                SELECT date_trunc('month',t.effective_date)::date AS month,t.type,sum(t.amount) amount FROM txn t JOIN account a ON a.id=coalesce(t.from_account_id,t.to_account_id) LEFT JOIN account d ON d.id=t.to_account_id
                WHERE t.household_id=? AND t.status='POSTED' AND (t.type='INCOME' OR t.type='DEBT_PAYMENT' AND d.type<>'CREDIT_CARD') AND (NOT a.is_private OR a.owner_id=?) AND t.effective_date BETWEEN ? AND ?
                  AND NOT EXISTS (SELECT 1 FROM recurring_occurrence o WHERE o.txn_id=t.id) GROUP BY 1,2""")
                .params(m.householdId(), m.userId(), LocalDate.of(year, 1, 1), LocalDate.of(year, 12, 31)).query(Other.class).list().stream().collect(Collectors.toMap(o -> o.type() + o.month().getMonthValue(), Other::amount));
    }

    /** Intereses, seguros y cargos pagados con las cuotas de créditos. Ya van en el pago de la deuda; no se repiten como gasto. */
    private Map<YearMonth, Cost> debtCosts(Member m, int year) {
        return db.sql("""
                SELECT date_trunc('month',r.effective_date)::date AS month,r.category_id,sum(r.amount) amount FROM v_result r JOIN txn t ON t.id=r.txn_id JOIN account a ON a.id=r.account_id JOIN account d ON d.id=t.to_account_id
                WHERE r.household_id=? AND t.type='DEBT_PAYMENT' AND d.type<>'CREDIT_CARD' AND (NOT a.is_private OR a.owner_id=?) AND r.effective_date BETWEEN ? AND ? GROUP BY 1,2""")
                .params(m.householdId(), m.userId(), LocalDate.of(year, 1, 1), LocalDate.of(year, 12, 31)).query(Cost.class).list().stream().collect(Collectors.toMap(c -> YearMonth.from(c.month()), c -> c));
    }

    Year year(Member m, int year) {
        LocalDate today = m.today();
        int current = year < today.getYear() ? 12 : year > today.getYear() ? 0 : today.getMonthValue();
        var saved = plan.saved(m, year);
        // Se lee también el año anterior para comparar enero con diciembre.
        var paid = db.sql("""
                SELECT o.recurring_id,o.due_date,o.status,t.amount,t.interest,t.insurance FROM recurring_occurrence o JOIN recurring r ON r.id=o.recurring_id LEFT JOIN txn t ON t.id=o.txn_id AND t.status='POSTED'
                WHERE r.household_id=? AND o.due_date BETWEEN ? AND ? ORDER BY o.due_date""").params(m.householdId(), LocalDate.of(year - 1, 1, 1), LocalDate.of(year, 12, 31))
                .query(Paid.class).list().stream().collect(Collectors.groupingBy(Paid::recurringId));
        var payoffs = plan.payoffs(m);
        var cards = accounts.active(m).stream().filter(a -> a.type() == AccountType.CREDIT_CARD).map(AccountRow::id).collect(Collectors.toSet());
        int stale = 0;
        List<Commitment> commitments = new ArrayList<>();
        var items = recurring.list(m);
        for (var r : items) {
            BigDecimal[] own = saved.getOrDefault(r.id(), new BigDecimal[13]);
            var payments = paid.getOrDefault(r.id(), List.of());
            boolean relevant = false, changed = false;
            BigDecimal budgeted = ZERO, actual = ZERO, difference = null, estimated = ZERO;
            List<Cell> cells = new ArrayList<>();
            for (int n = 1; n <= 12; n++) {
                YearMonth month = YearMonth.of(year, n);
                var due = CommitmentBudget.dates(r, month, payoffs);
                // Una fecha omitida que ya no es un cobro, porque cambió el día de pago, no cuenta como cuota de ese mes.
                var here = payments.stream().filter(p -> YearMonth.from(p.dueDate()).equals(month) && (p.amount() != null || due.isEmpty() || due.contains(p.dueDate()))).toList();
                var done = here.stream().filter(p -> p.amount() != null).toList();
                int expected = Math.max(due.size(), here.size());
                BigDecimal sum = done.stream().map(Paid::amount).reduce(ZERO, BigDecimal::add), budget = CommitmentBudget.of(r, month, saved, payoffs);
                Status status = expected == 0 ? Status.NONE : here.size() >= expected ? done.isEmpty() ? Status.SKIPPED : Status.PAID : !here.isEmpty() ? Status.PARTIAL
                        : due.getLast().isBefore(today) ? Status.LATE : Status.PENDING;
                changed |= own[n] != null && own[n].compareTo(CommitmentBudget.expected(r, month, payoffs)) != 0;
                boolean settled = status == Status.PAID || status == Status.SKIPPED;
                estimated = estimated.add(settled ? sum : Money.orZero(budget).max(sum));
                if (budget != null) {
                    budgeted = budgeted.add(budget);
                    if (settled) difference = Money.orZero(difference).add(sum).subtract(budget);
                }
                actual = actual.add(sum);
                relevant |= budget != null || expected > 0;
                cells.add(new Cell(n, budget, here.isEmpty() ? null : sum, done.stream().map(Paid::interest).reduce(ZERO, BigDecimal::add), done.stream().map(Paid::insurance).reduce(ZERO, BigDecimal::add), status));
            }
            if (!relevant) continue;
            if (current == 0 && r.active() && changed && payoffs.containsKey(r.debtAccountId())) stale++;
            var last = payments.stream().filter(p -> p.amount() != null).toList();
            BigDecimal change = last.size() < 2 || last.getLast().dueDate().getYear() != year ? null : last.getLast().amount().subtract(last.get(last.size() - 2).amount());
            commitments.add(new Commitment(r.id(), r.kind(), r.name(), r.debtAccount() != null ? r.debtAccount() : r.category(), r.active(), r.debtAccountId() != null && cards.contains(r.debtAccountId()), r.endDate(), budgeted, actual, difference, change,
                    change == null ? null : Money.percent(change, last.get(last.size() - 2).amount()), estimated, cells));
        }

        var parents = budgets.parents(m);
        var others = others(m, year);
        Map<UUID, String> names = new LinkedHashMap<>();
        Map<UUID, CategoryCell[]> grid = new HashMap<>();
        var costs = debtCosts(m, year);
        List<MonthTotal> months = new ArrayList<>();
        BigDecimal expenseDifference = ZERO, expenseEstimated = ZERO;
        for (int n = 1; n <= 12; n++) {
            YearMonth ym = YearMonth.of(year, n);
            var month = budgets.full(m, ym, BudgetService.fixed(ym, items, saved, payoffs), parents);
            Cost cost = costs.get(ym);
            // Si la persona presupuestó los costos financieros como categoría, se respetan allí.
            boolean apart = cost != null && month.rows().stream().noneMatch(r -> r.categoryId() != null && r.categoryId().equals(cost.categoryId()));
            BigDecimal spent = apart ? month.spent().subtract(cost.amount()) : month.spent();
            for (var row : month.rows()) {
                if (row.userId() != null) continue; // los individuales se ven en la vista del mes
                names.put(row.categoryId(), row.category());
                grid.computeIfAbsent(row.categoryId(), k -> new CategoryCell[12])[n - 1] = new CategoryCell(n, row.amount(), row.own(), row.spent(), row.fixed());
            }
            if (n <= current) expenseDifference = expenseDifference.add(spent).subtract(month.budgeted());
            expenseEstimated = expenseEstimated.add(estimate(n, year < today.getYear() ? 13 : current, month.budgeted(), spent));
            List<Line> lines = new ArrayList<>();
            commitments(lines, commitments, RecurringService.Kind.INCOME, n, others.get("INCOME" + n), "Otros ingresos");
            for (var row : month.rows()) if (row.counted())
                lines.add(new Line(RecurringService.Kind.EXPENSE, row.userName() == null ? row.category() : row.category() + ", " + row.userName(), row.includes(), row.amount(), row.spent()));
            BigDecimal rest = apart ? month.unbudgeted().subtract(cost.amount()) : month.unbudgeted();
            if (rest.signum() > 0) lines.add(new Line(RecurringService.Kind.EXPENSE, "Gastos sin presupuesto", List.of(), ZERO, rest));
            commitments(lines, commitments, RecurringService.Kind.OBLIGATION, n, others.get("DEBT_PAYMENT" + n), "Otros pagos a créditos");
            BigDecimal cardBudget = ZERO;
            for (var c : commitments) if (c.card()) cardBudget = cardBudget.add(Money.orZero(c.cells().get(n - 1).budget()));
            months.add(new MonthTotal(n, sum(lines, RecurringService.Kind.INCOME, true), sum(lines, RecurringService.Kind.INCOME, false), month.budgeted(), spent,
                    sum(lines, RecurringService.Kind.OBLIGATION, true), sum(lines, RecurringService.Kind.OBLIGATION, false), cardBudget, lines));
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
        return new Year(year, current, expenseDifference, expenseEstimated, months, commitments, categories, year >= today.getYear() ? debtAt(payoffs, LocalDate.of(year, 12, 31), m) : null, stale);
    }

    private BigDecimal debtAt(Map<UUID, CommitmentBudget.Payoff> payoffs, LocalDate cut, Member m) {
        BigDecimal total = ZERO;
        for (AccountRow a : accounts.active(m)) if (a.type() == AccountType.LOAN) {
            var plan = payoffs.containsKey(a.id()) ? payoffs.get(a.id()).plan() : null;
            total = total.add(plan == null ? a.debt() : plan.rows().stream().filter(r -> !r.dueDate().isAfter(cut)).reduce((x, y) -> y).map(Amortization.Row::closing).orElse(a.debt()));
        }
        return total;
    }

    /** Antes de que empiece el año, quita los valores guardados de los créditos para que sigan la deuda y la cuota de hoy. */
    @Transactional
    int refreshLoans(Member m, int year) {
        if (year <= m.today().getYear()) throw ApiException.invalid("El presupuesto de " + year + " ya empezó. Cambia el compromiso que necesites");
        var payoffs = plan.payoffs(m);
        int count = 0;
        for (var r : recurring.list(m)) if (r.active() && r.debtAccountId() != null && payoffs.containsKey(r.debtAccountId())) {
            db.sql("DELETE FROM recurring_budget WHERE recurring_id=? AND month BETWEEN ? AND ?").params(r.id(), LocalDate.of(year, 1, 1), LocalDate.of(year, 12, 1)).update();
            count++;
        }
        return count;
    }

    /** Mes cerrado: lo gastado. Mes en curso: lo mayor entre gasto y presupuesto. Mes futuro: el presupuesto. */
    private static BigDecimal estimate(int month, int current, BigDecimal budget, BigDecimal actual) { return month < current ? actual : month == current ? actual.max(budget) : budget; }

    private static BigDecimal sum(List<Line> lines, RecurringService.Kind kind, boolean budget) { return lines.stream().filter(l -> l.kind() == kind).map(budget ? Line::budget : Line::actual).reduce(ZERO, BigDecimal::add); }

    private static void commitments(List<Line> lines, List<Commitment> list, RecurringService.Kind kind, int month, BigDecimal others, String othersName) {
        for (var c : list) if (c.kind() == kind && !c.card()) {
            Cell cell = c.cells().get(month - 1);
            if (cell.budget() != null || cell.actual() != null) lines.add(new Line(kind, c.name(), List.of(), Money.orZero(cell.budget()), Money.orZero(cell.actual())));
        }
        if (others != null) lines.add(new Line(kind, othersName, List.of(), ZERO, others));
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
            else if (!CommitmentBudget.dates(r, month, Map.of()).isEmpty())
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
