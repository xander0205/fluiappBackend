package com.fluia;

import static org.assertj.core.api.Assertions.assertThat;

import com.fluia.planning.RecurringService;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import tools.jackson.databind.JsonNode;

class CardIT extends ApiTest {
    static final LocalDate CUT = TODAY.minusDays(10), DUE = TODAY.plusDays(10);
    @Autowired RecurringService recurring;

    static Map<String, Object> statement(LocalDate cut, LocalDate due, int total) { return Map.of("cutDate", cut.toString(), "dueDate", due.toString(), "total", total, "minimum", 50); }

    @Test void elExtractoDiceCuantoYCuandoPagarSinDuplicarLaDeuda() {
        User u = new User("ana");
        UUID bank = u.account("Banco", "BANK", "1000");
        UUID card = u.account("Visa", "CREDIT_CARD", "500", Map.of("card", Map.of("creditLimit", 2000, "statement", statement(CUT, DUE, 300))));
        ok(u.post("/recurring", Map.of("kind", "OBLIGATION", "name", "Pago Visa", "amount", 450, "debtAccountId", card, "accountId", bank, "frequency", "MONTHLY", "startDate", TODAY.plusDays(5).toString())));
        var view = u.get("/accounts/" + card);
        assertThat(view.body().at("/card/cutDay").asInt()).isEqualTo(CUT.getDayOfMonth());
        assertThat(view.body().at("/card/nextDue").asString()).isEqualTo(DUE.toString());
        assertThat(u.balance(card)).isEqualByComparingTo("-500");
        assertThat(u.get("/cashflow?days=12").num("/projection/closing")).isEqualByComparingTo("700");

        ok(u.txn("DEBT_PAYMENT", bank, card, null, "100"));
        JsonNode s = u.get("/accounts/" + card + "/statements").body().at("/statements/0");
        assertThat(s.get("pending").decimalValue()).isEqualByComparingTo("200");
        assertThat(s.get("status").asString()).isEqualTo("MINIMUM");
        assertThat(u.get("/cashflow?days=12").num("/projection/closing")).isEqualByComparingTo("700");
        ok(u.txn("DEBT_PAYMENT", bank, card, null, "200"));
        assertThat(u.get("/accounts/" + card + "/statements").body().at("/statements/0/status").asString()).isEqualTo("PAID");
        assertThat(u.get("/accounts/" + card).body().at("/card/statementOpen").asBoolean()).isFalse();
        assertThat(u.get("/cashflow?days=12").num("/projection/closing")).isEqualByComparingTo("700");
        assertThat(u.month().at("/current/expense").decimalValue()).isEqualByComparingTo("0");
    }

    @Test void unExtractoVencidoAvisaYSeValida() {
        User u = new User("ana"), other = new User("luis"), viewer = new User("eva");
        UUID bank = u.account("Banco", "BANK", "1000"), card = u.account("Visa", "CREDIT_CARD", "500", Map.of("card", Map.of("creditLimit", 2000)));
        String path = "/accounts/" + card + "/statements";
        assertThat(u.get(path).body().get("current").isNull()).isTrue();
        ok(u.post(path, statement(TODAY.minusDays(20), TODAY.minusDays(2), 300)));
        assertThat(u.get(path).body().at("/statements/0/status").asString()).isEqualTo("OVERDUE");
        assertThat(u.post("/notifications/refresh", null).text()).contains("Pago de Visa").contains("Venció el");
        assertThat(u.get("/cashflow?days=1").num("/projection/closing")).isEqualByComparingTo("700");
        assertThat(u.post(path, statement(TODAY.plusDays(1), TODAY.plusDays(20), 300)).status()).isEqualTo(422);
        assertThat(u.post(path, statement(CUT, CUT, 300)).status()).isEqualTo(422);
        assertThat(u.post(path, statement(CUT, DUE, 10)).detail()).contains("mínimo");
        assertThat(u.post(path, statement(TODAY.minusDays(25), TODAY.minusDays(5), 300)).status()).isEqualTo(409);
        assertThat(u.post("/accounts/" + bank + "/statements", statement(CUT, DUE, 300)).status()).isEqualTo(422);
        assertThat(other.get("/api/households/" + u.home + path).status()).isEqualTo(404);
        viewer.joins(u, "VIEWER");
        assertThat(viewer.post(path, statement(CUT, DUE, 300)).status()).isEqualTo(403);
        ok(u.delete(path + "/" + TODAY.minusDays(20)));
        assertThat(u.get(path).body().get("statements")).isEmpty();
    }

    @Test void laSuscripcionSeRegistraSolaUnaVezEnSuTarjeta() {
        User u = new User("ana");
        UUID bank = u.account("Banco", "BANK", "1000");
        UUID card = u.account("Visa", "CREDIT_CARD", "0", Map.of("card", Map.of("creditLimit", 2000, "cutDay", TODAY.getDayOfMonth(), "dueDay", 5)));
        Map<String, Object> gym = new HashMap<>(Map.of("kind", "EXPENSE", "name", "Gimnasio", "amount", 80, "accountId", card, "categoryId", u.category("LEISURE"), "frequency", "WEEKLY", "startDate", TODAY.minusDays(7).toString(), "autoPost", true));
        UUID id = ok(u.post("/recurring", gym)).id();
        // Solo el cobro de hoy; el de antes de activarlo espera confirmación.
        assertThat(u.balance(card)).isEqualByComparingTo("-80");
        JsonNode due = u.get("/recurring/due?days=0").body();
        assertThat(due).hasSize(1);
        assertThat(due.get(0).get("dueDate").asString()).isEqualTo(TODAY.minusDays(7).toString());
        recurring.postAllDue();
        assertThat(u.balance(card)).isEqualByComparingTo("-80");
        assertThat(u.balance(bank)).isEqualByComparingTo("1000");
        assertThat(u.month().at("/current/expense").decimalValue()).isEqualByComparingTo("80");
        JsonNode period = u.get("/accounts/" + card + "/statements").body();
        assertThat(period.get("charged").decimalValue()).isEqualByComparingTo("80");
        assertThat(period.at("/charges/0/description").asString()).isEqualTo("Gimnasio");
        assertThat(u.post("/notifications/refresh", null).text()).contains("Se registró Gimnasio");

        ok(u.delete("/transactions/" + period.at("/charges/0/id").asString()));
        recurring.postAllDue();
        assertThat(u.balance(card)).as("un cobro anulado no vuelve a registrarse").isEqualByComparingTo("0");
        // El equipo estuvo apagado el día del cobro: se registra después, con su fecha.
        db.sql("UPDATE recurring SET auto_since=? WHERE id=?").params(TODAY.minusDays(7), id).update();
        recurring.postAllDue();
        assertThat(u.balance(card)).isEqualByComparingTo("-80");
        assertThat(u.get("/transactions?from=" + TODAY.minusDays(7) + "&to=" + TODAY.minusDays(7)).body().get("items")).hasSize(1);

        gym.put("accountId", bank);
        assertThat(u.post("/recurring", gym).detail()).contains("tarjeta de crédito");
        gym.put("accountId", card);
        gym.remove("categoryId");
        assertThat(u.post("/recurring", gym).detail()).contains("categoría");
    }
}
