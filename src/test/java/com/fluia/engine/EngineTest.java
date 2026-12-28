package com.fluia.engine;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class EngineTest {
    static final LocalDate JAN31 = LocalDate.of(2027, 1, 31);

    static BigDecimal bd(String v) { return new BigDecimal(v); }

    static Amortization.Plan plan(String principal, String rate, int n, String quota, Map<Integer, BigDecimal> extras, Amortization.Extra mode) {
        return Amortization.plan(bd(principal), bd(rate), n, quota == null ? null : bd(quota), Money.ZERO, JAN31, extras, mode);
    }

    // --- tasas
    @Test void convierteTasas() {
        // 1,01^12 - 1 = 12,6825030131969720661201 %
        assertThat(Rates.monthly(bd("12.68250301319697"), Rates.Type.EA)).isCloseTo(bd("0.01"), org.assertj.core.data.Offset.offset(bd("0.0000000000000001")));
        assertThat(Rates.monthly(bd("24"), Rates.Type.NMV)).isEqualByComparingTo("0.02");
        assertThat(Rates.monthly(bd("2"), Rates.Type.MV)).isEqualByComparingTo("0.02");
        assertThat(Rates.monthly(BigDecimal.ZERO, Rates.Type.EA)).isEqualByComparingTo("0");
        assertThat(Rates.effectiveAnnualPercent(bd("0.01"))).isEqualByComparingTo("12.6825");
        assertThatThrownBy(() -> Rates.monthly(bd("-1"), Rates.Type.EA)).isInstanceOf(IllegalArgumentException.class);
    }

    // --- amortización
    @Test void interesPorDiasReales() {
        // 100.000.000 al 12 % NMV. De 31 dic a 31 ene: 31 días. 100M × 0,12 × 31/360 = 1.033.333,33 y × 31/365 = 1.019.178,08
        for (var c : Map.of(Rates.DayCount.MONTH, "1000000", Rates.DayCount.DAYS_360, "1033333.33", Rates.DayCount.DAYS_365, "1019178.08").entrySet()) {
            var p = Amortization.plan(bd("100000000"), bd("0.01"), 120, null, Money.ZERO, new Amortization.Calendar(JAN31, 31, c.getKey()), Map.of(), Amortization.Extra.REDUCE_TERM);
            assertThat(p.rows().getFirst().interest()).isEqualByComparingTo(c.getValue());
            assertThat(p.rows()).hasSize(120);
            assertThat(p.rows().getLast().closing()).isEqualByComparingTo("0");
            // La cuota calculada es pareja: la última solo absorbe diferencias pequeñas.
            assertThat(p.rows().getLast().installment().doubleValue()).isCloseTo(p.rows().getFirst().installment().doubleValue(), org.assertj.core.data.Offset.offset(p.rows().getFirst().installment().doubleValue() * 0.1));
        }
        var feb = Amortization.plan(bd("1000"), bd("0.01"), 3, null, Money.ZERO, new Amortization.Calendar(LocalDate.of(2027, 2, 28), 31, Rates.DayCount.DAYS_360), Map.of(), Amortization.Extra.REDUCE_TERM);
        assertThat(feb.rows()).extracting(Amortization.Row::dueDate).containsExactly(LocalDate.of(2027, 2, 28), LocalDate.of(2027, 3, 31), LocalDate.of(2027, 4, 30));
        assertThat(feb.rows().getFirst().interest()).isEqualByComparingTo("9.33"); // 28 días
    }

    @Test void reconoceComoCobraElBanco() {
        LocalDate paid = LocalDate.of(2027, 1, 31);
        assertThat(Amortization.explain(bd("100000000"), bd("1033333.33"), bd("0.01"), paid, 31)).containsExactly(Rates.DayCount.DAYS_360);
        assertThat(Amortization.explain(bd("100000000"), bd("1019178.08"), bd("0.01"), paid, 31)).containsExactly(Rates.DayCount.DAYS_365);
        assertThat(Amortization.explain(bd("100000000"), bd("1000000"), bd("0.01"), paid, 31)).containsExactly(Rates.DayCount.MONTH);
        assertThat(Amortization.explain(bd("100000000"), bd("1000000"), bd("0.01"), LocalDate.of(2027, 5, 30), 30)).as("30 días no distinguen").hasSize(2);
        assertThat(Amortization.explain(bd("100000000"), bd("1500000"), bd("0.01"), paid, 31)).isEmpty();
    }

    @Test void cuotaFijaConValorConocido() {
        // 1.000.000 al 1 % mensual a 12 meses: 88.848,79 (valor de referencia de la fórmula de anualidad)
        assertThat(Amortization.installment(bd("1000000"), bd("0.01"), 12)).isEqualByComparingTo("88848.79");
        assertThat(Amortization.installment(bd("1200"), BigDecimal.ZERO, 12)).isEqualByComparingTo("100");
    }

    @ParameterizedTest
    @CsvSource({"1000000,0.01,12", "100,0,3", "250000000,0.0089,240", "999999.99,0.0233,60", "0.05,0.01,3", "5000000,0.02,1"})
    void laTablaCuadraAlCentavo(String principal, String rate, int n) {
        var p = plan(principal, rate, n, null, Map.of(), Amortization.Extra.REDUCE_TERM);
        assertThat(p.rows().stream().map(Amortization.Row::principal).reduce(BigDecimal.ZERO, BigDecimal::add)).isEqualByComparingTo(principal);
        assertThat(p.rows().getLast().closing()).isEqualByComparingTo("0");
        assertThat(p.totalPaid()).isEqualByComparingTo(bd(principal).add(p.totalInterest()));
        assertThat(p.months()).isLessThanOrEqualTo(n);
        for (var r : p.rows()) assertThat(r.installment()).isEqualByComparingTo(r.interest().add(r.principal()));
    }

    @Test void abonoReduceElPlazo() {
        var base = plan("1000000", "0.01", 12, null, Map.of(), Amortization.Extra.REDUCE_TERM);
        var term = plan("1000000", "0.01", 12, null, Map.of(1, bd("300000")), Amortization.Extra.REDUCE_TERM);
        assertThat(term.months()).isLessThan(base.months());
        assertThat(term.rows().get(1).installment()).isEqualByComparingTo(base.rows().get(1).installment());
        assertThat(term.totalInterest()).isLessThan(base.totalInterest());
        assertThat(term.rows().getLast().closing()).isEqualByComparingTo("0");
    }

    @Test void abonoReduceLaCuota() {
        var base = plan("1000000", "0.01", 12, null, Map.of(), Amortization.Extra.REDUCE_TERM);
        var quota = plan("1000000", "0.01", 12, null, Map.of(1, bd("300000")), Amortization.Extra.REDUCE_INSTALLMENT);
        assertThat(quota.months()).isEqualTo(12);
        assertThat(quota.rows().get(1).installment()).isLessThan(base.rows().get(1).installment());
        assertThat(quota.rows().getLast().closing()).isEqualByComparingTo("0");
    }

    @Test void abonoMayorQueElSaldoSoloPagaElSaldo() {
        var p = plan("1000000", "0.01", 12, null, Map.of(1, bd("9000000")), Amortization.Extra.REDUCE_TERM);
        assertThat(p.months()).isEqualTo(1);
        assertThat(p.totalPaid()).isEqualByComparingTo("1010000");
    }

    @Test void rechazaCuotaQueNoCubreIntereses() {
        assertThatThrownBy(() -> plan("1000000", "0.02", 12, "20000", Map.of(), Amortization.Extra.REDUCE_TERM))
                .hasMessageContaining("no alcanza a cubrir los intereses");
    }

    @Test void vencimientosConservanElDiaEnMesesCortos() {
        var dates = plan("300", "0", 3, null, Map.of(), Amortization.Extra.REDUCE_TERM).rows().stream().map(Amortization.Row::dueDate).toList();
        assertThat(dates).containsExactly(JAN31, LocalDate.of(2027, 2, 28), LocalDate.of(2027, 3, 31));
    }

    // --- tarjetas
    @Test void compraDiferida() {
        var p = CardPurchase.plan(bd("1000000"), bd("0.02"), 3);
        assertThat(p.quotas()).extracting(CardPurchase.Quota::interest).usingElementComparator(BigDecimal::compareTo)
                .containsExactly(bd("20000.00"), bd("13333.33"), bd("6666.67"));
        assertThat(p.quotas().getLast().balance()).isEqualByComparingTo("0");
        assertThat(p.totalPaid()).isEqualByComparingTo("1040000.00");
        assertThat(CardPurchase.plan(bd("1000000"), bd("0.02"), 1).totalInterest()).isEqualByComparingTo("0");
    }

    @Test void fechaDePagoSegunCorte() {
        assertThat(CardPurchase.dueDateFor(LocalDate.of(2027, 1, 15), 15, 30)).isEqualTo("2027-01-30");
        assertThat(CardPurchase.dueDateFor(LocalDate.of(2027, 1, 16), 15, 30)).isEqualTo("2027-02-28");
        assertThat(CardPurchase.dueDateFor(LocalDate.of(2027, 1, 20), 25, 10)).isEqualTo("2027-02-10");
        assertThat(CardPurchase.nextDay(LocalDate.of(2027, 2, 10), 31)).isEqualTo("2027-02-28");
        assertThat(CardPurchase.nextDay(LocalDate.of(2027, 2, 10), 5)).isEqualTo("2027-03-05");
    }

    // --- recurrencias
    @Test void recurrencias() {
        LocalDate to = LocalDate.of(2027, 4, 30);
        assertThat(Recurrence.between(JAN31, null, Recurrence.Frequency.MONTHLY, JAN31, to))
                .containsExactly(JAN31, LocalDate.of(2027, 2, 28), LocalDate.of(2027, 3, 31), LocalDate.of(2027, 4, 30));
        assertThat(Recurrence.between(LocalDate.of(2027, 1, 15), null, Recurrence.Frequency.SEMIMONTHLY, JAN31, LocalDate.of(2027, 3, 1)))
                .containsExactly(LocalDate.of(2027, 2, 15), LocalDate.of(2027, 2, 28));
        assertThat(Recurrence.between(JAN31, LocalDate.of(2027, 2, 15), Recurrence.Frequency.WEEKLY, JAN31, to)).hasSize(3);
        assertThat(Recurrence.between(LocalDate.of(2028, 2, 29), null, Recurrence.Frequency.YEARLY, LocalDate.of(2029, 1, 1), LocalDate.of(2029, 12, 31)))
                .containsExactly(LocalDate.of(2029, 2, 28));
    }

    // --- flujo de caja
    @Test void flujoDetectaDeficitYSuRecuperacion() {
        LocalDate d = LocalDate.of(2027, 1, 1);
        var p = CashFlow.project(bd("100"), d, d.plusDays(30), List.of(
                new CashFlow.Event(d.plusDays(10), "Salario", "INCOME", bd("500"), null),
                new CashFlow.Event(d.plusDays(5), "Arriendo", "EXPENSE", bd("-300"), null),
                new CashFlow.Event(d.plusDays(40), "Fuera", "EXPENSE", bd("-999"), null)));
        assertThat(p.closing()).isEqualByComparingTo("300");
        assertThat(p.lowest()).isEqualByComparingTo("-200");
        assertThat(p.deficits()).containsExactly(new CashFlow.Deficit(d.plusDays(5), d.plusDays(10), bd("-200")));
        assertThat(p.steps()).hasSize(2);
    }

    @Test void elMismoDiaPrimeroSalen() {
        LocalDate d = LocalDate.of(2027, 1, 1);
        var p = CashFlow.project(bd("0"), d, d, List.of(new CashFlow.Event(d, "In", "INCOME", bd("10"), null),
                new CashFlow.Event(d, "Out", "EXPENSE", bd("-10"), null)));
        assertThat(p.lowest()).isEqualByComparingTo("-10");
        assertThat(p.closing()).isEqualByComparingTo("0");
    }

    // --- planeación
    @Test void metas() {
        assertThat(Planning.monthsToGoal(bd("0"), bd("1000"), bd("300"), BigDecimal.ZERO)).isEqualTo(4);
        assertThat(Planning.monthsToGoal(bd("1000"), bd("1000"), BigDecimal.ZERO, BigDecimal.ZERO)).isZero();
        assertThat(Planning.monthsToGoal(bd("0"), bd("1000"), BigDecimal.ZERO, BigDecimal.ZERO)).isNull();
        BigDecimal monthly = Planning.requiredMonthly(bd("0"), bd("1000"), BigDecimal.ZERO, 3);
        assertThat(monthly).isEqualByComparingTo("333.34");
        BigDecimal withRate = Planning.requiredMonthly(bd("500000"), bd("10000000"), bd("0.008"), 24);
        assertThat(Planning.savings(bd("500000"), withRate, bd("0.008"), 24).finalAmount()).isCloseTo(bd("10000000"), org.assertj.core.data.Offset.offset(bd("1")));
    }

    @Test void capacidadUsaElLimiteMasEstricto() {
        var c = Planning.capacity(bd("5000000"), bd("500000"), bd("4000000"), bd("30"), bd("0.01"), 12);
        assertThat(c.byLimit()).isEqualByComparingTo("1000000");
        assertThat(c.availableInstallment()).isEqualByComparingTo("500000");
        assertThat(Amortization.installment(c.maxLoan(), bd("0.01"), 12)).isLessThanOrEqualTo(bd("500000"));
        assertThat(Planning.capacity(bd("1000"), bd("900"), bd("500"), bd("30"), BigDecimal.ZERO, 12).maxLoan()).isEqualByComparingTo("0");
        assertThat(Planning.capacity(BigDecimal.ZERO, bd("1"), bd("0"), bd("30"), BigDecimal.ZERO, 12).debtRatioPercent()).isNull();
    }

    @Test void consolidacionComparaCostoTotalYNoSoloLaCuota() {
        var debts = List.of(new Planning.Debt(bd("1000000"), bd("0.02"), bd("100000")), new Planning.Debt(bd("2000000"), bd("0.025"), bd("150000")));
        var longer = Planning.consolidate(debts, bd("0.02"), 60, bd("50000"));
        assertThat(longer.totalDebt()).isEqualByComparingTo("3000000");
        assertThat(longer.monthlyRelief()).isPositive();
        assertThat(longer.totalSavings()).isNegative(); // cuota menor, pero costo total mayor
        assertThat(longer.totalSavings()).isEqualByComparingTo(longer.currentTotal().subtract(longer.newTotal()));
    }
}
