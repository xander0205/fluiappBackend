package com.fluia;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;
import tools.jackson.databind.JsonNode;

class TemplateIT extends ApiTest {
    static final List<String> SLUGS = List.of("categorias", "cuentas", "tarjetas", "creditos", "patrimonio", "recurrentes", "presupuesto", "movimientos");

    byte[] download(User u, String slug, boolean samples) throws Exception {
        var r = mvc.perform(MockMvcRequestBuilders.get(u.path("/templates/" + slug + "?samples=" + samples)).cookie(new jakarta.servlet.http.Cookie("FLUIA_SESSION", u.cookie))).andReturn().getResponse();
        assertThat(r.getStatus()).as(slug).isEqualTo(200);
        return r.getContentAsByteArray();
    }

    /** Llena la fila siguiente de una hoja: los números y fechas quedan como celdas de Excel. */
    static byte[] fill(byte[] file, String sheet, Object[]... rows) throws Exception {
        try (var book = new XSSFWorkbook(new ByteArrayInputStream(file)); var out = new ByteArrayOutputStream()) {
            var s = book.getSheet(sheet);
            for (Object[] values : rows) {
                var row = s.createRow(s.getLastRowNum() + 1);
                for (int c = 0; c < values.length; c++) switch (values[c]) {
                    case null -> { }
                    case Number n -> row.createCell(c).setCellValue(n.doubleValue());
                    case Object o -> row.createCell(c).setCellValue(o.toString());
                }
            }
            book.write(out);
            return out.toByteArray();
        }
    }

    static List<String> keys(JsonNode preview) {
        List<String> keys = new ArrayList<>();
        for (JsonNode r : preview.get("items")) if (r.get("include").asBoolean()) keys.add(r.get("key").asString());
        return keys;
    }
    static String confirm(JsonNode p) { return "/imports/" + p.get("id").asString() + "/confirm-template"; }
    static JsonNode row(JsonNode p, String name) { for (JsonNode r : p.get("items")) if (r.get("name").asString().equals(name)) return r; throw new AssertionError(name + " no está en " + p); }

    @Test void elArchivoCompletoDeEjemploSeCargaSinErroresYUnaSolaVez() throws Exception {
        User u = new User("ana");
        byte[] file = download(u, "completa", true);
        JsonNode p = ok(u.upload("todo.xlsx", file)).body();
        assertThat(p.get("layout").asString()).isEqualTo("TEMPLATE");
        assertThat(p.get("notices").toString()).contains("datos de ejemplo");
        assertThat(p.get("items")).hasSize(16).allMatch(r -> r.get("error").isNull());
        assertThat(u.get("/accounts").body()).as("la revisión no guarda nada").isEmpty();
        assertThat(u.get("/recurring").body()).isEmpty();
        assertThat(u.get("/assets").body()).isEmpty();
        JsonNode r = ok(u.post(confirm(p), Map.of("rows", keys(p)))).body();
        assertThat(List.of(r.get("accounts").asInt(), r.get("cards").asInt(), r.get("loans").asInt(), r.get("assets").asInt(), r.get("recurring").asInt(), r.get("budgets").asInt(), r.get("transactions").asInt(), r.get("categories").asInt())).containsExactly(2, 1, 2, 2, 3, 2, 3, 1);
        assertThat(u.get("/accounts").body()).hasSize(5);
        assertThat(u.get("/recurring").body()).as("tres recurrentes y las cuotas de dos créditos").hasSize(5);
        assertThat(u.post(confirm(p), Map.of("rows", keys(p))).status()).isEqualTo(409);
        JsonNode again = ok(u.upload("todo.xlsx", file)).body();
        assertThat(again.get("items")).allMatch(x -> x.get("exists").asBoolean() && !x.get("include").asBoolean());
        assertThat(u.post(confirm(again), Map.of("rows", List.of(again.at("/items/0/key").asString()))).status()).isEqualTo(409);
        assertThat(u.get("/accounts").body()).hasSize(5);
    }

