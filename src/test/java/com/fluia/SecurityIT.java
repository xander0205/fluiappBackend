package com.fluia;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.verify;

import jakarta.servlet.http.Cookie;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.mail.SimpleMailMessage;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;

class SecurityIT extends ApiTest {
    Response login(String email, String password) { return call(null, HttpMethod.POST, "/api/auth/login", Map.of("email", email, "password", password)); }

    @Test void exigeSesionYCsrf() {
        assertThat(call(null, HttpMethod.GET, "/api/households", null).status()).isEqualTo(401);
        assertThat(call("inventada", HttpMethod.GET, "/api/households", null).status()).isEqualTo(401);
        User u = new User("ana");
        var noCsrf = MockMvcRequestBuilders.post("/api/households").cookie(new Cookie("FLUIA_SESSION", u.cookie)).contentType(MediaType.APPLICATION_JSON).content("{\"name\":\"x\"}");
        assertThat(run(noCsrf).status()).isEqualTo(403);
    }

    @Test void registroValidaYNoGuardaClaves() {
        User u = new User("ana");
        assertThat(db.sql("SELECT password_hash FROM app_user WHERE id=?").param(u.id).query(String.class).single()).startsWith("{bcrypt}").doesNotContain("clave-de-prueba");
        assertThat(db.sql("SELECT count(*) FROM user_session WHERE token_hash=?").param(u.cookie).query(Integer.class).single()).isZero();
        assertThat(call(null, HttpMethod.POST, "/api/auth/register", Map.of("email", u.email.toUpperCase(), "password", "clave-de-prueba", "fullName", "x", "acceptPrivacy", true)).status()).isEqualTo(409);
        assertThat(call(null, HttpMethod.POST, "/api/auth/register", Map.of("email", "z@z.test", "password", "corta", "fullName", "x", "acceptPrivacy", true)).status()).isEqualTo(422);
        var r = call(null, HttpMethod.POST, "/api/auth/register", Map.of("email", "malo", "password", "clave-de-prueba", "fullName", "x", "acceptPrivacy", false));
        assertThat(r.status()).isEqualTo(400);
        assertThat(r.body().get("fields").has("email")).isTrue();
        assertThat(r.body().get("fields").has("acceptPrivacy")).isTrue();
    }

    @Test void bloqueaTrasCincoIntentosYCierraSesion() {
        User u = new User("ana");
        assertThat(ok(login(u.email, "clave-de-prueba")).cookie()).isNotBlank();
        for (int i = 0; i < 5; i++) assertThat(login(u.email, "equivocada-1").status()).isEqualTo(401);
        assertThat(login(u.email, "clave-de-prueba").status()).isEqualTo(429);
        ok(call(u.cookie, HttpMethod.POST, "/api/auth/logout", null));
        assertThat(u.get("/api/auth/me").status()).isEqualTo(401);
    }

    @Test void recuperaContrasenaUnaSolaVez() {
        User u = new User("ana");
        ok(call(null, HttpMethod.POST, "/api/auth/forgot", Map.of("email", u.email)));
        assertThat(call(null, HttpMethod.POST, "/api/auth/forgot", Map.of("email", "nadie@prueba.test")).status()).isEqualTo(202);
        var message = ArgumentCaptor.forClass(SimpleMailMessage.class);
        verify(mail).send(message.capture());
        String token = message.getValue().getText().split("#token=")[1].split("\\s")[0];
        ok(call(null, HttpMethod.POST, "/api/auth/reset", Map.of("token", token, "password", "clave-nueva-123")));
        assertThat(call(null, HttpMethod.POST, "/api/auth/reset", Map.of("token", token, "password", "clave-nueva-456")).status()).isEqualTo(422);
        assertThat(u.get("/api/auth/me").status()).isEqualTo(401);
        ok(login(u.email, "clave-nueva-123"));
    }

