package com.fluia.engine;

import static com.fluia.engine.Money.MC;
import static com.fluia.engine.Money.ZERO;
import static com.fluia.engine.Money.round;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** Sistema francés (cuota fija) con abonos extraordinarios. */
public final class Amortization {
    public static final int MAX_MONTHS = 1200;

    public enum Extra { REDUCE_TERM, REDUCE_INSTALLMENT }

    public record Row(int number, LocalDate dueDate, BigDecimal opening, BigDecimal installment, BigDecimal interest,
                      BigDecimal principal, BigDecimal insurance, BigDecimal extra, BigDecimal totalPaid, BigDecimal closing) {}

    public record Plan(List<Row> rows, BigDecimal totalInterest, BigDecimal totalInsurance, BigDecimal totalPaid,
                       LocalDate endDate) {
        public int months() { return rows.size(); }
    }

    /** Primer vencimiento, día de pago pactado y forma de contar el interés. */
    public record Calendar(LocalDate first, int day, Rates.DayCount basis) {
        LocalDate due(int offset) { return onDay(YearMonth.from(first).plusMonths(offset), day); }
    }

    /** Duración media de un mes. Solo se usa para calcular una cuota pareja cuando el interés va por días. */
    private static final BigDecimal AVERAGE_MONTH = new BigDecimal("30.4375");

    private Amortization() {}

    /** Cuota = P·i / (1 − (1+i)^−n). Con tasa cero, P/n. */
    public static BigDecimal installment(BigDecimal principal, BigDecimal monthlyRate, int months) {
        if (months < 1) throw new IllegalArgumentException("El plazo debe ser de al menos un mes");
        if (principal.signum() < 0) throw new IllegalArgumentException("El capital no puede ser negativo");
        if (monthlyRate.signum() == 0) return round(principal.divide(BigDecimal.valueOf(months), MC));
        BigDecimal growth = BigDecimal.ONE.add(monthlyRate).pow(months, MC);
        return round(principal.multiply(monthlyRate, MC).multiply(growth, MC).divide(growth.subtract(BigDecimal.ONE), MC));
    }

    /**
     * @param installment cuota de capital e intereses, sin seguros; null para calcularla con el plazo
     * @param extras abonos a capital por número de cuota (1 = junto con la primera cuota)
     */
    public static Plan plan(BigDecimal principal, BigDecimal monthlyRate, int months, BigDecimal installment,
                            BigDecimal insurance, LocalDate firstDue, Map<Integer, BigDecimal> extras, Extra mode) {
        return plan(principal, monthlyRate, months, installment, insurance, new Calendar(firstDue, firstDue.getDayOfMonth(), Rates.DayCount.MONTH), extras, mode);
    }

    public static Plan plan(BigDecimal principal, BigDecimal monthlyRate, int months, BigDecimal installment,
                            BigDecimal insurance, Calendar calendar, Map<Integer, BigDecimal> extras, Extra mode) {
        BigDecimal averageRate = Rates.period(monthlyRate, calendar.basis(), AVERAGE_MONTH);
        BigDecimal quota = installment != null ? round(installment) : installment(principal, averageRate, months);
        BigDecimal balance = round(principal);
        // Con cuota pactada por el banco el saldo define el final; con cuota calculada, el plazo.
        boolean fixedTerm = installment == null;
        BigDecimal totalInterest = ZERO, totalInsurance = ZERO, totalPaid = ZERO;
        List<Row> rows = new ArrayList<>();
        for (int n = 1; balance.signum() > 0; n++) {
            if (n > MAX_MONTHS) throw new IllegalArgumentException("La deuda no termina de pagarse en 100 años con esa cuota");
            LocalDate due = calendar.due(n - 1);
            BigDecimal days = BigDecimal.valueOf(ChronoUnit.DAYS.between(calendar.due(n - 2), due));
            BigDecimal interest = round(balance.multiply(Rates.period(monthlyRate, calendar.basis(), days), MC));
            if (quota.compareTo(interest) <= 0)
                throw new IllegalArgumentException("La cuota no alcanza a cubrir los intereses: la deuda crecería cada mes");
            BigDecimal capital = quota.subtract(interest);
            // La última cuota absorbe el redondeo acumulado.
            if (capital.compareTo(balance) > 0 || (fixedTerm && n == months)) capital = balance;
            BigDecimal afterQuota = balance.subtract(capital);
            BigDecimal extra = round(extras.getOrDefault(n, ZERO)).min(afterQuota);
            if (extra.signum() < 0) throw new IllegalArgumentException("El abono no puede ser negativo");
            BigDecimal closing = afterQuota.subtract(extra);
            BigDecimal paidQuota = capital.add(interest);
            BigDecimal paid = paidQuota.add(insurance).add(extra);
            rows.add(new Row(n, due, balance, paidQuota, interest, capital, round(insurance), extra,
                    round(paid), closing));
            totalInterest = totalInterest.add(interest);
            totalInsurance = totalInsurance.add(insurance);
            totalPaid = totalPaid.add(paid);
            if (extra.signum() > 0 && closing.signum() > 0) {
                int left = Math.max(1, months - n);
                if (mode == Extra.REDUCE_INSTALLMENT) quota = installment(closing, averageRate, left);
                else fixedTerm = false;
            }
            balance = closing;
        }
        return new Plan(List.copyOf(rows), round(totalInterest), round(totalInsurance), round(totalPaid),
                rows.isEmpty() ? calendar.first() : rows.getLast().dueDate());
    }

    /** Día pactado o el último del mes si no existe: 31 ene, 28 feb, 31 mar. */
    static LocalDate onDay(YearMonth month, int day) { return month.atDay(Math.min(day, month.lengthOfMonth())); }

    /**
     * Forma de contar el interés que explica lo que cobró el banco en un pago; vacío si ninguna o si el mes no permite distinguirla.
     * @param balance saldo de capital antes del pago
     */
    public static List<Rates.DayCount> explain(BigDecimal balance, BigDecimal interest, BigDecimal monthlyRate, LocalDate paid, int day) {
        BigDecimal days = BigDecimal.valueOf(ChronoUnit.DAYS.between(onDay(YearMonth.from(paid).minusMonths(1), day), paid));
        BigDecimal tolerance = BigDecimal.ONE.max(interest.movePointLeft(3));
        return java.util.Arrays.stream(Rates.DayCount.values()).filter(b -> balance.multiply(Rates.period(monthlyRate, b, days), MC).subtract(interest).abs().compareTo(tolerance) <= 0).toList();
    }
}
