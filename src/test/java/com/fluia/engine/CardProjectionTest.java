package com.fluia.engine;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import org.junit.jupiter.api.Test;

class CardProjectionTest {
    static final LocalDate TODAY = LocalDate.of(2027, 1, 10), YEAR = TODAY.plusYears(1);
    static BigDecimal bd(String v) { return new BigDecimal(v); }

    static BigDecimal principal(List<CardProjection.Payment> p) { return p.stream().map(CardProjection.Payment::principal).reduce(BigDecimal.ZERO, BigDecimal::add); }

    @Test void separaCuotasDelRestoDeLaDeuda() {
        var p = CardProjection.project(bd("500"), List.of(new CardProjection.Purchase(LocalDate.of(2027, 1, 8), bd("300"), 3)), bd("0.02"), 15, 30, null, TODAY, YEAR);
        assertThat(p).extracting(CardProjection.Payment::principal).usingElementComparator(BigDecimal::compareTo).containsExactly(bd("300"), bd("100"), bd("100"));
        assertThat(p.getFirst().interest()).isEqualByComparingTo("0");
        assertThat(p.get(1).interest()).isEqualByComparingTo("4");
        assertThat(principal(p)).isEqualByComparingTo("500");
    }

    @Test void nuncaProyectaMasQueLaDeuda() {
        var p = CardProjection.project(bd("150"), List.of(new CardProjection.Purchase(LocalDate.of(2027, 1, 8), bd("300"), 3)), bd("0"), 15, 30, null, TODAY, YEAR);
        assertThat(principal(p)).isEqualByComparingTo("150");
    }

    @Test void respetaElPagoPrevisto() {
        var p = CardProjection.project(bd("250"), List.of(), bd("0.02"), null, 30, bd("100"), TODAY, YEAR);
        assertThat(p).extracting(CardProjection.Payment::date).containsExactly(LocalDate.of(2027, 1, 30), LocalDate.of(2027, 2, 28), LocalDate.of(2027, 3, 30));
        assertThat(p.getLast().principal()).isEqualByComparingTo("50");
    }

    @Test void elCorteAnteriorRespetaMesesCortosYElMismoDia() {
        assertThat(CardPurchase.previousDay(LocalDate.of(2027, 3, 15), 15)).isEqualTo(LocalDate.of(2027, 2, 15));
        assertThat(CardPurchase.previousDay(LocalDate.of(2027, 3, 16), 15)).isEqualTo(LocalDate.of(2027, 3, 15));
        assertThat(CardPurchase.previousDay(LocalDate.of(2027, 3, 10), 31)).isEqualTo(LocalDate.of(2027, 2, 28));
    }
}
