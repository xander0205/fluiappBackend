package com.fluia.planning;

import static com.fluia.engine.Money.ZERO;

import com.fluia.engine.Amortization;
import com.fluia.engine.Recurrence;
import com.fluia.ledger.AccountRepository;
import com.fluia.ledger.AccountRow;
import com.fluia.ledger.AccountService;
import com.fluia.ledger.AccountType;
import com.fluia.shared.Member;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * Cuánto se presupuesta para cada recurrente en cada mes. Sale solo de su valor y sus fechas.
 * Con el primer pago del año queda fijo en recurring_budget: así un cambio posterior se compara con lo planeado.
 */
@Component
class CommitmentBudget {
    private record Plan(UUID recurringId, LocalDate month, BigDecimal amount) {}

    /** Mes en que termina de pagarse un crédito con la deuda y la cuota de hoy, y el valor de ese último pago. */
    record Payoff(YearMonth month, BigDecimal last, Amortization.Plan plan) {}

    private final JdbcClient db;
    private final AccountRepository accounts;

    CommitmentBudget(JdbcClient db, AccountRepository accounts) { this.db = db; this.accounts = accounts; }

    /** Valores guardados del año, con el mes como posición. */
    Map<UUID, BigDecimal[]> saved(Member m, int year) {
        Map<UUID, BigDecimal[]> result = new HashMap<>();
        for (Plan p : db.sql("SELECT b.* FROM recurring_budget b JOIN recurring r ON r.id=b.recurring_id WHERE r.household_id=? AND b.month BETWEEN ? AND ?")
                .params(m.householdId(), LocalDate.of(year, 1, 1), LocalDate.of(year, 12, 1)).query(Plan.class).list())
            result.computeIfAbsent(p.recurringId(), k -> new BigDecimal[13])[p.month().getMonthValue()] = p.amount();
        return result;
    }

    Map<UUID, Payoff> payoffs(Member m) {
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
    static List<LocalDate> dates(RecurringService.Item r, YearMonth month, Map<UUID, Payoff> payoffs) {
        Payoff end = r.debtAccountId() == null ? null : payoffs.get(r.debtAccountId());
        return !r.active() || end != null && month.isAfter(end.month()) ? List.of() : Recurrence.between(r.startDate(), r.endDate(), r.frequency(), month.atDay(1), month.atEndOfMonth());
    }

    /** Lo que suma el recurrente ese mes con su valor de hoy. El último pago de un crédito solo cubre lo que falte. */
    static BigDecimal expected(RecurringService.Item r, YearMonth month, Map<UUID, Payoff> payoffs) {
        BigDecimal value = r.amount().multiply(BigDecimal.valueOf(dates(r, month, payoffs).size()));
        Payoff end = r.debtAccountId() == null ? null : payoffs.get(r.debtAccountId());
        return end != null && end.plan() != null && month.equals(end.month()) ? value.min(end.last()) : value;
    }

    /** Presupuesto de cada recurrente del mes: el valor guardado o, si no hay, el esperado. */
    static BigDecimal of(RecurringService.Item r, YearMonth month, Map<UUID, BigDecimal[]> saved, Map<UUID, Payoff> payoffs) {
        BigDecimal[] own = saved.get(r.id());
        if (own != null && own[month.getMonthValue()] != null) return own[month.getMonthValue()];
        return dates(r, month, payoffs).isEmpty() ? null : expected(r, month, payoffs);
    }

    @EventListener
    void paying(RecurringService.Paying e) {
        var payoffs = payoffs(e.member());
        for (int n = 1; n <= 12; n++) {
            YearMonth month = YearMonth.of(e.year(), n);
            if (!dates(e.item(), month, payoffs).isEmpty())
                db.sql("INSERT INTO recurring_budget (recurring_id,month,amount) VALUES (?,?,?) ON CONFLICT DO NOTHING").params(e.item().id(), month.atDay(1), expected(e.item(), month, payoffs)).update();
        }
    }

    /** Antes de cambiar un recurrente sin pagos en el año, suelta los valores que no se ajustaron a mano para que sigan el cambio. */
    @EventListener
    void changing(RecurringService.Changing e) {
        var payoffs = payoffs(e.member());
        int from = e.member().today().getYear();
        for (var row : db.sql("""
                SELECT b.* FROM recurring_budget b WHERE b.recurring_id=? AND b.month>=? AND NOT EXISTS (SELECT 1 FROM recurring_occurrence o JOIN txn t ON t.id=o.txn_id
                  WHERE o.recurring_id=b.recurring_id AND t.status='POSTED' AND extract(year FROM o.due_date)=extract(year FROM b.month))""")
                .params(e.before().id(), LocalDate.of(from, 1, 1)).query(Plan.class).list())
            if (row.amount().compareTo(expected(e.before(), YearMonth.from(row.month()), payoffs)) == 0)
                db.sql("DELETE FROM recurring_budget WHERE recurring_id=? AND month=?").params(row.recurringId(), row.month()).update();
    }
}