    @Test void unHogarNoVeNiTocaDatosDeOtro() {
        User ana = new User("ana"), luis = new User("luis");
        UUID bank = ana.account("Banco", "BANK", "1000"), own = luis.account("Banco", "BANK", "1000");
        UUID txn = ok(ana.txn("EXPENSE", bank, null, "FOOD", "10")).id();
        for (String p : new String[] {"/accounts", "/transactions", "/members", "/dashboard?from=2026-01-01&to=2026-01-31", "/export/movimientos?from=2026-01-01&to=2026-12-31", "/audit"})
            assertThat(luis.get("/api/households/" + ana.home + p).status()).as(p).isEqualTo(404);
        // con su propio hogar, pero con identificadores ajenos
        assertThat(luis.get("/accounts/" + bank).status()).isEqualTo(404);
        assertThat(luis.delete("/transactions/" + txn).status()).isEqualTo(404);
        assertThat(luis.txn("TRANSFER", own, bank, null, "5").status()).isEqualTo(404);
        assertThat(luis.txn("EXPENSE", own, null, null, "5", Map.of("categoryId", ana.category("FOOD"))).status()).isEqualTo(404);
        assertThat(luis.put("/budgets", Map.of("month", "2027-01", "categoryId", ana.category("FOOD"), "amount", 5)).status()).isEqualTo(404);
        assertThat(ana.balance(bank)).isEqualByComparingTo("990");
    }

    @Test void rolesYPrivacidadDentroDelHogar() {
        User ana = new User("ana"), luis = new User("luis"), eva = new User("eva");
        luis.joins(ana, "MEMBER");
        eva.joins(ana, "VIEWER");
        UUID secret = ana.account("Secreta", "BANK", "5000", Map.of("isPrivate", true)), shared = ana.account("Común", "BANK", "1000");
        ok(ana.txn("EXPENSE", secret, null, "LEISURE", "700"));
        ok(ana.txn("TRANSFER", secret, shared, null, "100"));
        assertThat(luis.get("/accounts").text()).contains("Común").doesNotContain("Secreta");
        assertThat(luis.get("/transactions").body().get("items")).as("solo ve el traslado a la cuenta común").hasSize(1);
        assertThat(luis.get("/transactions").text()).contains("Cuenta privada").doesNotContain("Secreta").doesNotContain("\"amount\":700");
        assertThat(luis.month().at("/current/expense").decimalValue()).isEqualByComparingTo("0");
        assertThat(ana.month().at("/current/expense").decimalValue()).isEqualByComparingTo("700");
        assertThat(luis.txn("EXPENSE", secret, null, "FOOD", "1").status()).isEqualTo(404);
        assertThat(eva.txn("EXPENSE", shared, null, "FOOD", "1").status()).isEqualTo(403);
        assertThat(luis.post("/invites", Map.of("email", "x@x.test", "role", "ADMIN")).status()).isEqualTo(403);
        assertThat(luis.delete("/members/" + ana.id).status()).isEqualTo(422);
        ok(ana.delete("/members/" + luis.id));
        assertThat(luis.get("/accounts").status()).isEqualTo(404);
    }

    @Test void unaInvitacionSoloSirveParaSuCorreo() {
        User ana = new User("ana"), luis = new User("luis"), eva = new User("eva");
        UUID invite = ok(ana.post("/invites", Map.of("email", luis.email, "role", "MEMBER"))).id();
        assertThat(eva.post("/api/invites/" + invite + "/accept", null).status()).isEqualTo(404);
        assertThat(luis.get("/api/invites").body()).hasSize(1);
        ok(luis.post("/api/invites/" + invite + "/accept", null));
        assertThat(luis.post("/api/invites/" + invite + "/accept", null).status()).isEqualTo(404);
    }

    @Test void elPlanLimitaIntegrantes() {
        User ana = new User("ana");
        db.sql("UPDATE subscription SET plan_code='FREE' WHERE household_id=?").param(ana.home).update();
        assertThat(ana.post("/invites", Map.of("email", "x@x.test", "role", "MEMBER")).status()).isEqualTo(409);
        for (int i = 0; i < 5; i++) ana.account("C" + i, "BANK", "0");
        assertThat(ana.post("/accounts", Map.of("name", "C6", "type", "BANK", "openingAmount", 0, "openingDate", TODAY.toString())).status()).isEqualTo(409);
    }
}
