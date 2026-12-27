package com.fluia.transfer;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

class LocalFormatTest {
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {"1.234.567,89|1234567.89", "1,234,567.89|1234567.89", "$ 1.500|1500", "1500,5|1500.5", "12.50|12.50", "(2.000)|-2000", "-3.000,00|-3000", "500-|-500", "COP 7|7", "0|0"})
    void numeros(String text, String expected) { assertThat(LocalFormat.number(text)).isEqualByComparingTo(expected); }

    @ParameterizedTest @ValueSource(strings = {"abc", "1.23.4", "12,34,56", "1.2.3,4", "", "--5"})
    void numerosInvalidos(String text) { assertThat(LocalFormat.number(text)).isNull(); }

    @Test void fechas() {
        assertThat(LocalFormat.date("05/01/2027")).isEqualTo("2027-01-05");
        assertThat(LocalFormat.date("5-1-27")).isEqualTo("2027-01-05");
        assertThat(LocalFormat.date("2027-01-05 10:30")).isEqualTo("2027-01-05");
        assertThat(LocalFormat.date("31/02/2027")).isNull();
        assertThat(LocalFormat.date("mañana")).isNull();
    }

    @Test void neutralizaFormulas() {
        assertThat(TransferController.safe("=1+1")).isEqualTo("'=1+1");
        assertThat(TransferController.safe("Normal")).isEqualTo("Normal");
    }
}
