package com.fluia.engine;

import static com.fluia.engine.Money.ZERO;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/** Proyección día a día de la liquidez a partir de eventos conocidos. */
public final class CashFlow {
    /** amount positivo entra, negativo sale. assumption explica un valor estimado. */
    public record Event(LocalDate date, String name, String kind, BigDecimal amount, String assumption) {}

    public record Step(LocalDate date, String name, String kind, BigDecimal amount, String assumption, BigDecimal balance) {}

    public record Deficit(LocalDate from, LocalDate to, BigDecimal lowest) {}

    public record Projection(LocalDate from, LocalDate to, BigDecimal opening, BigDecimal inflow, BigDecimal outflow,
                             BigDecimal closing, BigDecimal lowest, LocalDate lowestDate, List<Step> steps, List<Deficit> deficits) {}

    private CashFlow() {}

    public static Projection project(BigDecimal opening, LocalDate from, LocalDate to, List<Event> events) {
        // El mismo día se asumen primero las salidas: es el escenario prudente.
        List<Event> ordered = events.stream().filter(e -> !e.date().isBefore(from) && !e.date().isAfter(to))
                .sorted(Comparator.comparing(Event::date).thenComparing(Event::amount)).toList();
        BigDecimal balance = opening, inflow = ZERO, outflow = ZERO, lowest = opening;
        LocalDate lowestDate = from;
        List<Step> steps = new ArrayList<>();
        List<Deficit> deficits = new ArrayList<>();
        LocalDate deficitFrom = opening.signum() < 0 ? from : null;
        BigDecimal deficitLow = opening;
        for (Event e : ordered) {
            balance = balance.add(e.amount());
            if (e.amount().signum() > 0) inflow = inflow.add(e.amount()); else outflow = outflow.add(e.amount().negate());
            if (balance.compareTo(lowest) < 0) { lowest = balance; lowestDate = e.date(); }
            if (balance.signum() < 0) {
                if (deficitFrom == null) { deficitFrom = e.date(); deficitLow = balance; }
                deficitLow = deficitLow.min(balance);
            } else if (deficitFrom != null) {
                deficits.add(new Deficit(deficitFrom, e.date(), deficitLow));
                deficitFrom = null;
            }
            steps.add(new Step(e.date(), e.name(), e.kind(), e.amount(), e.assumption(), balance));
        }
        if (deficitFrom != null) deficits.add(new Deficit(deficitFrom, to, deficitLow));
        return new Projection(from, to, opening, inflow, outflow, balance, lowest, lowestDate, steps, deficits);
    }
}
