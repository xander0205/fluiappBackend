package com.fluia.engine;

import java.math.BigDecimal;
import java.math.MathContext;
import java.math.RoundingMode;
import java.text.NumberFormat;
import java.util.Locale;

/** Precisión monetaria: se opera con 34 dígitos y se redondea a centavos (HALF_UP) solo al asentar valores. */
public final class Money {
    public static final MathContext MC = MathContext.DECIMAL128;
    public static final BigDecimal ZERO = new BigDecimal("0.00");
    public static final BigDecimal HUNDRED = new BigDecimal("100");

    private Money() {}

    public static BigDecimal round(BigDecimal value) {
        return value.setScale(2, RoundingMode.HALF_UP);
    }

    public static BigDecimal orZero(BigDecimal value) {
        return value == null ? ZERO : value;
    }

    /** Valor en pesos para los mensajes que lee la persona. */
    public static String pesos(BigDecimal value) {
        NumberFormat format = NumberFormat.getCurrencyInstance(Locale.of("es", "CO"));
        format.setMaximumFractionDigits(0);
        return format.format(value);
    }

    /** Porcentaje part/total con dos decimales; null cuando no hay base para calcularlo. */
    public static BigDecimal percent(BigDecimal part, BigDecimal total) {
        if (total == null || total.signum() <= 0) return null;
        return part.multiply(HUNDRED).divide(total, 2, RoundingMode.HALF_UP);
    }
}
