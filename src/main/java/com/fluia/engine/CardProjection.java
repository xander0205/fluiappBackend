package com.fluia.engine;

import static com.fluia.engine.Money.MC;
import static com.fluia.engine.Money.ZERO;
import static com.fluia.engine.Money.round;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.TreeMap;

/** Pagos esperados de una tarjeta: cuotas de compras diferidas y el resto de la deuda en el próximo vencimiento. */
public final class CardProjection {
    public record Purchase(LocalDate date, BigDecimal amount, int installments) {}

    public record Payment(LocalDate date, BigDecimal principal, BigDecimal interest) {
        public BigDecimal total() { return principal.add(interest); }
    }

    private CardProjection() {}

    /**
     * @param planned pago mensual que la persona fijó; null para seguir las cuotas registradas
     * @param cutDay si falta, se usa el propio vencimiento como corte
     */
    public static List<Payment> project(BigDecimal debt, List<Purchase> purchases, BigDecimal monthlyRate, Integer cutDay,
                                        int dueDay, BigDecimal planned, LocalDate today, LocalDate to) {
        List<Payment> result = new ArrayList<>();
        BigDecimal left = round(debt);
        LocalDate next = CardPurchase.nextDay(today, dueDay);
        if (planned != null && planned.signum() > 0) {
            for (LocalDate due = next; left.signum() > 0 && !due.isAfter(to); due = CardPurchase.nextDay(due.plusDays(1), dueDay)) {
                BigDecimal pay = planned.min(left);
                result.add(new Payment(due, pay, ZERO));
                left = left.subtract(pay);
            }
            return result;
        }
        TreeMap<LocalDate, BigDecimal> future = new TreeMap<>();
        BigDecimal deferred = ZERO;
        for (Purchase p : purchases) {
            LocalDate due = CardPurchase.dueDateFor(p.date(), cutDay == null ? dueDay : cutDay, dueDay);
            for (var quota : CardPurchase.plan(p.amount(), BigDecimal.ZERO, p.installments()).quotas()) {
                if (!due.isBefore(today)) {
                    future.merge(due, quota.principal(), BigDecimal::add);
                    deferred = deferred.add(quota.principal());
                }
                due = CardPurchase.nextDay(due.plusDays(1), dueDay);
            }
        }
        // Lo que no está diferido (consumos a una cuota, saldo inicial, cargos) vence en la próxima fecha.
        if (left.compareTo(deferred) > 0) future.merge(next, left.subtract(deferred), BigDecimal::add);
        for (var entry : future.entrySet()) {
            if (left.signum() <= 0) break;
            BigDecimal principal = entry.getValue().min(left);
            // El primer vencimiento puede incluir compras a una cuota, que no causan intereses.
            BigDecimal interest = entry.getKey().isAfter(next) ? round(left.multiply(monthlyRate, MC)) : ZERO;
            if (!entry.getKey().isAfter(to)) result.add(new Payment(entry.getKey(), principal, interest));
            left = left.subtract(principal);
        }
        return result;
    }
}
