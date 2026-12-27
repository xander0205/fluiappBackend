package com.fluia;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.Test;

class LedgerIT extends ApiTest {
    static final Map<String, Object> CARD = Map.of("card", Map.of("creditLimit", 5000000, "cutDay", 15, "dueDay", 30, "annualRate", 24));
    static Map<String, Object> loan(String rate, int months) { return Map.of("loan", Map.of("loanType", "PERSONAL", "rate", rate, "rateType", "MV", "remainingInstallments", months, "paymentDay", 5, "insurance", 10000)); }

    @Test void laCompraConTarjetaEsGastoYSuPagoNo() {
        User u = new User("ana");
        UUID bank = u.account("Banco", "BANK", "1000000"), card = u.account("Tarjeta", "CREDIT_CARD", "0", CARD);
        ok(u.txn("EXPENSE", card, null, "FOOD", "200000"));
        assertThat(u.balance(card)).isEqualByComparingTo("-200000");
        assertThat(u.month().at("/current/expense").decimalValue()).isEqualByComparingTo("200000");
        ok(u.txn("DEBT_PAYMENT", bank, card, null, "150000"));
        assertThat(u.balance(card)).isEqualByComparingTo("-50000");
        assertThat(u.balance(bank)).isEqualByComparingTo("850000");
        assertThat(u.month().at("/current/expense").decimalValue()).isEqualByComparingTo("200000");
        assertThat(u.get("/accounts/" + card).num("/card/available")).isEqualByComparingTo("4950000");
        assertThat(u.txn("INCOME", null, card, "SALARY", "1").status()).isEqualTo(422);
        assertThat(u.txn("DEBT_PAYMENT", bank, card, null, "100", Map.of("interest", 10)).status()).isEqualTo(422);
    }

    @Test void elPagoDeCreditoSeparaCapitalYCostos() {
        User u = new User("ana");
        UUID bank = u.account("Banco", "BANK", "1000000"), loan = u.account("Crédito", "LOAN", "1000000", loan("1", 12));
        ok(u.txn("DEBT_PAYMENT", bank, loan, null, "98848.79", Map.of("interest", "10000", "insurance", "10000")));
        assertThat(u.balance(loan)).isEqualByComparingTo("-921151.21");
        assertThat(u.balance(bank)).isEqualByComparingTo("901151.21");
        assertThat(u.month().at("/current/expense").decimalValue()).isEqualByComparingTo("20000");
        assertThat(u.get("/accounts/" + loan).body().at("/loan/installmentsLeft").asInt()).isEqualTo(11);
        assertThat(u.txn("DEBT_PAYMENT", bank, loan, null, "100", Map.of("interest", 101)).status()).isEqualTo(422);
        assertThat(u.txn("DEBT_PAYMENT", bank, loan, null, "950000").detail()).contains("supera lo que se debe");
        var rows = u.get("/accounts/" + loan + "/schedule").body().get("rows");
        assertThat(rows.get(rows.size() - 1).get("closing").decimalValue()).isEqualByComparingTo("0");
    }

    @Test void transferenciasNiAjustesSonIngresoOGasto() {
        User u = new User("ana");
        UUID a = u.account("A", "BANK", "500"), b = u.account("B", "SAVINGS", "0"), card = u.account("T", "CREDIT_CARD", "0", CARD);
        ok(u.txn("TRANSFER", a, b, null, "200"));
        ok(u.txn("TRANSFER", card, b, null, "1000")); // avance: sube el efectivo y la deuda
        var r = ok(u.post("/accounts/" + a + "/reconcile", Map.of("date", TODAY.toString(), "statementBalance", 310, "adjust", true)));
        assertThat(r.num("/difference")).isEqualByComparingTo("10");
        assertThat(u.balance(a)).isEqualByComparingTo("310");
        assertThat(u.balance(b)).isEqualByComparingTo("1200");
        assertThat(u.balance(card)).isEqualByComparingTo("-1000");
        var d = u.month();
        assertThat(d.at("/current/income").decimalValue()).isEqualByComparingTo("0");
        assertThat(d.at("/current/expense").decimalValue()).isEqualByComparingTo("0");
        assertThat(d.at("/netWorth/net").decimalValue()).isEqualByComparingTo("510");
    }

    @Test void cobraEl4x1000SoloDondeCorresponde() {
        User u = new User("ana");
        UUID taxed = u.account("Gravada", "BANK", "1000000", Map.of("gmfApplies", true, "institution", "Banco Uno")), same = u.account("Hermana", "SAVINGS", "0", Map.of("institution", "banco uno")),
                other = u.account("Otra", "SAVINGS", "1000000", Map.of("institution", "Banco Dos"));
        assertThat(ok(u.txn("EXPENSE", taxed, null, "FOOD", "100000")).num("/gmf")).isEqualByComparingTo("400");
        assertThat(ok(u.txn("TRANSFER", taxed, same, null, "100000")).num("/gmf")).isEqualByComparingTo("0");
        assertThat(ok(u.txn("TRANSFER", taxed, other, null, "100000")).num("/gmf")).isEqualByComparingTo("400");
        assertThat(ok(u.txn("EXPENSE", taxed, null, "FOOD", "100000", Map.of("applyGmf", false))).num("/gmf")).isEqualByComparingTo("0");
        assertThat(ok(u.txn("EXPENSE", other, null, "FOOD", "100000")).num("/gmf")).isEqualByComparingTo("0");
        assertThat(u.balance(taxed)).isEqualByComparingTo("599200");
        db.sql("INSERT INTO tax_rule VALUES ('GMF_OWN_TRANSFER_EXEMPT',0,?,NULL,'prueba')").param(TODAY).update();
        try { assertThat(ok(u.txn("TRANSFER", taxed, other, null, "1000")).num("/gmf")).isEqualByComparingTo("0"); }
        finally { db.sql("DELETE FROM tax_rule WHERE code='GMF_OWN_TRANSFER_EXEMPT'").update(); }
    }