    @Test void cadaPlantillaTieneSuHojaSusListasYLlegaVacia() throws Exception {
        User u = new User("ana");
        u.account("Mi banco", "BANK", "0");
        for (String slug : SLUGS) {
            byte[] file = download(u, slug, false);
            try (var book = new XSSFWorkbook(new ByteArrayInputStream(file))) {
                assertThat(book.getNumberOfSheets()).as(slug).isEqualTo(List.of("recurrentes", "presupuesto", "movimientos").contains(slug) ? 4 : 3);
                if (!slug.equals("categorias") && !slug.equals("presupuesto")) assertThat(book.getSheetAt(0).getLastRowNum()).isZero();
                assertThat(book.getSheetAt(0).getDataValidations()).isNotEmpty();
                assertThat(book.getSheet("Opciones")).isNotNull();
            }
            assertThat(u.upload(slug + ".xlsx", file).detail()).contains("no tiene datos nuevos");
        }
        assertThat(u.get("/templates/otra").status()).isEqualTo(404);
        assertThat(new User("luis").get("/api/households/" + u.home + "/templates/cuentas").status()).isEqualTo(404);
    }

    @Test void explicaCadaErrorYGuardaTodoONada() throws Exception {
        User u = new User("ana");
        byte[] file = fill(download(u, "completa", false), "Cuentas", new Object[] {"Banco Uno", "Cuenta bancaria", null, "1.500.000,50"}, new Object[] {"Banco Dos", "Cofre", null, 10}, new Object[] {"banco uno", "Efectivo", null, 10}, new Object[] {null, "Efectivo", null, 10});
        file = fill(file, "Créditos", new Object[] {"Carro", null, "Hipotecario", 10_000_000, 500_000, 5, 1.0243, "Mensual (MV)", "Banco Uno", null, null, null, null, null, null, 123}, new Object[] {"Lento", null, "Hipotecario", 10_000_000, 1000, 5, 2, "Mensual (MV)"}, new Object[] {"Día", null, "Hipotecario", 1000, 100, 35, 2, "Mensual (MV)"});
        file = fill(file, "Movimientos", new Object[] {TODAY.toString(), "Gasto", "Café", 5000, "Alimentación", "Banco Uno"}, new Object[] {TODAY.toString(), "Gasto", "Café", 5000, "Alimentación", "Banco Uno"}, new Object[] {TODAY.toString(), "Abono extra a crédito", "Abono", 1_000_000, null, "Banco Uno", "Carro"},
                new Object[] {TODAY.plusDays(1).toString(), "Gasto", "Futuro", 5, "Alimentación", "Banco Uno"}, new Object[] {TODAY.toString(), "Gasto", "Sin cuenta", 5, "Alimentación", "Nadie"});
        JsonNode p = ok(u.upload("mio.xlsx", file)).body();
        assertThat(row(p, "Banco Uno").get("error").isNull()).isTrue();
        assertThat(row(p, "Banco Dos").get("error").asString()).contains("«Tipo» debe ser");
        assertThat(row(p, "banco uno").get("exists").asBoolean()).isTrue();
        assertThat(row(p, "Sin nombre").get("error").asString()).contains("Falta «Nombre de la cuenta»");
        assertThat(row(p, "Carro").get("error").isNull()).isTrue();
        assertThat(row(p, "Lento").get("error").isNull()).isFalse();
        assertThat(row(p, "Día").get("error").asString()).contains("entre 1 y 31");
        assertThat(row(p, "Futuro").get("error").asString()).contains("futura");
        assertThat(row(p, "Sin cuenta").get("error").asString()).contains("No existe «Nadie»");
        var good = keys(p);
        assertThat(good).hasSize(5);
        var broken = new ArrayList<>(good);
        broken.add(row(p, "Sin cuenta").get("key").asString());
        assertThat(u.post(confirm(p), Map.of("rows", broken)).detail()).contains("Movimientos, fila 6");
        assertThat(u.get("/accounts").body()).isEmpty();
        ok(u.post(confirm(p), Map.of("rows", good)));
        for (JsonNode a : u.get("/accounts").body()) if (a.get("type").asString().equals("LOAN")) {
            assertThat(a.at("/loan/rate").decimalValue()).isEqualByComparingTo("1.0243");
            assertThat(a.at("/loan/lastDigits").asString()).isEqualTo("0123");
            assertThat(a.get("debt").decimalValue()).isEqualByComparingTo("9000000");
        } else assertThat(a.get("balance").decimalValue()).isEqualByComparingTo("490000.50");
    }

