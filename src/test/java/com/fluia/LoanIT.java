package com.fluia;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

class LoanIT extends ApiTest {
    static Map<String, Object> loan(String type, Map<String, Object> more) {
        var l = new HashMap<String, Object>(Map.of("loanType", type, "rate", 12, "rateType", "NMV", "remainingInstallments", 120, "paymentDay", 5));
        l.putAll(more);
        return Map.of("loan", l);
    }
    static Map<String, Object> type(String name) { return Map.of("name", name, "description", "Nota", "hidden", false); }
    static UUID id(Response r) { return UUID.fromString(r.body().asString()); }

    @Test void guardaLosDatosDelExtractoYProyectaPorDias() {
        User u = new User("ana");
        UUID id = u.account("Casa", "LOAN", "100000000", loan("HOUSING_LEASE", Map.of("dayCount", "DAYS_360", "agreedInstallments", 180, "lastDigits", "0042", "rateBehavior", "FIXED", "originalAmount", 120000000, "startDate", "2020-01-05", "installment", 1500000)));
        JsonNode l = ok(u.get("/accounts/" + id)).body().get("loan");
        assertThat(l.get("loanTypeName").asString()).isEqualTo("Leasing habitacional");
        assertThat(l.get("agreedInstallments").asInt()).isEqualTo(180);
        assertThat(l.get("lastDigits").asString()).isEqualTo("0042");
        assertThat(l.get("startDate").asString()).isEqualTo("2020-01-05");
        JsonNode rows = ok(u.get("/accounts/" + id + "/schedule")).body().get("rows"), first = rows.get(0);
        assertThat(l.get("projectedInstallments").asInt()).isEqualTo(rows.size());
        var due = java.time.LocalDate.parse(first.get("dueDate").asString());
        long days = java.time.temporal.ChronoUnit.DAYS.between(due.minusMonths(1), due);
        assertThat(first.get("interest").decimalValue()).isEqualByComparingTo(new java.math.BigDecimal(100000000L * 12 * days).divide(new java.math.BigDecimal(36000), 2, java.math.RoundingMode.HALF_UP));
        var bad = Map.of("name", "X", "type", "LOAN", "openingAmount", 1, "openingDate", "2020-01-01", "isPrivate", false, "gmfApplies", false, "loan", loan("PERSONAL", Map.of("startDate", "2020-02-01")).get("loan"));
        assertThat(u.post("/accounts", bad).status()).isEqualTo(422);
    }

    /** Crédito básico: deuda, cuota, día y tasa. */
    static Map<String, Object> basic(String installment, Object more) {
        var l = new HashMap<String, Object>(Map.of("loanType", "MORTGAGE", "rate", 1, "rateType", "MV", "installment", installment, "paymentDay", 5, "schedulePayment", true));
        if (more instanceof Map<?, ?> x) x.forEach((k, v) -> l.put(k.toString(), v));
        return Map.of("loan", l);
    }

