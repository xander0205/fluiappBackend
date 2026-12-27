package com.fluia.engine;

import static com.fluia.engine.Money.MC;
import static com.fluia.engine.Money.ZERO;
import static com.fluia.engine.Money.round;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.List;

/** Ahorro, metas, capacidad de endeudamiento y consolidación. */
public final class Planning {
    public static final int MAX_MONTHS = 1200;

    public record Savings(int months, BigDecimal contributed, BigDecimal returns, BigDecimal finalAmount) {}

    public record Capacity(BigDecimal income, BigDecimal debtPayments, BigDecimal commitments, BigDecimal limitPercent,
                           BigDecimal debtRatioPercent, BigDecimal byLimit, BigDecimal byLiquidity,
                           BigDecimal availableInstallment, BigDecimal maxLoan) {}

    public record Debt(BigDecimal balance, BigDecimal monthlyRate, BigDecimal installment) {}

    public record Consolidation(BigDecimal totalDebt, BigDecimal currentInstallments, BigDecimal currentTotal,
                                BigDecimal currentInterest, BigDecimal newInstallment, BigDecimal newTotal,
                                BigDecimal newInterest, BigDecimal costs, BigDecimal monthlyRelief, BigDecimal totalSavings) {}

    private Planning() {}

    /** Valor futuro con aportes al final de cada mes. */
    public static Savings savings(BigDecimal initial, BigDecimal monthly, BigDecimal monthlyRate, int months) {
        BigDecimal balance = round(initial), returns = ZERO;
        for (int i = 0; i < months; i++) {
            BigDecimal gain = round(balance.multiply(monthlyRate, MC));
            returns = returns.add(gain);
            balance = balance.add(gain).add(monthly);
        }
        return new Savings(months, round(initial.add(monthly.multiply(BigDecimal.valueOf(months)))), returns, round(balance));
    }

    /** Meses para llegar a la meta; null cuando con esos aportes no se alcanza. */
    public static Integer monthsToGoal(BigDecimal current, BigDecimal target, BigDecimal monthly, BigDecimal monthlyRate) {
        BigDecimal balance = current;
        for (int month = 0; month <= MAX_MONTHS; month++) {
            if (balance.compareTo(target) >= 0) return month;
            BigDecimal gain = round(balance.multiply(monthlyRate, MC));
            if (gain.add(monthly).signum() <= 0) return null;
            balance = balance.add(gain).add(monthly);
        }
        return null;
    }

    /** Aporte mensual necesario, redondeado hacia arriba para no quedar corto. */
    public static BigDecimal requiredMonthly(BigDecimal current, BigDecimal target, BigDecimal monthlyRate, int months) {
        if (months < 1) throw new IllegalArgumentException("Debe quedar al menos un mes");
        BigDecimal growth = BigDecimal.ONE.add(monthlyRate).pow(months, MC);
        BigDecimal missing = target.subtract(current.multiply(growth, MC));
        if (missing.signum() <= 0) return ZERO;
        BigDecimal factor = monthlyRate.signum() == 0 ? BigDecimal.valueOf(months)
                : growth.subtract(BigDecimal.ONE).divide(monthlyRate, MC);
        return missing.divide(factor, 2, RoundingMode.CEILING);
    }

    /** La cuota posible es la menor entre el tope de endeudamiento y la liquidez que queda tras los compromisos. */
    public static Capacity capacity(BigDecimal income, BigDecimal debtPayments, BigDecimal commitments,
                                    BigDecimal limitPercent, BigDecimal monthlyRate, int months) {
        BigDecimal byLimit = round(income.multiply(limitPercent).divide(Money.HUNDRED, MC)).subtract(debtPayments);
        BigDecimal byLiquidity = income.subtract(debtPayments).subtract(commitments);
        BigDecimal quota = byLimit.min(byLiquidity).max(ZERO);
        BigDecimal loan = monthlyRate.signum() == 0 ? quota.multiply(BigDecimal.valueOf(months))
                : quota.multiply(BigDecimal.ONE.subtract(BigDecimal.ONE.divide(
                        BigDecimal.ONE.add(monthlyRate).pow(months, MC), MC)), MC).divide(monthlyRate, MC);
        return new Capacity(income, debtPayments, commitments, limitPercent, Money.percent(debtPayments, income),
                byLimit, byLiquidity, quota, loan.setScale(2, RoundingMode.DOWN));
    }

    public static Consolidation consolidate(List<Debt> debts, BigDecimal newMonthlyRate, int months, BigDecimal costs) {
        if (debts.isEmpty()) throw new IllegalArgumentException("Elige al menos una deuda");
        BigDecimal total = ZERO, quotas = ZERO, paid = ZERO, interest = ZERO;
        java.time.LocalDate anyDate = java.time.LocalDate.EPOCH;
        for (Debt d : debts) {
            var plan = Amortization.plan(d.balance(), d.monthlyRate(), 1, d.installment(), ZERO, anyDate, java.util.Map.of(),
                    Amortization.Extra.REDUCE_TERM);
            total = total.add(d.balance());
            quotas = quotas.add(d.installment());
            paid = paid.add(plan.totalPaid());
            interest = interest.add(plan.totalInterest());
        }
        var fresh = Amortization.plan(total, newMonthlyRate, months, null, ZERO, anyDate, java.util.Map.of(),
                Amortization.Extra.REDUCE_TERM);
        BigDecimal quota = Amortization.installment(total, newMonthlyRate, months);
        BigDecimal newTotal = fresh.totalPaid().add(costs);
        return new Consolidation(round(total), round(quotas), paid, interest, quota, newTotal, fresh.totalInterest(),
                round(costs), quotas.subtract(quota), paid.subtract(newTotal));
    }
}