    @Test void lasPlantillasTraenLasCategoriasYSubcategoriasDelHogar() throws Exception {
        User u = new User("ana");
        ok(u.post("/categories", Map.of("name", "Restaurantes", "kind", "EXPENSE", "parentId", u.category("FOOD"))));
        byte[] file = download(u, "completa", false);
        try (var book = new XSSFWorkbook(new ByteArrayInputStream(file))) {
            List<String> budget = new ArrayList<>(), options = new ArrayList<>();
            for (var r : book.getSheet("Presupuesto")) budget.add(r.getCell(0).getStringCellValue());
            for (var r : book.getSheet("Opciones")) for (var c : r) options.add(c.getStringCellValue());
            assertThat(budget).contains("Alimentación", "Alimentación › Restaurantes");
            assertThat(options).contains("Alimentación › Restaurantes", "Hipotecario");
        }
        // Una subcategoría puede ir antes que su principal, y usarse en otra hoja del mismo archivo.
        file = fill(file, "Categorías", new Object[] {"Veterinario", "Gasto", "Mascotas nuevas"}, new Object[] {"Mascotas nuevas", "Gasto"}, new Object[] {"Suelta", "Gasto", "Nadie"});
        file = fill(file, "Presupuesto", new Object[] {"Mascotas nuevas › Veterinario", TODAY.getYear() + 1, 90_000});
        JsonNode p = ok(u.upload("mio.xlsx", file)).body();
        assertThat(p.get("items")).as("las que ya existen no se listan").hasSize(4);
        assertThat(row(p, "Suelta").get("error").asString()).contains("«Nadie»");
        JsonNode r = ok(u.post(confirm(p), Map.of("rows", keys(p)))).body();
        assertThat(r.get("categories").asInt()).isEqualTo(2);
        assertThat(u.get("/budgets?month=" + (TODAY.getYear() + 1) + "-05").body().at("/rows/0/category").asString()).isEqualTo("Veterinario");
    }

    @Test void elPresupuestoNoReemplazaYElCsvFunciona() throws Exception {
        User u = new User("ana");
        int next = TODAY.getYear() + 1;
        ok(u.put("/budgets", Map.of("month", next + "-03", "categoryId", u.category("FOOD"), "amount", 7)));
        String csv = "Categoría presupuestada;Año;Todos los meses;Diciembre;Otra cosa\nAlimentación;" + next + ";500.000;800.000;x\nSalario;" + next + ";1;;\n";
        JsonNode p = ok(u.upload("p.csv", csv.getBytes(java.nio.charset.StandardCharsets.UTF_8))).body();
        assertThat(p.get("notices").toString()).contains("Otra cosa");
        assertThat(row(p, "Alimentación").get("warnings").toString()).contains("1 mes ya tenía");
        assertThat(row(p, "Salario").get("error").asString()).contains("No existe la categoría de gasto");
        ok(u.post(confirm(p), Map.of("rows", keys(p))));
        assertThat(u.get("/budgets?month=" + next + "-03").body().at("/rows/0/amount").decimalValue()).isEqualByComparingTo("7");
        assertThat(u.get("/budgets?month=" + next + "-04").body().at("/rows/0/amount").decimalValue()).isEqualByComparingTo("500000");
        assertThat(u.get("/budgets?month=" + next + "-12").body().at("/rows/0/amount").decimalValue()).isEqualByComparingTo("800000");
        User viewer = new User("eva");
        viewer.joins(u, "VIEWER");
        assertThat(viewer.upload("p.csv", csv.getBytes(java.nio.charset.StandardCharsets.UTF_8)).status()).isEqualTo(403);
    }
}
