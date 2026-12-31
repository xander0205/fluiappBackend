package com.fluia;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.YearMonth;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

class PlanningIT extends ApiTest {
    @Test void elPeriodoFacturadoAvanzaConCadaVencimientoYQuedaEnElPago() throws Exception {
        User u = new User("ana");
        UUID bank = u.account("Banco", "BANK", "1000");
        var start = java.time.YearMonth.from(TODAY).minusMonths(1);
        var body = new java.util.HashMap<String, Object>(Map.of("kind", "EXPENSE", "name", "Celular", "amount", 40, "categoryId", u.category("UTILITIES"), "accountId", bank, "frequency", "MONTHLY", "startDate", TODAY.minusDays(2).toString()));
        assertThat(u.post("/recurring", with(body, "periodStart", start.atDay(1))).detail()).contains("inicio y el fin");
        assertThat(u.post("/recurring", with(with(body, "periodStart", start.atDay(9)), "periodEnd", start.atDay(8))).detail()).contains("terminar después");
        assertThat(u.post("/recurring", with(with(with(body, "kind", "INCOME"), "periodStart", start.atDay(1)), "periodEnd", start.atEndOfMonth())).status()).isEqualTo(422);
        UUID id = ok(u.post("/recurring", with(with(body, "periodStart", start.atDay(1)), "periodEnd", start.atEndOfMonth()))).id();
        var due = u.get("/recurring/due?days=45").body();
        assertThat(due.get(0).get("periodEnd").asString()).isEqualTo(start.atEndOfMonth().toString());
        assertThat(due.get(1).get("periodStart").asString()).isEqualTo(start.plusMonths(1).atDay(1).toString());
        assertThat(due.get(1).get("periodEnd").asString()).as("un mes completo sigue completo").isEqualTo(start.plusMonths(1).atEndOfMonth().toString());
        ok(u.post("/recurring/" + id + "/occurrences/" + TODAY.minusDays(2) + "/confirm", Map.of("accountId", bank, "amount", 41, "date", TODAY.toString())));
        assertThat(u.get("/transactions").body().at("/items/0/notes").asString()).startsWith("Factura del ");
    }
    private static Map<String, Object> with(Map<String, Object> m, String k, Object v) { var r = new java.util.HashMap<>(m); r.put(k, v.toString()); return r; }

    static final String MONTH = YearMonth.from(TODAY).toString();

    @Test void reservarNoEsGastarPeroReduceLoDisponible() {
        User u = new User("ana");
        UUID bank = u.account("Banco", "BANK", "1000");
        UUID goal = ok(u.post("/pockets", Map.of("name", "Viaje", "kind", "GOAL", "accountId", bank, "targetAmount", 900, "targetDate", TODAY.plusMonths(6).toString()))).id();
        ok(u.post("/pockets/" + goal + "/movements", Map.of("direction", "IN", "amount", 300)));
        assertThat(u.balance(bank)).isEqualByComparingTo("1000");
        assertThat(u.get("/accounts/" + bank).num("/available")).isEqualByComparingTo("700");
        assertThat(u.month().at("/current/expense").decimalValue()).isEqualByComparingTo("0");
        assertThat(u.post("/pockets/" + goal + "/movements", Map.of("direction", "IN", "amount", 701)).status()).isEqualTo(422);
        assertThat(u.post("/pockets/" + goal + "/movements", Map.of("direction", "OUT", "amount", 301)).status()).isEqualTo(422);
        JsonNode g = u.get("/pockets").body().get(0);
        assertThat(g.get("requiredMonthly").decimalValue()).isEqualByComparingTo("100");
        assertThat(g.get("status").asString()).isEqualTo("ON_TRACK");
        assertThat(ok(u.txn("EXPENSE", bank, null, "FOOD", "800")).body().get("warnings").get(0).asString()).contains("dinero reservado");
    }

