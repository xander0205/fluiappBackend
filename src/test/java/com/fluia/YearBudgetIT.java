package com.fluia;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

class YearBudgetIT extends ApiTest {
    static final int YEAR = TODAY.getYear(), M = TODAY.getMonthValue();

    static JsonNode named(JsonNode list, String name) { for (JsonNode n : list) if (name.equals(n.get("name").asString())) return n; throw new AssertionError(name + " no está en " + list); }
    static void is(JsonNode n, String field, String value) { assertThat(n.get(field).decimalValue()).as(field).isEqualByComparingTo(new BigDecimal(value)); }

    @Test void comparaCadaPagoConLoPresupuestadoYConElAnterior() {
        User u = new User("ana");
        UUID bank = u.account("Banco", "BANK", "90000");
        UUID loan = u.account("Casa", "LOAN", "50000", Map.of("loan", Map.of("loanType", "MORTGAGE", "rate", 1, "rateType", "MV", "remainingInstallments", 100, "paymentDay", 5)));
        // Semanal: hay dos vencimientos recientes sin depender del día en que corre la prueba.
        UUID mortgage = ok(u.post("/recurring", Map.of("kind", "OBLIGATION", "name", "Hipoteca", "amount", 1000, "debtAccountId", loan, "accountId", bank, "frequency", "WEEKLY", "startDate", TODAY.minusDays(7).toString()))).id();
        ok(u.put("/budgets/years/" + YEAR + "/recurring", Map.of("id", mortgage, "fromMonth", M, "toMonth", M, "amount", 1000)));
        Map<String, Object> pay = new HashMap<>(Map.of("accountId", bank, "amount", 1000, "interest", 500, "date", TODAY.toString()));
        ok(u.post("/recurring/" + mortgage + "/occurrences/" + TODAY.minusDays(7) + "/confirm", pay));
        pay.put("amount", 1050);
        String warnings = ok(u.post("/recurring/" + mortgage + "/occurrences/" + TODAY + "/confirm", pay)).body().get("warnings").toString();
        assertThat(warnings).contains("más de lo presupuestado");
        JsonNode c = named(u.get("/budgets/years/" + YEAR).body().get("commitments"), "Hipoteca");
        is(c, "change", "50");
        is(c, "changePercent", "5");
        is(c.get("cells").get(M - 1), "budget", "1000");
        assertThat(u.get("/budgets/years/" + YEAR).body().get("months").get(M - 1).get("expenseActual").decimalValue()).as("los intereses van en la deuda").isEqualByComparingTo("0");
        // Cambiar el valor del recurrente no altera lo ya presupuestado.
        ok(u.put("/recurring/" + mortgage, Map.of("kind", "OBLIGATION", "name", "Hipoteca", "amount", 1050, "debtAccountId", loan, "accountId", bank, "frequency", "WEEKLY", "startDate", TODAY.minusDays(7).toString())));
        is(named(u.get("/budgets/years/" + YEAR).body().get("commitments"), "Hipoteca").get("cells").get(M - 1), "budget", "1000");
    }

