package com.fluia;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import tools.jackson.databind.JsonNode;

class ImportIT extends ApiTest {
    /** Libro sintético con la forma de un presupuesto personal: secciones, fórmulas, total y tabla de tarjetas. */
    static byte[] budget() throws Exception {
        try (var book = new XSSFWorkbook(); var out = new ByteArrayOutputStream()) {
            var s = book.createSheet("Hoja1");
            Object[][] rows = {{"Ingresos"}, {"Empresa Ejemplo", 3000}, {null, "=C2"}, {}, {"Gastos"}, {"TC Banco Azul", 400}, {"Credito Vivienda", 900}, {"Servicio de Celular (3000000000)", 50},
                    {"Servicio de Energia", 0}, {"Administracion Apto", "=100+20"}, {"Cuota Lote", 200}, {"Servicio de Energia", 10}, {null, "=SUM(C6:C12)"}};
            for (int i = 0; i < rows.length; i++) for (int c = 0; c < rows[i].length; c++) {
                var cell = (s.getRow(i) == null ? s.createRow(i) : s.getRow(i)).createCell(c + 1);
                if (rows[i][c] instanceof Integer n) cell.setCellValue(n);
                else if (rows[i][c] instanceof String t && t.startsWith("=")) cell.setCellFormula(t.substring(1));
                else if (rows[i][c] instanceof String t) cell.setCellValue(t);
            }
            var t = book.createSheet("Hoja2");
            var h = t.createRow(2);
            h.createCell(1).setCellValue("Usado"); h.createCell(2).setCellValue("Disponible "); h.createCell(3).setCellValue("Total");
            var r = t.createRow(3);
            r.createCell(0).setCellValue("BancoAzul"); r.createCell(1).setCellValue(1500.25); r.createCell(2).setCellValue(3499.75); r.createCell(3).setCellFormula("C4+B4");
            book.getCreationHelper().createFormulaEvaluator().evaluateAll();
            book.write(out);
            return out.toByteArray();
        }
    }

    static JsonNode item(JsonNode preview, String name) {
        for (JsonNode i : preview.at("/budget/items")) if (i.get("name").asString().equals(name)) return i;
        throw new AssertionError(name + " no está en " + preview);
    }

    @Test void presupuestoConVistaPreviaVinculosYDuplicados() throws Exception {
        User u = new User("ana");
        JsonNode p = ok(u.upload("ejemplo.xlsx", budget())).body();
        assertThat(p.get("layout").asString()).isEqualTo("BUDGET");
        assertThat(u.get("/accounts").body()).isEmpty(); // la vista previa no guarda nada
        assertThat(p.at("/budget/checks")).hasSize(2).allMatch(c -> c.asString().contains("coincide con la suma") && !c.asString().contains("no coincide"));
        assertThat(item(p, "TC Banco Azul").get("target").asString()).isEqualTo("OBLIGATION");
        assertThat(item(p, "TC Banco Azul").get("linkKey").asString()).isEqualTo("Hoja2!4");
        assertThat(item(p, "Credito Vivienda").get("target").asString()).isEqualTo("OBLIGATION");
        assertThat(item(p, "Cuota Lote").get("needsReview").asBoolean()).isTrue();
        assertThat(item(p, "Servicio de Celular").get("categoryCode").asString()).isEqualTo("UTILITIES");
        assertThat(p.toString()).doesNotContain("3000000000");
        assertThat(item(p, "Administracion Apto").get("amount").decimalValue()).isEqualByComparingTo("120");
        assertThat(item(p, "Servicio de Energia").get("warnings").toString()).contains("El valor es 0");
        assertThat(item(p, "BancoAzul").get("total").decimalValue()).isEqualByComparingTo("5000");

        List<Map<String, Object>> items = new ArrayList<>();
        for (JsonNode i : p.at("/budget/items")) {
            Map<String, Object> m = new HashMap<>();
            for (String f : List.of("key", "include", "target", "name", "amount", "used", "total", "linkKey", "needsReview")) m.put(f, i.get(f));
            if (!i.path("categoryCode").isNull()) m.put("categoryId", u.category(i.get("categoryCode").asString()));
            m.put("day", 5);
            items.add(m);
        }
        String next = YearMonth.from(TODAY).plusMonths(1).toString();
        Map<String, Object> body = Map.of("month", next, "createBudget", true, "items", items);
        String path = "/imports/" + p.get("id").asString() + "/confirm-budget";
        // todo o nada: un dato inválido en la última fila no deja nada guardado
        var broken = new ArrayList<>(items);
        var bad = new HashMap<>(items.get(1)); bad.put("categoryId", UUID.randomUUID()); bad.put("target", "EXPENSE"); broken.set(1, bad);
        assertThat(u.post(path, Map.of("month", next, "createBudget", true, "items", broken)).status()).isEqualTo(404);
        assertThat(u.get("/accounts").body()).isEmpty();
        assertThat(u.get("/recurring").body()).isEmpty();

        JsonNode r = ok(u.post(path, body)).body();
        assertThat(r.get("cards").asInt()).isEqualTo(1);
        assertThat(r.get("recurring").asInt()).isEqualTo(7);
        assertThat(r.get("skipped").asInt()).isEqualTo(1);
        assertThat(u.post(path, body).status()).isEqualTo(409);
        JsonNode card = u.get("/accounts").body().get(0);
        assertThat(card.get("debt").decimalValue()).isEqualByComparingTo("1500.25");
        assertThat(u.get("/recurring").text()).contains(card.get("id").asString());
        assertThat(u.month().at("/current/expense").decimalValue()).isEqualByComparingTo("0");
        assertThat(db.sql("SELECT content::text FROM import_batch WHERE id=?::uuid").param(p.get("id").asString()).query(String.class).single()).isEqualTo("{}");

        JsonNode again = ok(u.upload("ejemplo.xlsx", budget())).body();
        assertThat(again.at("/budget/items")).allMatch(i -> !i.get("include").asBoolean());
    }

