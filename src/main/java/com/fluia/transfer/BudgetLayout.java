package com.fluia.transfer;

import com.fluia.transfer.SheetReader.Sheet;
import com.fluia.transfer.SheetReader.Value;
import java.math.BigDecimal;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/** Interpreta un presupuesto con secciones Ingresos y Gastos, y tablas de tarjetas con Usado, Disponible y Total. */
final class BudgetLayout {
    enum Target { INCOME, EXPENSE, OBLIGATION, CARD }

    /** linkKey: tarjeta de este mismo archivo que se paga con la obligación. */
    record Item(String key, String sheet, int row, Target target, String name, BigDecimal amount, BigDecimal used, BigDecimal total, String categoryCode,
                String linkKey, boolean include, boolean needsReview, List<String> warnings) {}
    record Parsed(List<Item> items, List<String> checks) {}

    private static final Pattern LONG_NUMBER = Pattern.compile("\\(?\\s*\\+?\\d[\\d\\s-]{5,}\\d\\s*\\)?");
    private static final Pattern CARD = Pattern.compile("^(tc|t\\.c\\.|tarjeta|tdc)\\b.*");
    private static final Pattern DEBT = Pattern.compile(".*\\b(credito|hipoteca|hipotecario|libranza|prestamo|leasing)\\b.*");
    private static final Map<String, List<String>> CATEGORIES = new java.util.LinkedHashMap<>();
    static {
        CATEGORIES.put("INSURANCE", List.of("seguro", "poliza"));
        CATEGORIES.put("EDUCATION", List.of("colegio", "universidad", "matricula", "pension escolar", "curso"));
        CATEGORIES.put("FAMILY", List.of("manutencion", "manutension", "alimentos hijos", "cuota alimentaria"));
        CATEGORIES.put("UTILITIES", List.of("agua", "acueducto", "gas", "internet", "celular", "energia", "luz", "telefono"));
        CATEGORIES.put("HOUSING", List.of("administracion", "arriendo", "apto", "apartamento", "casa"));
        CATEGORIES.put("FOOD", List.of("alimentacion", "mercado", "restaurante", "comida"));
        CATEGORIES.put("TRANSPORT", List.of("vehiculo", "carro", "moto", "gasolina", "transporte", "peaje", "parqueadero", "taxi", "uber"));
        CATEGORIES.put("HEALTH", List.of("salud", "medicina", "eps", "farmacia", "drogueria", "medico"));
        CATEGORIES.put("SUBSCRIPTIONS", List.of("netflix", "spotify", "suscripcion", "streaming"));
        CATEGORIES.put("TAXES", List.of("impuesto", "predial", "retencion", "dian"));
        CATEGORIES.put("LEISURE", List.of("viaje", "cine", "ocio"));
    }

    private BudgetLayout() {}

    static String normalize(String s) {
        return Normalizer.normalize(s, Normalizer.Form.NFD).replaceAll("\\p{M}", "").toLowerCase(Locale.ROOT).replaceAll("\\s+", " ").trim();
    }

    static String categoryFor(String name) {
        String n = " " + normalize(name).replaceAll("[^a-z0-9]+", " ") + " ";
        for (var e : CATEGORIES.entrySet()) for (String word : e.getValue()) if (n.contains(" " + word + " ")) return e.getKey();
        return null;
    }

    static boolean matches(List<Sheet> sheets) {
        return sheets.stream().flatMap(s -> s.rows().stream()).anyMatch(r -> section(r) != null || cardHeader(r) != null);
    }

    private static Target section(List<Value> row) {
        List<Value> filled = row.stream().filter(v -> !v.blank()).toList();
        if (filled.size() != 1) return null;
        return switch (normalize(filled.getFirst().text())) {
            case "ingreso", "ingresos" -> Target.INCOME;
            case "gasto", "gastos", "egreso", "egresos" -> Target.EXPENSE;
            default -> null;
        };
    }

    /** Posiciones de usado, disponible y total. */
    private static int[] cardHeader(List<Value> row) {
        int used = -1, available = -1, total = -1;
        for (int i = 0; i < row.size(); i++) if (!row.get(i).blank()) switch (normalize(row.get(i).text())) {
            case "usado", "utilizado" -> used = i;
            case "disponible" -> available = i;
            case "total", "cupo", "cupo total" -> total = i;
            default -> { }
        }
        return used >= 1 && total >= 0 ? new int[] {used, available, total} : null;
    }

