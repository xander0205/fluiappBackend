package com.fluia.engine;

import static com.fluia.engine.Money.MC;
import static com.fluia.engine.Money.ZERO;
import static com.fluia.engine.Money.round;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.List;

/** Compra diferida: capital constante e interés sobre saldo, la práctica usual de las tarjetas en Colombia. */
public final class CardPurchase {
    public record Quota(int number, BigDecimal principal, BigDecimal interest, BigDecimal total, BigDecimal balance) {}

    public record Plan(List<Quota> quotas, BigDecimal totalInterest, BigDecimal totalPaid) {}

    private CardPurchase() {}

    public static Plan plan(BigDecimal amount, BigDecimal monthlyRate, int installments) {
        if (amount.signum() <= 0) throw new IllegalArgumentException("El valor de la compra debe ser mayor que cero");
        if (installments < 1) throw new IllegalArgumentException("Debe haber al menos una cuota");
        BigDecimal rate = installments == 1 ? BigDecimal.ZERO : monthlyRate; // a una cuota no se cobran intereses
        BigDecimal base = amount.divide(BigDecimal.valueOf(installments), 2, RoundingMode.DOWN);
        BigDecimal balance = round(amount), interestSum = ZERO;
        List<Quota> quotas = new ArrayList<>();
        for (int n = 1; n <= installments; n++) {
            BigDecimal interest = round(balance.multiply(rate, MC));
            BigDecimal principal = n == installments ? balance : base;
            balance = balance.subtract(principal);
            interestSum = interestSum.add(interest);
            quotas.add(new Quota(n, principal, interest, principal.add(interest), balance));
        }
        return new Plan(List.copyOf(quotas), interestSum, round(amount).add(interestSum));
    }

    /** Fecha límite de pago del corte en que cae una compra. */
    public static LocalDate dueDateFor(LocalDate purchase, int cutDay, int dueDay) {
        YearMonth month = YearMonth.from(purchase);
        LocalDate cut = day(month, cutDay);
        if (purchase.isAfter(cut)) { month = month.plusMonths(1); cut = day(month, cutDay); }
        LocalDate due = day(month, dueDay);
        return due.isAfter(cut) ? due : day(month.plusMonths(1), dueDay);
    }

    /** Próxima fecha con ese día del mes, incluida la de hoy. */
    public static LocalDate nextDay(LocalDate from, int dayOfMonth) {
        LocalDate date = day(YearMonth.from(from), dayOfMonth);
        return date.isBefore(from) ? day(YearMonth.from(from).plusMonths(1), dayOfMonth) : date;
    }

    /** Última fecha con ese día del mes, anterior a la indicada. */
    public static LocalDate previousDay(LocalDate before, int dayOfMonth) {
        LocalDate date = day(YearMonth.from(before), dayOfMonth);
        return date.isBefore(before) ? date : day(YearMonth.from(before).minusMonths(1), dayOfMonth);
    }

    private static LocalDate day(YearMonth month, int day) {
        return month.atDay(Math.min(day, month.lengthOfMonth()));
    }
}
