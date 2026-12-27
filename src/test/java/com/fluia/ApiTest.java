package com.fluia;

import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;

import jakarta.servlet.http.Cookie;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/** Base de las pruebas de integración: aplicación completa sobre PostgreSQL. Todos los datos son sintéticos. */
@SpringBootTest(properties = "fluia.default-plan=FAMILY")
@AutoConfigureMockMvc
abstract class ApiTest {
    static final LocalDate TODAY = LocalDate.now(ZoneId.of("America/Bogota"));
    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired JdbcClient db;
    @MockitoBean JavaMailSender mail;

    record Response(int status, String text, JsonNode body, String cookie) {
        UUID id() { return UUID.fromString(body.isObject() ? body.get("id").asString() : body.asString()); }
        BigDecimal num(String path) { return body.at(path).decimalValue(); }
        String detail() { return body.path("detail").asString(); }
    }

    /** Persona de prueba con su sesión y su hogar. */
    class User {
        final String email; final UUID id; String cookie; UUID home;

        User(String name) {
            email = name + "-" + UUID.randomUUID() + "@prueba.test";
            Response r = call(null, HttpMethod.POST, "/api/auth/register", Map.of("email", email, "password", "clave-de-prueba", "fullName", name, "acceptPrivacy", true));
            cookie = r.cookie(); id = r.id();
            home = UUID.fromString(get("/api/households").body().get(0).get("id").asString());
        }

        Response get(String path) { return call(cookie, HttpMethod.GET, path(path), null); }
        Response post(String path, Object body) { return call(cookie, HttpMethod.POST, path(path), body); }
        Response put(String path, Object body) { return call(cookie, HttpMethod.PUT, path(path), body); }
        Response delete(String path) { return call(cookie, HttpMethod.DELETE, path(path), null); }
        private String path(String p) { return p.startsWith("/api") ? p : "/api/households/" + home + p; }

        Response upload(String name, byte[] bytes) {
            return run(MockMvcRequestBuilders.multipart(path("/imports")).file(new MockMultipartFile("file", name, null, bytes)).with(csrf()).cookie(new Cookie("FLUIA_SESSION", cookie)));
        }

        UUID account(String name, String type, String amount) { return account(name, type, amount, Map.of()); }
        UUID account(String name, String type, String amount, Map<String, Object> extra) {
            Map<String, Object> body = new LinkedHashMap<>(Map.of("name", name, "type", type, "openingAmount", amount, "openingDate", TODAY.minusDays(100).toString()));
            body.putAll(extra);
            return ok(post("/accounts", body)).id();
        }
        UUID category(String code) {
            for (JsonNode c : get("/categories").body()) if (code.equals(c.path("systemCode").asString())) return UUID.fromString(c.get("id").asString());
            throw new AssertionError(code);
        }
        Response txn(String type, UUID from, UUID to, String category, String amount, Map<String, Object> extra) {
            Map<String, Object> body = new LinkedHashMap<>(Map.of("type", type, "amount", amount, "date", TODAY.toString(), "description", "Prueba " + type));
            if (from != null) body.put("fromAccountId", from);
            if (to != null) body.put("toAccountId", to);
            if (category != null) body.put("categoryId", category(category));
            body.putAll(extra);
            return post("/transactions", body);
        }
        Response txn(String type, UUID from, UUID to, String category, String amount) { return txn(type, from, to, category, amount, Map.of()); }
        BigDecimal balance(UUID account) { return get("/accounts/" + account).num("/balance"); }
        JsonNode month() { return ok(get("/dashboard?from=" + TODAY.withDayOfMonth(1) + "&to=" + TODAY.withDayOfMonth(TODAY.lengthOfMonth()))).body(); }
        void joins(User owner, String role) {
            UUID invite = ok(owner.post("/invites", Map.of("email", email, "role", role))).id();
            ok(post("/api/invites/" + invite + "/accept", null));
            home = owner.home;
        }
    }

    static Response ok(Response r) {
        if (r.status() >= 300) throw new AssertionError(r.status() + " " + r.text());
        return r;
    }

    Response call(String cookie, HttpMethod method, String path, Object body) {
        var request = MockMvcRequestBuilders.request(method, java.net.URI.create(path)).with(csrf());
        if (cookie != null) request.cookie(new Cookie("FLUIA_SESSION", cookie));
        if (body != null) request.contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(body));
        return run(request);
    }

    Response run(org.springframework.test.web.servlet.RequestBuilder request) {
        try {
            var r = mvc.perform(request).andReturn().getResponse();
            String text = r.getContentAsString(java.nio.charset.StandardCharsets.UTF_8);
            Cookie c = r.getCookie("FLUIA_SESSION");
            boolean isJson = r.getContentType() != null && r.getContentType().contains("json");
            return new Response(r.getStatus(), text, isJson && !text.isEmpty() ? json.readTree(text) : json.nullNode(), c == null ? null : c.getValue());
        } catch (Exception e) { throw new AssertionError(e); }
    }
}