    static Parsed parse(List<Sheet> sheets) {
        List<Item> items = new ArrayList<>();
        List<String> checks = new ArrayList<>();
        for (Sheet sheet : sheets) {
            Target section = null;
            int[] cards = null;
            BigDecimal sum = BigDecimal.ZERO;
            Set<String> seen = new HashSet<>();
            for (int i = 0; i < sheet.rows().size(); i++) {
                List<Value> row = sheet.rows().get(i);
                if (row.stream().allMatch(Value::blank)) { cards = null; continue; }
                int[] header = cardHeader(row);
                if (header != null) { cards = header; section = null; continue; }
                if (section(row) != null) { section = section(row); sum = BigDecimal.ZERO; seen.clear(); cards = null; continue; }
                if (cards != null) { items.add(card(sheet.name(), i, row, cards)); continue; }
                if (section == null) continue;
                Value label = row.stream().filter(v -> !v.blank() && number(v) == null && !v.error()).findFirst().orElse(null);
                int at = label == null ? -1 : row.indexOf(label);
                BigDecimal amount = null;
                boolean error = false;
                for (int c = at + 1; c < row.size() && amount == null; c++) { error |= row.get(c).error(); amount = number(row.get(c)); }
                String where = sheet.name() + ", fila " + (i + 1);
                if (label == null || normalize(label.text()).startsWith("total")) {
                    if (amount != null) checks.add(where + (amount.compareTo(sum) == 0 ? ": el total coincide con la suma de sus filas" : ": el total del archivo no coincide con la suma de sus filas"));
                    continue;
                }
                sum = sum.add(amount == null ? BigDecimal.ZERO : amount);
                items.add(line(sheet.name(), i, section, label.text(), amount, error, seen));
            }
        }
        return new Parsed(link(items), checks);
    }

    private static BigDecimal number(Value v) { return v.number() != null ? v.number() : LocalFormat.number(v.text()); }

    private static Item line(String sheet, int i, Target section, String text, BigDecimal amount, boolean error, Set<String> seen) {
        List<String> warnings = new ArrayList<>();
        String name = LONG_NUMBER.matcher(text).replaceAll(" ").replaceAll("\\s+", " ").trim();
        if (!name.equals(text.replaceAll("\\s+", " ").trim())) warnings.add("Quitamos de la descripción un número de teléfono o contrato");
        if (name.isEmpty()) name = "Sin descripción";
        String n = normalize(name);
        Target target = section;
        boolean review = false;
        if (section == Target.EXPENSE) {
            if (CARD.matcher(n).matches()) { target = Target.OBLIGATION; warnings.add("Es el pago de una tarjeta: no se cuenta como gasto, porque las compras ya lo son"); }
            else if (DEBT.matcher(n).matches()) { target = Target.OBLIGATION; warnings.add("El archivo no separa capital, intereses y seguros. Registra el crédito para verlos por aparte"); }
            else if (n.startsWith("cuota ")) { target = Target.OBLIGATION; review = true; warnings.add("Confirma si esta cuota paga una deuda; si no, cámbiala a gasto"); }
        }
        boolean include = true;
        if (error || amount == null) { include = false; review = true; warnings.add(error ? "La fórmula tiene un error" : "No tiene un valor numérico"); amount = BigDecimal.ZERO; }
        else if (amount.signum() < 0) { include = false; review = true; warnings.add("El valor es negativo"); }
        else if (amount.signum() == 0) { review = true; warnings.add("El valor es 0: confirma cuánto pagas"); }
        if (!seen.add(n)) { include = false; warnings.add("Aparece más de una vez en el archivo"); }
        String category = target == Target.EXPENSE ? categoryFor(name) : null;
        if (target == Target.EXPENSE && category == null) category = "OTHER_EXPENSE";
        if (target == Target.INCOME) category = "OTHER_INCOME";
        return new Item(sheet + "!" + (i + 1), sheet, i + 1, target, name, amount, null, null, category, null, include, review, warnings);
    }

    private static Item card(String sheet, int i, List<Value> row, int[] at) {
        List<String> warnings = new ArrayList<>();
        String name = row.stream().limit(at[0]).filter(v -> !v.blank()).map(Value::text).findFirst().orElse("Tarjeta");
        BigDecimal used = cell(row, at[0]), available = at[1] < 0 ? null : cell(row, at[1]), total = cell(row, at[2]);
        boolean valid = used != null && total != null && used.signum() >= 0 && total.signum() >= 0;
        if (!valid) warnings.add("Falta el valor usado o el cupo total");
        else if (available != null && used.add(available).compareTo(total) != 0) warnings.add("Usado más disponible no suma el cupo total");
        warnings.add("El archivo no trae corte, fecha de pago ni tasa: complétalos para proyectar los pagos");
        return new Item(sheet + "!" + (i + 1), sheet, i + 1, Target.CARD, name, null, used, total, null, null, valid, true, warnings);
    }

    private static BigDecimal cell(List<Value> row, int at) { return at < row.size() ? number(row.get(at)) : null; }

    /** Une «TC Banco Azul» con la tarjeta «Banco Azul» comparando solo letras y números. */
    private static List<Item> link(List<Item> items) {
        List<Item> cards = items.stream().filter(c -> c.target() == Target.CARD).toList();
        return items.stream().map(o -> {
            if (o.target() != Target.OBLIGATION || !CARD.matcher(normalize(o.name())).matches()) return o;
            List<Item> found = cards.stream().filter(c -> compact(o.name()).endsWith(compact(c.name()))).toList();
            return found.size() != 1 ? o : new Item(o.key(), o.sheet(), o.row(), o.target(), o.name(), o.amount(), o.used(), o.total(), o.categoryCode(), found.getFirst().key(), o.include(), o.needsReview(), o.warnings());
        }).toList();
    }

    static String compact(String s) { return normalize(s).replaceAll("[^a-z0-9]", ""); }
}