    @Test void separaLosAniosYRespetaLaFrecuencia() {
        User u = new User("ana");
        UUID bank = u.account("Banco", "BANK", "90000"), home = u.category("HOUSING");
        int next = YEAR + 1;
        ok(u.post("/recurring", Map.of("kind", "EXPENSE", "name", "Arriendo", "amount", 100, "categoryId", home, "accountId", bank, "frequency", "MONTHLY", "startDate", next + "-01-05")));
        UUID tax = ok(u.post("/recurring", Map.of("kind", "EXPENSE", "name", "Predial", "amount", 60, "categoryId", home, "accountId", bank, "frequency", "QUARTERLY", "startDate", next + "-02-05"))).id();
        JsonNode y = u.get("/budgets/years/" + next).body();
        is(named(y.get("commitments"), "Arriendo"), "budgeted", "1200");
        is(named(y.get("commitments"), "Predial"), "budgeted", "240");
        JsonNode category = y.get("categories").get(0);
        is(category, "budgeted", "1440");
        is(category.get("cells").get(1), "fixed", "160");
        is(y, "expenseEstimated", "1440");
        is(y, "expenseDifference", "0");
        assertThat(u.get("/budgets/years/" + YEAR).body().get("commitments")).isEmpty();
        assertThat(u.get("/budgets/years/" + YEAR).body().get("categories")).isEmpty();

        ok(u.put("/budgets/years/" + next + "/category", Map.of("id", home, "fromMonth", 7, "toMonth", 12, "amount", 200)));
        is(u.get("/budgets/years/" + next).body().get("categories").get(0), "budgeted", "1920");
        assertThat(u.put("/budgets/years/" + next + "/recurring", Map.of("id", tax, "fromMonth", 3, "toMonth", 4, "amount", 70)).detail()).contains("no tiene cobros");
        assertThat(u.put("/budgets/years/" + next + "/category", Map.of("id", home, "fromMonth", 7, "toMonth", 6, "amount", 1)).status()).isEqualTo(422);
        assertThat(ok(u.post("/budgets/years/" + (next + 1) + "/copy-categories", null)).body().asInt()).isEqualTo(6);
        User other = new User("luis"), viewer = new User("eva");
        assertThat(other.get("/api/households/" + u.home + "/budgets/years/" + next).status()).isEqualTo(404);
        assertThat(other.put("/budgets/years/" + next + "/recurring", Map.of("id", tax, "fromMonth", 2, "toMonth", 2, "amount", 70)).status()).isEqualTo(404);
        viewer.joins(u, "VIEWER");
        assertThat(viewer.put("/budgets/years/" + next + "/category", Map.of("id", home, "fromMonth", 1, "toMonth", 1, "amount", 1)).status()).isEqualTo(403);
    }

    @Test void laCategoriaMuestraSiVasPorEncimaYElGrupoNoSeSumaDosVeces() {
        User u = new User("ana");
        UUID bank = u.account("Banco", "BANK", "9000"), food = u.category("FOOD");
        UUID sub = ok(u.post("/categories", Map.of("name", "Restaurantes", "kind", "EXPENSE", "parentId", food))).id();
        ok(u.put("/budgets/years/" + YEAR + "/category", Map.of("id", food, "fromMonth", M, "toMonth", M, "amount", 100)));
        ok(u.put("/budgets/years/" + YEAR + "/category", Map.of("id", sub, "fromMonth", M, "toMonth", M, "amount", 40)));
        ok(u.txn("EXPENSE", bank, null, null, "130", Map.of("categoryId", sub)));
        JsonNode y = u.get("/budgets/years/" + YEAR).body();
        is(y.get("months").get(M - 1), "expenseBudget", "100");
        is(y, "expenseDifference", "30");
        is(named(y.get("categories"), "Restaurantes"), "difference", "90");
        is(y, "expenseEstimated", "130");
    }

    static JsonNode month(User u, int year, int month) { return u.get("/budgets/years/" + year).body().get("months").get(month - 1); }
    static Map<String, Object> expense(String name, int amount, UUID category, UUID account, String start) {
        return new HashMap<>(Map.of("kind", "EXPENSE", "name", name, "amount", amount, "categoryId", category, "accountId", account, "frequency", "MONTHLY", "startDate", start));
    }