    @Test void presupuestoSumaSubcategoriasYAvisa() {
        User u = new User("ana");
        UUID bank = u.account("Banco", "BANK", "1000"), food = u.category("FOOD");
        UUID sub = ok(u.post("/categories", Map.of("name", "Restaurantes", "kind", "EXPENSE", "parentId", food))).id();
        ok(u.put("/budgets", Map.of("month", MONTH, "categoryId", food, "amount", 100)));
        ok(u.txn("EXPENSE", bank, null, "FOOD", "60"));
        ok(u.txn("EXPENSE", bank, null, null, "50", Map.of("categoryId", sub)));
        ok(u.txn("EXPENSE", bank, null, "LEISURE", "5"));
        JsonNode m = u.get("/budgets?month=" + MONTH).body();
        assertThat(m.at("/rows/0/spent").decimalValue()).isEqualByComparingTo("110");
        assertThat(m.at("/rows/0/status").asString()).isEqualTo("EXCEEDED");
        assertThat(m.at("/unbudgeted").decimalValue()).isEqualByComparingTo("5");
        assertThat(u.post("/notifications/refresh", null).text()).contains("Superaste el presupuesto de Alimentación");
        int first = u.post("/notifications/refresh", null).body().size();
        assertThat(u.post("/notifications/refresh", null).body()).hasSize(first);
        assertThat(ok(u.post("/budgets/copy", Map.of("from", MONTH, "to", YearMonth.from(TODAY).plusMonths(1).toString()))).body().asInt()).isEqualTo(1);
        assertThat(u.put("/budgets", Map.of("month", MONTH, "categoryId", u.category("SALARY"), "amount", 1)).status()).isEqualTo(422);
    }

    @Test void flujoDeCajaNoDuplicaDeudasVinculadas() {
        User u = new User("ana");
        UUID bank = u.account("Banco", "BANK", "1000");
        int due = TODAY.plusDays(10).getDayOfMonth();
        UUID card = u.account("Tarjeta", "CREDIT_CARD", "300", Map.of("card", Map.of("creditLimit", 1000, "dueDay", due)));
        assertThat(u.get("/cashflow?days=20").num("/projection/closing")).isEqualByComparingTo("700");
        ok(u.post("/recurring", Map.of("kind", "OBLIGATION", "name", "Pago tarjeta", "amount", 200, "debtAccountId", card, "accountId", bank, "frequency", "MONTHLY", "startDate", TODAY.plusDays(5).toString())));
        assertThat(u.get("/cashflow?days=20").num("/projection/closing")).isEqualByComparingTo("800");
        ok(u.post("/recurring", Map.of("kind", "INCOME", "name", "Salario", "amount", 500, "frequency", "MONTHLY", "startDate", TODAY.plusDays(15).toString())));
        ok(u.post("/recurring", Map.of("kind", "EXPENSE", "name", "Arriendo", "amount", 1100, "frequency", "MONTHLY", "startDate", TODAY.plusDays(3).toString())));
        var r = u.get("/cashflow?days=20");
        assertThat(r.num("/projection/closing")).isEqualByComparingTo("200");
        assertThat(r.num("/projection/lowest")).isEqualByComparingTo("-300");
        assertThat(r.body().at("/projection/deficits")).hasSize(1);
        for (int d : new int[] {15, 30, 60, 90, 365}) ok(u.get("/cashflow?days=" + d));
    }

    @Test void elFlujoSumaElPresupuestoSinContarDosVeces() {
        User u = new User("ana");
        UUID bank = u.account("Banco", "BANK", "5000"), food = u.category("FOOD");
        UUID sub = ok(u.post("/categories", Map.of("name", "Restaurantes", "kind", "EXPENSE", "parentId", food))).id();
        // Mes siguiente completo: así el resultado no depende del día en que se corre la prueba.
        YearMonth next = YearMonth.from(TODAY).plusMonths(1);
        int days = (int) java.time.temporal.ChronoUnit.DAYS.between(TODAY, next.atEndOfMonth());
        ok(u.put("/budgets", Map.of("month", next.toString(), "categoryId", food, "amount", 1000)));
        ok(u.put("/budgets", Map.of("month", next.toString(), "categoryId", sub, "amount", 200)));
        ok(u.post("/recurring", Map.of("kind", "EXPENSE", "name", "Mercado fijo", "amount", 300, "categoryId", sub, "accountId", bank, "frequency", "MONTHLY", "startDate", next.atDay(10).toString())));
        assertThat(u.get("/cashflow?days=" + days).num("/projection/closing")).isEqualByComparingTo("4700");
        var r = u.get("/cashflow?budget=true&days=" + days);
        assertThat(r.num("/projection/closing")).isEqualByComparingTo("4000");
        assertThat(r.text()).contains("Lo que queda de Alimentación").contains("Sin presupuesto para");
        // Lo ya gastado baja lo que queda, y pasarse del presupuesto no suma dinero.
        ok(u.put("/budgets", Map.of("month", MONTH, "categoryId", food, "amount", 500)));
        ok(u.txn("EXPENSE", bank, null, "FOOD", "100"));
        assertThat(u.get("/cashflow?budget=true&days=" + days).num("/projection/closing")).isEqualByComparingTo("3500");
        ok(u.txn("EXPENSE", bank, null, "FOOD", "600"));
        assertThat(u.get("/cashflow?budget=true&days=" + days).num("/projection/closing")).isEqualByComparingTo("3300");
    }