    @Test void anularYEditarRevierteTambienEl4x1000() {
        User u = new User("ana");
        UUID bank = u.account("Banco", "BANK", "1000", Map.of("gmfApplies", true));
        UUID id = ok(u.txn("EXPENSE", bank, null, "FOOD", "500")).id();
        assertThat(u.balance(bank)).isEqualByComparingTo("498");
        var edited = ok(u.put("/transactions/" + id, Map.of("type", "EXPENSE", "fromAccountId", bank, "categoryId", u.category("FOOD"), "amount", 250, "date", TODAY.toString(), "description", "Corregido")));
        assertThat(u.balance(bank)).isEqualByComparingTo("749");
        assertThat(u.delete("/transactions/" + id).status()).isEqualTo(409);
        ok(u.delete("/transactions/" + edited.id()));
        assertThat(u.balance(bank)).isEqualByComparingTo("1000");
    }

    @Test void validaDatosYSaldos() {
        User u = new User("ana");
        UUID cash = u.account("Efectivo", "CASH", "100"), bank = u.account("Banco", "BANK", "100");
        assertThat(u.txn("EXPENSE", cash, null, "FOOD", "100.01").detail()).contains("No hay saldo suficiente");
        assertThat(u.balance(cash)).isEqualByComparingTo("100");
        assertThat(ok(u.txn("EXPENSE", bank, null, "FOOD", "150")).body().get("warnings").get(0).asString()).contains("sobregirada");
        assertThat(u.txn("EXPENSE", cash, null, "FOOD", "0").status()).isEqualTo(400);
        assertThat(u.txn("EXPENSE", cash, null, "FOOD", "1.234").status()).isEqualTo(400);
        assertThat(u.txn("EXPENSE", cash, null, "SALARY", "1").status()).isEqualTo(422);
        assertThat(u.txn("EXPENSE", cash, null, null, "1").status()).isEqualTo(422);
        assertThat(u.txn("TRANSFER", cash, cash, null, "1").status()).isEqualTo(422);
        assertThat(u.txn("EXPENSE", cash, null, "FOOD", "1", Map.of("date", TODAY.plusDays(1).toString())).status()).isEqualTo(422);
        assertThat(u.txn("EXPENSE", cash, null, "FOOD", "1", Map.of("date", TODAY.minusDays(101).toString())).detail()).contains("ya está incluido");
    }

    @Test void anularUnIngresoNoDejaEfectivoNegativo() {
        User u = new User("ana");
        UUID cash = u.account("Efectivo", "CASH", "0");
        UUID income = ok(u.txn("INCOME", null, cash, "SALARY", "100")).id();
        ok(u.txn("EXPENSE", cash, null, "FOOD", "80"));
        assertThat(u.delete("/transactions/" + income).status()).isEqualTo(422);
        assertThat(u.balance(cash)).isEqualByComparingTo("20");
    }

    @Test void operacionesSimultaneasNoGastanDosVeces() throws Exception {
        User u = new User("ana");
        UUID cash = u.account("Efectivo", "CASH", "100");
        UUID food = u.category("FOOD");
        Callable<Integer> spend = () -> u.post("/transactions", Map.of("type", "EXPENSE", "fromAccountId", cash, "categoryId", food, "amount", 30, "date", TODAY.toString(), "description", "x")).status();
        try (var pool = Executors.newFixedThreadPool(8)) {
            int created = 0;
            for (var f : pool.invokeAll(java.util.Collections.nCopies(8, spend))) if (f.get() == 201) created++;
            assertThat(created).isEqualTo(3);
        }
        assertThat(u.balance(cash)).isEqualByComparingTo("10");
    }

    @Test void repartoDeGastosCompartidos() {
        User ana = new User("ana"), luis = new User("luis");
        luis.joins(ana, "MEMBER");
        UUID bank = ana.account("Banco", "BANK", "1000");
        var shares = List.of(Map.of("userId", ana.id, "amount", 60), Map.of("userId", luis.id, "amount", 40));
        ok(ana.txn("EXPENSE", bank, null, "FOOD", "100", Map.of("shares", shares)));
        assertThat(ana.txn("EXPENSE", bank, null, "FOOD", "101", Map.of("shares", shares)).status()).isEqualTo(422);
        assertThat(share(ana, luis.id)).isEqualByComparingTo("-40");
        ok(luis.post("/settlements", Map.of("fromUserId", luis.id, "toUserId", ana.id, "amount", 40, "settledOn", TODAY.toString())));
        assertThat(share(ana, luis.id)).isEqualByComparingTo("0");
        assertThat(share(ana, ana.id)).isEqualByComparingTo("0");
    }

    BigDecimal share(User who, UUID person) {
        for (var b : who.get("/shared-balance").body()) if (b.get("userId").asString().equals(person.toString())) return b.get("balance").decimalValue();
        throw new AssertionError();
    }
}
