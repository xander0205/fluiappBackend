package com.fluia.engine;

import java.math.BigDecimal;
import java.math.RoundingMode;

/** Conversión de tasas. Las tasas entran en porcentaje (24 = 24 %) y salen como fracción mensual. */
public final class Rates {
    /** EA: efectiva anual. NMV: nominal anual mes vencido. MV: mes vencida. */
    public enum Type { EA, NMV, MV }

    private static final BigDecimal TWELVE = BigDecimal.valueOf(12);

    private Rates() {}

    public static BigDecimal monthly(BigDecimal percent, Type type) {
        if (percent.signum() < 0) throw new IllegalArgumentException("La tasa no puede ser negativa");
        BigDecimal fraction = percent.divide(Money.HUNDRED, Money.MC);
        return switch (type) {
            case MV -> fraction;
            case NMV -> fraction.divide(TWELVE, Money.MC);
            case EA -> root12(BigDecimal.ONE.add(fraction)).subtract(BigDecimal.ONE, Money.MC);
        };
    }

    /** Fracción mensual a porcentaje efectivo anual. */
    public static BigDecimal effectiveAnnualPercent(BigDecimal monthly) {
        return BigDecimal.ONE.add(monthly).pow(12, Money.MC).subtract(BigDecimal.ONE)
                .multiply(Money.HUNDRED).setScale(4, RoundingMode.HALF_UP);
    }

    /** Raíz doceava por Newton, sin pasar por punto flotante en el resultado final. */
    private static BigDecimal root12(BigDecimal value) {
        BigDecimal x = BigDecimal.valueOf(Math.pow(value.doubleValue(), 1.0 / 12));
        for (int i = 0; i < 6; i++) {
            x = x.multiply(BigDecimal.valueOf(11)).add(value.divide(x.pow(11, Money.MC), Money.MC))
                    .divide(TWELVE, Money.MC);
        }
        return x;
    }
}
