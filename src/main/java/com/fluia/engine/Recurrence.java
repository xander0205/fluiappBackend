package com.fluia.engine;

import java.time.LocalDate;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.List;

/** Fechas de un compromiso recurrente. Los meses cortos usan su último día sin perder el día original. */
public final class Recurrence {
    public enum Frequency { WEEKLY, BIWEEKLY, SEMIMONTHLY, MONTHLY, BIMONTHLY, QUARTERLY, SEMIANNUAL, YEARLY }

    private Recurrence() {}

    public static List<LocalDate> between(LocalDate start, LocalDate end, Frequency frequency, LocalDate from, LocalDate to) {
        List<LocalDate> dates = new ArrayList<>();
        LocalDate limit = end != null && end.isBefore(to) ? end : to;
        for (int n = 0; ; n++) {
            LocalDate date = at(start, frequency, n);
            if (date.isAfter(limit)) return dates;
            if (!date.isBefore(from)) dates.add(date);
        }
    }

    /** Período facturado del vencimiento número n. El final se cuenta como el día antes del período siguiente: así un mes completo sigue siendo completo. */
    public static LocalDate[] period(LocalDate start, LocalDate end, Frequency frequency, int n) {
        return new LocalDate[] {at(start, frequency, n), at(end.plusDays(1), frequency, n).minusDays(1)};
    }

    private static LocalDate at(LocalDate start, Frequency frequency, int n) {
        return switch (frequency) {
            case WEEKLY -> start.plusWeeks(n);
            case BIWEEKLY -> start.plusWeeks(2L * n);
            // Quincenal: el día de inicio y quince días después dentro del mismo ciclo mensual.
            case SEMIMONTHLY -> n % 2 == 0 ? start.plusMonths(n / 2) : secondHalf(start, n / 2);
            case MONTHLY -> start.plusMonths(n);
            case BIMONTHLY -> start.plusMonths(2L * n);
            case QUARTERLY -> start.plusMonths(3L * n);
            case SEMIANNUAL -> start.plusMonths(6L * n);
            case YEARLY -> start.plusYears(n);
        };
    }

    private static LocalDate secondHalf(LocalDate start, int months) {
        int day = start.getDayOfMonth();
        YearMonth month = YearMonth.from(start).plusMonths(months);
        if (day > 15) { month = month.plusMonths(1); day -= 15; } else day += 15;
        return month.atDay(Math.min(day, month.lengthOfMonth()));
    }
}