    @Test void unCreditoBasicoLlegaAlPresupuestoYAlFlujo() {
        User u = new User("ana");
        int next = TODAY.getYear() + 1;
        UUID bank = u.account("Banco", "BANK", "90000000");
        UUID loan = u.account("Casa", "LOAN", "50000000", basic("900000", Map.of("insurance", 100000, "payFromAccountId", bank)));
        JsonNode r = ok(u.get("/recurring")).body();
        assertThat(r).hasSize(1);
        assertThat(r.get(0).get("name").asString()).isEqualTo("Cuota Casa");
        assertThat(r.get(0).get("amount").decimalValue()).isEqualByComparingTo("1000000");
        assertThat(r.get(0).get("startDate").asString()).isEqualTo(u.get("/accounts/" + loan).body().at("/loan/nextDue").asString());
        assertThat(u.get("/accounts/" + loan).body().at("/loan/installmentsLeft").asInt()).isEqualTo(82); // −ln(1 − 0,5/0,9)/ln(1,01) = 81,5
        JsonNode y = ok(u.get("/budgets/years/" + next)).body();
        assertThat(y.at("/commitments/0/budgeted").decimalValue()).isEqualByComparingTo("12000000");
        assertThat(y.get("missing").asInt()).isZero();
        assertThat(y.get("staleLoans").asInt()).isZero();
        assertThat(y.get("loanDebt").decimalValue()).isLessThanOrEqualTo(new java.math.BigDecimal("50000000"));
        var events = ok(u.get("/cashflow?days=60")).body().toString();
        assertThat(events).contains("Cuota Casa");
        assertThat(events.split("\"Cuota Casa\"", -1).length - 1).as("no se duplica").isBetween(1, 3);

        // Cambia la cuota: el presupuesto queda como estaba hasta que la persona lo actualiza.
        var body = new HashMap<String, Object>(Map.of("name", "Casa", "type", "LOAN", "openingAmount", 50000000, "openingDate", TODAY.minusDays(100).toString(), "isPrivate", false, "gmfApplies", false));
        body.putAll(basic("950000", Map.of("insurance", 100000)));
        ok(u.put("/accounts/" + loan, body));
        assertThat(u.get("/recurring").body()).hasSize(1);
        assertThat(u.get("/recurring").body().at("/0/amount").decimalValue()).isEqualByComparingTo("1050000");
        y = u.get("/budgets/years/" + next).body();
        assertThat(y.at("/commitments/0/budgeted").decimalValue()).isEqualByComparingTo("12000000");
        assertThat(y.get("staleLoans").asInt()).isEqualTo(1);
        assertThat(ok(u.post("/budgets/years/" + next + "/refresh-loans", null)).body().asInt()).isEqualTo(1);
        y = u.get("/budgets/years/" + next).body();
        assertThat(y.at("/commitments/0/budgeted").decimalValue()).isEqualByComparingTo("12600000");
        assertThat(y.get("staleLoans").asInt()).isZero();
        assertThat(u.post("/budgets/years/" + TODAY.getYear() + "/refresh-loans", null).status()).as("un año empezado no se recalcula").isEqualTo(422);
    }

    @Test void elAbonoExtraBajaLaDeudaYElPresupuestoDelAnioSiguiente() {
        User u = new User("ana");
        int next = TODAY.getYear() + 1;
        UUID bank = u.account("Banco", "BANK", "90000000"), loan = u.account("Casa", "LOAN", "50000000", basic("2000000", Map.of()));
        int before = u.get("/accounts/" + loan).body().at("/loan/projectedInstallments").asInt();
        String due = u.get("/accounts/" + loan).body().at("/loan/nextDue").asString();
        ok(u.txn("DEBT_PAYMENT", bank, loan, null, "49000000", Map.of("extraPayment", true)));
        assertThat(u.balance(loan)).isEqualByComparingTo("-1000000");
        JsonNode l = u.get("/accounts/" + loan).body().get("loan");
        assertThat(l.get("nextDue").asString()).as("no cuenta como cuota").isEqualTo(due);
        assertThat(l.get("projectedInstallments").asInt()).isEqualTo(1).isLessThan(before);
        assertThat(u.get("/transactions").body().at("/items/0/extraPayment").asBoolean()).isTrue();
        assertThat(u.month().at("/current/expense").decimalValue()).isEqualByComparingTo("0");
        assertThat(u.get("/budgets/years/" + next).body().get("staleLoans").asInt()).isEqualTo(1);
        ok(u.post("/budgets/years/" + next + "/refresh-loans", null));
        // Un solo pago de 1.010.000, este año o el siguiente según la fecha: nunca doce cuotas.
        soloQuedaUnPago(u, next);
        assertThat(u.txn("DEBT_PAYMENT", bank, loan, null, "1000", Map.of("extraPayment", true, "interest", 10)).status()).isEqualTo(422);
        assertThat(u.txn("TRANSFER", bank, u.account("Otra", "BANK", "0"), null, "1000", Map.of("extraPayment", true)).status()).isEqualTo(422);
    }
    static void soloQuedaUnPago(User u, int next) {
        var c = u.get("/budgets/years/" + next).body().get("commitments");
        if (!c.isEmpty()) assertThat(c.get(0).get("budgeted").decimalValue()).isLessThanOrEqualTo(new java.math.BigDecimal("1010000"));
    }

    @Test void unCreditoPideCuotaOPlazoYNoSeCreaAMedias() {
        User u = new User("ana");
        var body = new HashMap<String, Object>(Map.of("name", "X", "type", "LOAN", "openingAmount", 1000, "openingDate", TODAY.toString(), "isPrivate", false, "gmfApplies", false));
        body.put("loan", Map.of("loanType", "PERSONAL", "rate", 1, "rateType", "MV", "paymentDay", 5));
        assertThat(u.post("/accounts", body).status()).isEqualTo(422);
        body.put("loan", Map.of("loanType", "PERSONAL", "rate", 1, "rateType", "MV", "paymentDay", 5, "installment", 100, "schedulePayment", true, "payFromAccountId", UUID.randomUUID()));
        assertThat(u.post("/accounts", body).status()).isEqualTo(404);
        assertThat(u.get("/accounts").body()).isEmpty();
    }

