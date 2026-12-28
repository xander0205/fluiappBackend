package com.fluia;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

class InstitutionIT extends ApiTest {
    static final String BOGOTA = "1-1";

    JsonNode find(User u, String key) {
        for (JsonNode i : ok(u.get("/institutions")).body()) if (i.get("key").asString().equals(key)) return i;
        return null;
    }
    static Map<String, Object> body(String name) { return Map.of("name", name, "kind", "BANK"); }

    @Test void catalogoCompletoYNitValidos() {
        assertThat(ok(new User("ana").get("/institutions")).body().size()).isEqualTo(68);
        int[] weights = {41, 37, 29, 23, 19, 17, 13, 7, 3};
        for (String nit : db.sql("SELECT tax_id FROM institution_catalog").query(String.class).list()) {
            String n = nit.replaceAll("\\D", "");
            assertThat(n).as(nit).hasSize(10);
            int sum = 0;
            for (int i = 0; i < 9; i++) sum += (n.charAt(i) - '0') * weights[i];
            int rest = sum % 11;
            assertThat(n.charAt(9) - '0').as(nit).isEqualTo(rest > 1 ? 11 - rest : rest);
        }
    }

    @Test void editarSoloCambiaElHogarPropioYSePuedeRestablecer() {
        User ana = new User("ana"), luis = new User("luis");
        var account = ana.account("Nómina", "BANK", "100", Map.of("institution", "Banco de Bogotá"));
        var other = luis.account("Nómina", "BANK", "100", Map.of("institution", "Banco de Bogotá"));
        ok(ana.put("/institutions/" + BOGOTA, Map.of("name", "Mi banco", "kind", "BANK", "website", "ejemplo.test/ayuda", "phone", "+57 601 000", "notes", "Oficina centro")));
        assertThat(find(ana, BOGOTA).get("name").asString()).isEqualTo("Mi banco");
        assertThat(find(ana, BOGOTA).get("website").asString()).isEqualTo("https://ejemplo.test/ayuda");
        assertThat(find(ana, BOGOTA).get("taxId").isNull()).isTrue();
        assertThat(find(ana, BOGOTA).get("edited").asBoolean()).isTrue();
        assertThat(find(luis, BOGOTA).get("name").asString()).isEqualTo("Banco de Bogotá");
        assertThat(ana.get("/accounts/" + account).body().get("institution").asString()).isEqualTo("Mi banco");
        assertThat(luis.get("/accounts/" + other).body().get("institution").asString()).isEqualTo("Banco de Bogotá");
        ok(ana.post("/institutions/" + BOGOTA + "/reset", null));
        assertThat(find(ana, BOGOTA).get("edited").asBoolean()).isFalse();
        assertThat(find(ana, BOGOTA).get("taxId").asString()).isEqualTo("860.002.964-4");
        assertThat(ana.get("/accounts/" + account).body().get("institution").asString()).isEqualTo("Banco de Bogotá");
    }

    @Test void agregarEditarYEliminarPropias() {
        User ana = new User("ana"), luis = new User("luis");
        String key = ok(ana.post("/institutions", Map.of("name", "Cooperativa Demo", "kind", "COOPERATIVE"))).id().toString();
        assertThat(find(luis, key)).isNull();
        assertThat(ana.post("/institutions", body("cooperativa demo ")).status()).isEqualTo(409);
        assertThat(ana.post("/institutions", body("BANCOLOMBIA")).status()).isEqualTo(409);
        ok(ana.put("/institutions/" + key, Map.of("name", "Cooperativa Demo", "kind", "COOPERATIVE", "hidden", true)));
        assertThat(find(ana, key).get("hidden").asBoolean()).isTrue();
        assertThat(luis.put("/institutions/" + key, body("Ajena")).status()).isEqualTo(404);
        assertThat(luis.delete("/institutions/" + key).status()).isEqualTo(404);
        assertThat(ana.post("/institutions/" + key + "/reset", null).status()).isEqualTo(422);
        assertThat(ana.delete("/institutions/" + BOGOTA).status()).isEqualTo(422);
        ok(ana.delete("/institutions/" + key));
        assertThat(find(ana, key)).isNull();
    }

    @Test void validaDatosYPermisos() {
        User ana = new User("ana"), luis = new User("luis");
        for (var bad : Set.of(Map.entry("website", "javascript:alert(1)"), Map.entry("website", "sin punto"), Map.entry("taxId", "abc"), Map.entry("phone", "llamar")))
            assertThat(ana.put("/institutions/" + BOGOTA, Map.of("name", "X", "kind", "BANK", bad.getKey(), bad.getValue())).status()).as(bad.toString()).isEqualTo(400);
        assertThat(ana.post("/institutions", body(" ")).status()).isEqualTo(400);
        assertThat(ana.put("/institutions/no-existe", body("X")).status()).isEqualTo(404);
        assertThat(luis.get("/api/households/" + ana.home + "/institutions").status()).isEqualTo(404);
        luis.joins(ana, "VIEWER");
        ok(luis.get("/institutions"));
        assertThat(luis.post("/institutions", body("Otra")).status()).isEqualTo(403);
        assertThat(luis.put("/institutions/" + BOGOTA, body("Otra")).status()).isEqualTo(403);
    }
}