    @Test void losRecurrentesYLasCuotasSumanSolosEnCadaMesSinContarDosVeces() {
        User u = new User("ana");
        int next = YEAR + 1;
        UUID bank = u.account("Banco", "BANK", "90000"), card = u.account("Visa", "CREDIT_CARD", "500", Map.of("card", Map.of("creditLimit", 2000))), services = u.category("UTILITIES"), food = u.category("FOOD");
        UUID phoneCategory = ok(u.post("/categories", Map.of("name", "Celular", "kind", "EXPENSE", "parentId", services))).id();
        ok(u.post("/recurring", expense("Línea", 40, phoneCategory, bank, next + "-01-05")));
        ok(u.post("/recurring", expense("Energía", 60, services, bank, next + "-01-10")));
        ok(u.post("/recurring", Map.of("kind", "INCOME", "name", "Salario", "amount", 1000, "accountId", bank, "frequency", "MONTHLY", "startDate", next + "-01-30")));
        ok(u.post("/recurring", Map.of("kind", "OBLIGATION", "name", "Préstamo", "amount", 300, "accountId", bank, "frequency", "MONTHLY", "startDate", next + "-01-05")));
        ok(u.post("/recurring", Map.of("kind", "OBLIGATION", "name", "Pago Visa", "amount", 50, "debtAccountId", card, "accountId", bank, "frequency", "MONTHLY", "startDate", next + "-01-05")));
        JsonNode m = month(u, next, 3);
        is(m, "incomeBudget", "1000");
        is(m, "expenseBudget", "100");
        is(m, "debtBudget", "300");
        is(m, "cardBudget", "50");
        assertThat(m.get("lines").toString()).contains("Línea", "Energía", "Salario", "Préstamo").doesNotContain("Pago Visa");

        // El presupuesto del grupo incluye sus recurrentes; si ellos suman más, mandan ellos.
        ok(u.put("/budgets/years/" + next + "/category", Map.of("id", services, "fromMonth", 1, "toMonth", 6, "amount", 150)));
        ok(u.put("/budgets/years/" + next + "/category", Map.of("id", services, "fromMonth", 7, "toMonth", 12, "amount", 70)));
        ok(u.put("/budgets/years/" + next + "/category", Map.of("id", food, "fromMonth", 1, "toMonth", 12, "amount", 200)));
        is(month(u, next, 3), "expenseBudget", "350");
        is(month(u, next, 8), "expenseBudget", "300");
        JsonNode cell = named(u.get("/budgets/years/" + next).body().get("categories"), "Servicios públicos y telecomunicaciones").get("cells").get(7);
        is(cell, "budget", "100");
        is(cell, "own", "70");
        // La vista del mes dice lo mismo que la del año.
        is(u.get("/budgets?month=" + next + "-08").body(), "budgeted", "300");
        for (JsonNode x : u.get("/budgets/years/" + next).body().get("months")) {
            BigDecimal sum = BigDecimal.ZERO;
            for (JsonNode l : x.get("lines")) if (l.get("kind").asString().equals("EXPENSE")) sum = sum.add(l.get("budget").decimalValue());
            is(x, "expenseBudget", sum.toPlainString());
        }
    }

    @Test void elPresupuestoSigueAlRecurrenteHastaElPrimerPago() {
        User u = new User("ana");
        UUID bank = u.account("Banco", "BANK", "90000"), home = u.category("HOUSING");
        var body = expense("Internet", 100, home, bank, TODAY.toString());
        UUID id = ok(u.post("/recurring", body)).id();
        is(month(u, YEAR, M), "expenseBudget", "100");
        is(month(u, YEAR + 1, 6), "expenseBudget", "100");
        body.put("amount", 120);
        ok(u.put("/recurring/" + id, body));
        is(month(u, YEAR, M), "expenseBudget", "120");
        String warnings = ok(u.post("/recurring/" + id + "/occurrences/" + TODAY + "/confirm", Map.of("accountId", bank, "amount", 130, "date", TODAY.toString()))).body().get("warnings").toString();
        assertThat(warnings).contains("más de lo presupuestado");
        body.put("amount", 130);
        ok(u.put("/recurring/" + id, body));
        is(month(u, YEAR, M), "expenseBudget", "120");
        is(month(u, YEAR, M), "expenseActual", "130");
        is(month(u, YEAR + 1, 6), "expenseBudget", "130");
        JsonNode view = u.get("/budgets?month=" + TODAY.toString().substring(0, 7)).body();
        is(view, "budgeted", "120");
        is(view, "unbudgeted", "0");
        assertThat(view.at("/rows/0/id").isNull()).isTrue();
        // Quitar el recurrente quita lo que aún no se había pagado.
        ok(u.delete("/recurring/" + id));
        is(month(u, YEAR + 1, 6), "expenseBudget", "0");
    }

    @Test void unaFechaOmitidaQueYaNoSeCobraNoDescuentaUnaCuota() {
        User u = new User("ana");
        int next = YEAR + 1;
        UUID bank = u.account("Banco", "BANK", "90000");
        var body = new HashMap<String, Object>(Map.of("kind", "OBLIGATION", "name", "Casa", "amount", 100, "accountId", bank, "frequency", "MONTHLY", "startDate", next + "-01-30"));
        UUID id = ok(u.post("/recurring", body)).id();
        ok(u.post("/recurring/" + id + "/occurrences/" + next + "-01-30/skip", null));
        body.put("startDate", next + "-01-05");
        ok(u.put("/recurring/" + id, body));
        JsonNode c = named(u.get("/budgets/years/" + next).body().get("commitments"), "Casa");
        is(c, "budgeted", "1200");
        is(c, "estimated", "1200");
        assertThat(c.get("difference").isNull()).isTrue();
    }
}
