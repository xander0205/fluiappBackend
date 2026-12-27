package com.fluia.insight;

import static com.fluia.engine.Money.ZERO;

import com.fluia.engine.CashFlow;
import com.fluia.engine.Money;
import com.fluia.ledger.AccountRepository;
import com.fluia.ledger.AccountRow;
import com.fluia.planning.CashFlowService;
import com.fluia.shared.Member;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

@Service
public class InsightService {
    public record MonthFlow(YearMonth month, BigDecimal income, BigDecimal expense, BigDecimal balance) {}
    public record CategoryTotal(UUID categoryId, String category, BigDecimal amount, BigDecimal percent, BigDecimal previous) {}
    public record Totals(BigDecimal income, BigDecimal expense, BigDecimal balance) {}
    public record Liquidity(BigDecimal book, BigDecimal reserved, BigDecimal available) {}
    public record NetWorth(LocalDate date, BigDecimal cash, BigDecimal assets, BigDecimal debts, BigDecimal net) {}
    /** committedPercent: obligaciones y gastos programados de los próximos 30 días sobre los ingresos esperados. */
    public record Outlook(BigDecimal expectedIncome, BigDecimal obligations, BigDecimal scheduledExpenses, BigDecimal committedPercent, BigDecimal debtPercent, BigDecimal closing, CashFlow.Deficit firstDeficit, List<String> notes) {}
    public record Dashboard(LocalDate from, LocalDate to, Totals current, Totals previous, Liquidity liquidity, BigDecimal debt, BigDecimal cardDebt, NetWorth netWorth, Outlook outlook, List<CategoryTotal> categories, List<MonthFlow> trend) {}
    public record DebtMonth(YearMonth month, BigDecimal principal, BigDecimal interest, BigDecimal insurance, BigDecimal fees) {}

    private static final String RESULTS = " FROM v_result r JOIN account a ON a.id=r.account_id LEFT JOIN category c ON c.id=r.category_id LEFT JOIN category p ON p.id=c.parent_id"
            + " WHERE r.household_id=:h AND (NOT a.is_private OR a.owner_id=:uid) AND r.effective_date BETWEEN :from AND :to";

    private final JdbcClient db;
    private final AccountRepository accounts;
    private final CashFlowService cashFlow;

    InsightService(JdbcClient db, AccountRepository accounts, CashFlowService cashFlow) { this.db = db; this.accounts = accounts; this.cashFlow = cashFlow; }

    private JdbcClient.StatementSpec results(String select, String tail, Member m, LocalDate from, LocalDate to) {
        return db.sql(select + RESULTS + tail).param("h", m.householdId()).param("uid", m.userId()).param("from", from).param("to", to);
    }

    public Totals totals(Member m, LocalDate from, LocalDate to) {
        return results("SELECT coalesce(sum(r.amount) FILTER (WHERE r.kind='INCOME'),0) income, coalesce(sum(r.amount) FILTER (WHERE r.kind='EXPENSE'),0) expense,"
                + " coalesce(sum(CASE r.kind WHEN 'INCOME' THEN r.amount ELSE -r.amount END),0) balance", "", m, from, to).query(Totals.class).single();
    }

    public List<MonthFlow> monthly(Member m, YearMonth from, YearMonth to) {
        record Raw(LocalDate month, BigDecimal income, BigDecimal expense) {}
        var found = results("SELECT date_trunc('month',r.effective_date)::date AS month, coalesce(sum(r.amount) FILTER (WHERE r.kind='INCOME'),0) income, coalesce(sum(r.amount) FILTER (WHERE r.kind='EXPENSE'),0) expense",
                " GROUP BY 1", m, from.atDay(1), to.atEndOfMonth()).query(Raw.class).list();
        List<MonthFlow> rows = new ArrayList<>();
        for (YearMonth ym = from; !ym.isAfter(to); ym = ym.plusMonths(1)) {
            LocalDate start = ym.atDay(1);
            Raw r = found.stream().filter(x -> x.month().equals(start)).findFirst().orElse(new Raw(start, ZERO, ZERO));
            rows.add(new MonthFlow(ym, r.income(), r.expense(), r.income().subtract(r.expense())));
        }
        return rows;
    }

    /** Agrupa por categoría principal y compara con un periodo anterior de igual duración. */
    public List<CategoryTotal> categories(Member m, String kind, LocalDate from, LocalDate to) {
        record Raw(UUID categoryId, String category, BigDecimal amount, BigDecimal previous) {}
        long days = java.time.temporal.ChronoUnit.DAYS.between(from, to) + 1;
        boolean wholeMonths = from.getDayOfMonth() == 1 && to.equals(YearMonth.from(to).atEndOfMonth());
        LocalDate before = wholeMonths ? from.minusMonths(java.time.temporal.ChronoUnit.MONTHS.between(YearMonth.from(from), YearMonth.from(to)) + 1) : from.minusDays(days);
        var rows = db.sql("SELECT coalesce(p.id,c.id) category_id, coalesce(p.name,c.name,'Sin categoría') category, coalesce(sum(r.amount) FILTER (WHERE r.effective_date>=:start),0) amount,"
                + " coalesce(sum(r.amount) FILTER (WHERE r.effective_date<:start),0) previous" + RESULTS + " AND r.kind=:kind GROUP BY 1,2 ORDER BY 3 DESC, 2")
                .param("h", m.householdId()).param("uid", m.userId()).param("from", before).param("to", to).param("start", from).param("kind", kind).query(Raw.class).list();
        BigDecimal total = rows.stream().map(Raw::amount).reduce(ZERO, BigDecimal::add);
        return rows.stream().map(r -> new CategoryTotal(r.categoryId(), r.category(), r.amount(), Money.percent(r.amount(), total), r.previous())).toList();
    }

