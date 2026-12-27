package com.fluia.transfer;

import java.math.BigDecimal;
import java.time.DateTimeException;
import java.time.LocalDate;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Lectura de números y fechas como se escriben en Colombia. Devuelve null cuando el texto no es interpretable. */
final class LocalFormat {
    private static final Pattern ISO = Pattern.compile("(\\d{4})[-/](\\d{1,2})[-/](\\d{1,2})(?:[ T].*)?");
    private static final Pattern DMY = Pattern.compile("(\\d{1,2})[-/.](\\d{1,2})[-/.](\\d{4}|\\d{2})(?: .*)?");

    private LocalFormat() {}

    static BigDecimal number(String text) {
        if (text == null) return null;
        String s = text.replaceAll("(?i)cop|\\$|[\\s\\u00a0\\u202f]", "");
        boolean negative = s.startsWith("(") && s.endsWith(")");
        if (negative) s = s.substring(1, s.length() - 1);
        if (s.startsWith("-") || s.startsWith("+")) { negative ^= s.startsWith("-"); s = s.substring(1); }
        else if (s.endsWith("-")) { negative = !negative; s = s.substring(0, s.length() - 1); }
        if (!s.matches("\\d[\\d.,]*")) return null;
        int dot = s.lastIndexOf('.'), comma = s.lastIndexOf(',');
        char decimal = 0;
        if (dot >= 0 && comma >= 0) decimal = dot > comma ? '.' : ',';
        else if (dot >= 0 || comma >= 0) {
            char c = dot >= 0 ? '.' : ',';
            boolean repeated = s.indexOf(c) != s.lastIndexOf(c);
            // Un solo separador seguido de tres dígitos se lee como miles: 1.500 = mil quinientos.
            if (!repeated && s.length() - s.indexOf(c) - 1 != 3) decimal = c;
        }
        String whole = decimal == 0 ? s : s.substring(0, s.lastIndexOf(decimal)), fraction = decimal == 0 ? "" : s.substring(s.lastIndexOf(decimal) + 1);
        if (!whole.matches("\\d+|\\d{1,3}([.,]\\d{3})+") || !fraction.matches("\\d*")) return null;
        BigDecimal value = new BigDecimal(whole.replaceAll("[.,]", "") + (fraction.isEmpty() ? "" : "." + fraction));
        return negative ? value.negate() : value;
    }

    static LocalDate date(String text) {
        if (text == null) return null;
        String s = text.trim();
        try {
            Matcher m = ISO.matcher(s);
            if (m.matches()) return LocalDate.of(Integer.parseInt(m.group(1)), Integer.parseInt(m.group(2)), Integer.parseInt(m.group(3)));
            m = DMY.matcher(s);
            if (m.matches()) {
                int year = Integer.parseInt(m.group(3));
                return LocalDate.of(year < 100 ? 2000 + year : year, Integer.parseInt(m.group(2)), Integer.parseInt(m.group(1)));
            }
        } catch (DateTimeException e) { return null; }
        return null;
    }
}
