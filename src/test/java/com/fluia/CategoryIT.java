package com.fluia;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

class CategoryIT extends ApiTest {
    static Map<String, Object> change(String name, UUID parent, boolean archived) {
        Map<String, Object> r = new HashMap<>(Map.of("name", name, "archived", archived));
        r.put("parentId", parent);
        return r;
    }
    static JsonNode find(User u, UUID id) throws Exception { for (JsonNode c : u.get("/categories").body()) if (c.get("id").asString().equals(id.toString())) return c; return null; }
    static UUID add(User u, String name, UUID parent) throws Exception {
        Map<String, Object> r = new HashMap<>(Map.of("name", name, "kind", "EXPENSE"));
        r.put("parentId", parent);
        return ok(u.post("/categories", r)).id();
    }

    @Test void renombraMueveYConservaElCodigo() throws Exception {
        User u = new User("ana");
        UUID food = u.category("FOOD"), pets = add(u, "Mascotas nuevas", null), vet = add(u, "Veterinario", null);
        ok(u.put("/categories/" + food, change("Comida", null, false)));
        assertThat(find(u, food).get("systemCode").asString()).isEqualTo("FOOD");
        assertThat(find(u, food).get("name").asString()).isEqualTo("Comida");
        ok(u.put("/categories/" + vet, change("Veterinario", pets, false)));
        assertThat(find(u, vet).get("parentId").asString()).isEqualTo(pets.toString());
        assertThat(u.put("/categories/" + pets, change("Mascotas nuevas", food, false)).detail()).contains("tiene subcategorías");
        assertThat(u.put("/categories/" + food, change("Comida", vet, false)).status()).as("solo dos niveles").isEqualTo(422);
        assertThat(u.put("/categories/" + food, change("Comida", food, false)).status()).isEqualTo(422);
        assertThat(u.put("/categories/" + food, change("mascotas NUEVAS", null, false)).detail()).contains("Ya tienes una categoría");
    }

    @Test void ocultaConSusSubcategoriasYProtegeLasAutomaticas() throws Exception {
        User u = new User("ana");
        UUID food = u.category("FOOD"), sub = add(u, "Restaurantes", food);
        ok(u.put("/categories/" + food, change("Alimentación", null, true)));
        assertThat(find(u, sub).get("archived").asBoolean()).isTrue();
        ok(u.put("/categories/" + sub, change("Restaurantes", food, false)));
        assertThat(find(u, food).get("archived").asBoolean()).as("al mostrarla vuelve su principal").isFalse();
        assertThat(u.post("/categories/" + u.category("GMF") + "/archive", Map.of("archived", true)).detail()).contains("registros automáticos");
    }

    @Test void eliminaSoloLasPropiasSinUsoYRespetaLosPermisos() throws Exception {
        User u = new User("ana");
        UUID food = u.category("FOOD"), sub = add(u, "Restaurantes", food), free = add(u, "Libre", null);
        ok(u.put("/budgets", Map.of("month", TODAY.toString().substring(0, 7), "categoryId", sub, "amount", 7)));
        assertThat(u.delete("/categories/" + sub).status()).isEqualTo(409);
        assertThat(u.delete("/categories/" + food).detail()).contains("no se eliminan");
        User viewer = new User("eva"), outsider = new User("luis");
        String path = "/api/households/" + u.home + "/categories/" + free;
        assertThat(outsider.put(path, change("X", null, false)).status()).isEqualTo(404);
        assertThat(outsider.put("/categories/" + free, change("X", null, false)).status()).isEqualTo(404);
        viewer.joins(u, "VIEWER");
        assertThat(viewer.put(path, change("X", null, false)).status()).isEqualTo(403);
        assertThat(viewer.delete(path).status()).isEqualTo(403);
        ok(u.delete("/categories/" + free));
        assertThat(find(u, free)).isNull();
        assertThat(u.get("/api/plans").body()).hasSize(3);
    }
}
