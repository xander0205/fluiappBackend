package com.fluia.shared;

import java.time.LocalDate;

/** Fechas en los mensajes que lee la persona, con el mismo formato de la pantalla. */
public final class Dates {
    private static final String[] MONTHS = {"ene", "feb", "mar", "abr", "may", "jun", "jul", "ago", "sep", "oct", "nov", "dic"};

    private Dates() {}

    public static String day(LocalDate d) { return d.getDayOfMonth() + " " + MONTHS[d.getMonthValue() - 1] + " " + d.getYear(); }
}