    @Test void confirmarUnVencimientoSoloUnaVez() {
        User u = new User("ana");
        UUID bank = u.account("Banco", "BANK", "1000"), loan = u.account("Crédito", "LOAN", "500", Map.of("loan", Map.of("loanType", "PERSONAL", "rate", 1, "rateType", "MV", "remainingInstallments", 5, "paymentDay", 5)));
        UUID id = ok(u.post("/recurring", Map.of("kind", "OBLIGATION", "name", "Cuota", "amount", 100, "frequency", "MONTHLY", "startDate", TODAY.toString()))).id();
        String path = "/recurring/" + id + "/occurrences/" + TODAY;
        Map<String, Object> pay = Map.of("accountId", bank, "amount", 100, "interest", 5, "date", TODAY.toString());
        assertThat(u.post(path + "/confirm", pay).detail()).contains("Elige la tarjeta o el crédito");
        var withDebt = new java.util.HashMap<>(pay);
        withDebt.put("debtAccountId", loan);
        UUID txn = ok(u.post(path + "/confirm", withDebt)).id();
        assertThat(u.post(path + "/confirm", withDebt).status()).isEqualTo(409);
        assertThat(u.balance(loan)).isEqualByComparingTo("-405");
        ok(u.delete("/transactions/" + txn));
        assertThat(u.get("/recurring/due?days=0").body()).hasSize(1);
        assertThat(u.post("/recurring/" + id + "/occurrences/" + TODAY.plusDays(1) + "/skip", null).status()).isEqualTo(422);
    }

    @Test void patrimonioIncluyeBienesYDeudas() {
        User u = new User("ana");
        u.account("Banco", "BANK", "1000");
        u.account("Tarjeta", "CREDIT_CARD", "400", Map.of("card", Map.of("creditLimit", 1000)));
        UUID car = ok(u.post("/assets", Map.of("name", "Carro", "kind", "VEHICLE", "value", 5000, "valuedOn", TODAY.minusDays(40).toString()))).id();
        ok(u.post("/assets/" + car + "/valuations", Map.of("value", 4500, "valuedOn", TODAY.toString())));
        var h = u.get("/net-worth?months=3").body();
        assertThat(h).hasSize(3);
        assertThat(h.get(2).get("net").decimalValue()).isEqualByComparingTo("5100");
        ok(u.get("/reports?from=" + YearMonth.from(TODAY).minusMonths(3) + "&to=" + MONTH));
    }

    @Test void simuladores() {
        User u = new User("ana");
        Map<String, Object> rate = Map.of("value", 1, "type", "MV");
        var p = ok(u.post("/api/simulators/prepayment", Map.of("balance", 1000000, "rate", rate, "months", 12, "monthlyExtra", 50000)));
        assertThat(p.num("/reduceTerm/interestSaved")).isPositive();
        assertThat(p.body().at("/reduceTerm/monthsSaved").asInt()).isPositive();
        assertThat(ok(u.post("/api/simulators/card-purchase", Map.of("amount", 100, "rate", rate, "installments", new int[] {1, 12}))).body()).hasSize(2);
        assertThat(u.post("/api/simulators/prepayment", Map.of("balance", 1000000, "rate", Map.of("value", 5, "type", "MV"), "months", 12, "installment", 100)).detail()).contains("no alcanza");
        ok(u.post("/api/simulators/savings", Map.of("initial", 0, "monthly", 100, "rate", rate, "months", 12, "target", 5000)));
        ok(u.post("/api/simulators/debt-capacity", Map.of("income", 100, "debtPayments", 10, "commitments", 20, "limitPercent", 30, "rate", rate, "months", 12)));
        ok(u.post("/api/simulators/compare-rates", Map.of("amount", 100, "options", java.util.List.of(Map.of("name", "A", "rate", rate, "months", 12)))));
        ok(u.post("/api/simulators/consolidation", Map.of("debts", java.util.List.of(Map.of("balance", 1000, "rate", rate, "installment", 100)), "rate", rate, "months", 12)));
        ok(u.post("/simulators/scenario", Map.of("incomePercent", -10, "expensePercent", 5, "days", 30)));
    }
}