    @Test void elExtractoDiceComoCobraElBanco() {
        User u = new User("ana");
        var r = ok(u.post("/accounts/loan-check", Map.of("balance", 99500000, "principal", 500000, "interest", "1033333.33", "rate", 12, "rateType", "NMV", "paidOn", "2027-01-05", "paymentDay", 5)));
        assertThat(r.num("/installment")).isEqualByComparingTo("1533333.33");
        assertThat(r.body().get("matches")).hasSize(1);
        assertThat(r.body().at("/matches/0").asString()).isEqualTo("DAYS_360");
    }

    @Test void elInteresDeMoraHaceParteDelInteres() {
        User u = new User("ana");
        UUID bank = u.account("Banco", "BANK", "1000000"), loan = u.account("Crédito", "LOAN", "1000000", loan("PERSONAL", Map.of()));
        ok(u.txn("DEBT_PAYMENT", bank, loan, null, "100000", Map.of("interest", 12000, "lateInterest", 2000, "insurance", 1000, "fees", 3000)));
        assertThat(u.balance(loan)).isEqualByComparingTo("-916000");
        assertThat(u.month().at("/current/expense").decimalValue()).isEqualByComparingTo("16000");
        assertThat(u.get("/transactions").body().at("/items/0/lateInterest").decimalValue()).isEqualByComparingTo("2000");
        assertThat(u.txn("DEBT_PAYMENT", bank, loan, null, "100", Map.of("interest", 1, "lateInterest", 2)).status()).isEqualTo(422);
    }

    @Test void cadaHogarDefineSusTipos() {
        User ana = new User("ana"), luis = new User("luis");
        assertThat(ok(ana.get("/loan-types")).body()).hasSize(12);
        UUID own = id(ok(ana.post("/loan-types", type("Fondo de empleados"))));
        assertThat(ana.post("/loan-types", type("HIPOTECARIO")).status()).isEqualTo(409);
        UUID loan = ana.account("Fondo", "LOAN", "1000", loan(own.toString(), Map.of()));
        assertThat(ana.get("/accounts/" + loan).body().at("/loan/loanType").asString()).isEqualTo(own.toString());
        assertThat(ana.get("/accounts/" + loan).body().at("/loan/loanTypeName").asString()).isEqualTo("Fondo de empleados");
        assertThat(ana.delete("/loan-types/" + own).status()).as("en uso").isEqualTo(409);
        assertThat(ana.delete("/loan-types/MORTGAGE").status()).isEqualTo(422);
        // Un tipo propio no existe para otro hogar.
        assertThat(ok(luis.get("/loan-types")).body()).hasSize(12);
        assertThat(luis.put("/loan-types/" + own, type("Robo")).status()).isEqualTo(404);
        var other = new HashMap<String, Object>(Map.of("name", "X", "type", "LOAN", "openingAmount", 1, "openingDate", "2020-01-01", "isPrivate", false, "gmfApplies", false));
        other.putAll(loan(own.toString(), Map.of()));
        assertThat(luis.post("/accounts", other).status()).isEqualTo(422);
        // Cambiar el nombre de uno inicial se ve en los créditos y se puede deshacer.
        UUID house = ana.account("Casa", "LOAN", "1000", loan("MORTGAGE", Map.of()));
        ok(ana.put("/loan-types/MORTGAGE", type("Mi vivienda")));
        assertThat(ana.get("/accounts/" + house).body().at("/loan/loanTypeName").asString()).isEqualTo("Mi vivienda");
        ok(ana.post("/loan-types/MORTGAGE/reset", null));
        assertThat(ana.get("/accounts/" + house).body().at("/loan/loanTypeName").asString()).isEqualTo("Hipotecario");
        UUID free = id(ok(ana.post("/loan-types", type("Temporal"))));
        ok(ana.delete("/loan-types/" + free));
        assertThat(ok(ana.get("/loan-types")).body()).hasSize(13);
    }
}