    public List<DebtMonth> debtPayments(Member m, YearMonth from, YearMonth to) {
        record Raw(LocalDate month, BigDecimal principal, BigDecimal interest, BigDecimal insurance, BigDecimal fees) {}
        return db.sql("""
                SELECT date_trunc('month',t.effective_date)::date AS month, sum(t.amount-t.interest-t.insurance-t.fees) principal, sum(t.interest) interest, sum(t.insurance) insurance, sum(t.fees) fees
                FROM txn t JOIN account a ON a.id=t.to_account_id WHERE t.household_id=? AND t.status='POSTED' AND t.type='DEBT_PAYMENT' AND (NOT a.is_private OR a.owner_id=?)
                  AND t.effective_date BETWEEN ? AND ? GROUP BY 1 ORDER BY 1""").params(m.householdId(), m.userId(), from.atDay(1), to.atEndOfMonth()).query(Raw.class).list()
                .stream().map(r -> new DebtMonth(YearMonth.from(r.month()), r.principal(), r.interest(), r.insurance(), r.fees())).toList();
    }

    public NetWorth netWorth(Member m, LocalDate date) {
        List<AccountRow> all = accounts.list(m, date);
        BigDecimal cash = ZERO, debts = ZERO;
        for (AccountRow a : all) if (a.balance().signum() >= 0) cash = cash.add(a.balance()); else debts = debts.subtract(a.balance());
        BigDecimal assets = db.sql("""
                SELECT coalesce(sum(v.value),0) FROM asset a CROSS JOIN LATERAL (SELECT value FROM asset_valuation WHERE asset_id=a.id AND valued_on<=? ORDER BY valued_on DESC LIMIT 1) v
                WHERE a.household_id=? AND NOT a.archived AND (NOT a.is_private OR a.owner_id=?)""").params(date, m.householdId(), m.userId()).query(BigDecimal.class).single();
        return new NetWorth(date, cash, assets, debts, cash.add(assets).subtract(debts));
    }

    public List<NetWorth> netWorthHistory(Member m, int months) {
        YearMonth now = YearMonth.from(m.today());
        List<NetWorth> rows = new ArrayList<>();
        for (int i = months - 1; i > 0; i--) rows.add(netWorth(m, now.minusMonths(i).atEndOfMonth()));
        rows.add(netWorth(m, m.today()));
        return rows;
    }

    public Outlook outlook(Member m) {
        var result = cashFlow.project(m, 30);
        var p = result.projection();
        BigDecimal obligations = sum(p, "OBLIGATION"), expenses = sum(p, "EXPENSE");
        return new Outlook(p.inflow(), obligations, expenses, Money.percent(obligations.add(expenses), p.inflow()), Money.percent(obligations, p.inflow()), p.closing(), p.deficits().isEmpty() ? null : p.deficits().getFirst(), result.notes());
    }

    private static BigDecimal sum(CashFlow.Projection p, String kind) {
        return p.steps().stream().filter(s -> s.kind().equals(kind)).map(s -> s.amount().negate()).reduce(ZERO, BigDecimal::add);
    }

    public Dashboard dashboard(Member m, LocalDate from, LocalDate to) {
        List<AccountRow> active = accounts.active(m);
        BigDecimal book = ZERO, reserved = ZERO, debt = ZERO, cards = ZERO;
        for (AccountRow a : active) {
            if (a.type().debt()) { debt = debt.add(a.debt()); if (a.type() == com.fluia.ledger.AccountType.CREDIT_CARD) cards = cards.add(a.debt()); }
            else { book = book.add(a.balance()); reserved = reserved.add(a.reserved()); }
        }
        long days = java.time.temporal.ChronoUnit.DAYS.between(from, to) + 1;
        boolean month = from.getDayOfMonth() == 1 && to.equals(YearMonth.from(from).atEndOfMonth());
        Totals previous = month ? totals(m, from.minusMonths(1), from.minusDays(1)) : totals(m, from.minusDays(days), from.minusDays(1));
        YearMonth last = YearMonth.from(to);
        return new Dashboard(from, to, totals(m, from, to), previous, new Liquidity(book, reserved, book.subtract(reserved)), debt, cards, netWorth(m, m.today()), outlook(m), categories(m, "EXPENSE", from, to), monthly(m, last.minusMonths(5), last));
    }
}