    static final String CSV = """
            Fecha;Descripción;Valor
            %1$s;Mercado La 14;-1.234,50
            %1$s;Café;-5.000
            %1$s;Café;-5.000
            %1$s;Nómina;2.000.000
            %1$s;Pago tarjeta visa;-300.000
            32/13/2026;Fecha mala;-10
            %1$s;Sin valor;abc
            """.formatted(TODAY.toString());

    Map<String, Object> confirmation(JsonNode preview, UUID account, boolean all) {
        List<Map<String, Object>> rows = new ArrayList<>();
        for (JsonNode r : preview.get("rows")) rows.add(Map.of("row", r.get("row").asInt(), "include", r.get("error").isNull() && (all || r.get("include").asBoolean())));
        return Map.of("mapping", mapping(account), "rows", rows);
    }
    Map<String, Object> mapping(UUID account) { return Map.of("sheet", 0, "headerRow", 0, "date", 0, "description", 1, "amount", 2, "invert", false, "accountId", account); }

    @Test void extractoCsvConErroresYDuplicados() {
        User u = new User("ana");
        UUID bank = u.account("Banco", "BANK", "0", Map.of("gmfApplies", true));
        byte[] bytes = CSV.getBytes(java.nio.charset.Charset.forName("windows-1252"));
        String id = ok(u.upload("extracto.csv", bytes)).body().get("id").asString();
        JsonNode p = ok(u.post("/imports/" + id + "/preview", mapping(bank))).body();
        assertThat(p.get("rows")).hasSize(7);
        assertThat(p.at("/rows/0/amount").decimalValue()).isEqualByComparingTo("-1234.50");
        assertThat(p.at("/rows/1/description").asString()).isEqualTo("Café");
        assertThat(p.at("/rows/2/duplicate").asBoolean()).isFalse(); // dos cafés iguales son legítimos
        assertThat(p.at("/rows/4/include").asBoolean()).isFalse();
        assertThat(p.at("/rows/5/error").asString()).contains("Fecha");
        assertThat(p.at("/rows/6/error").asString()).contains("Valor");
        JsonNode r = ok(u.post("/imports/" + id + "/confirm-table", confirmation(p, bank, false))).body();
        assertThat(r.get("transactions").asInt()).isEqualTo(4);
        assertThat(u.balance(bank)).isEqualByComparingTo("1988765.50");

        String second = ok(u.upload("extracto.csv", bytes)).body().get("id").asString();
        JsonNode dup = ok(u.post("/imports/" + second + "/preview", mapping(bank))).body();
        assertThat(dup.get("notices").toString()).contains("ya se importó");
        for (int i = 0; i < 4; i++) assertThat(dup.at("/rows/" + i + "/duplicate").asBoolean()).isTrue();
        assertThat(u.post("/imports/" + second + "/confirm-table", confirmation(dup, bank, true)).status()).isEqualTo(409);
        assertThat(u.balance(bank)).isEqualByComparingTo("1988765.50");
    }

    @Test void rechazaArchivosInvalidosYAjenos() {
        User u = new User("ana"), other = new User("luis");
        assertThat(u.upload("x.xlsx", new byte[] {'P', 'K', 3, 4, 0, 0}).status()).isEqualTo(422);
        assertThat(u.upload("falso.xlsx", "no soy un excel".getBytes()).detail()).contains("no es un Excel");
        assertThat(u.upload("x.xls", new byte[] {(byte) 0xd0, (byte) 0xcf, 0x11, (byte) 0xe0, 0}).detail()).contains(".xlsx");
        assertThat(u.upload("x.csv", new byte[0]).status()).isEqualTo(422);
        String id = ok(u.upload("a.csv", "Fecha,Concepto,Valor\n".getBytes(StandardCharsets.UTF_8))).body().get("id").asString();
        assertThat(other.delete("/imports/" + id).status()).isEqualTo(404);
    }

    @Test void exportaSinPermitirFormulas() throws Exception {
        User u = new User("ana");
        UUID bank = u.account("Banco", "BANK", "1000");
        ok(u.txn("EXPENSE", bank, null, "FOOD", "10.50", Map.of("description", "=HYPERLINK(\"x\")")));
        String range = "?from=" + TODAY.minusDays(1) + "&to=" + TODAY;
        assertThat(ok(u.get("/export/movimientos" + range + "&format=csv")).text()).contains("'=HYPERLINK").contains("10,50");
        var raw = mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.request(HttpMethod.GET, java.net.URI.create("/api/households/" + u.home + "/export/movimientos" + range))
                .cookie(new jakarta.servlet.http.Cookie("FLUIA_SESSION", u.cookie))).andReturn().getResponse().getContentAsByteArray();
        try (var book = new XSSFWorkbook(new ByteArrayInputStream(raw))) { assertThat(book.getSheetAt(0).getRow(1).getCell(6).getNumericCellValue()).isEqualTo(10.5); }
        for (String w : List.of("presupuestos", "obligaciones")) ok(u.get("/export/" + w + range));
    }
}
