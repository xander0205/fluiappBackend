package com.fluia.transfer;

import com.fluia.engine.Rates;
import com.fluia.engine.Recurrence;
import com.fluia.ledger.AccountRepository;
import com.fluia.ledger.AccountRow;
import com.fluia.ledger.AccountService;
import com.fluia.ledger.AccountType;
import com.fluia.ledger.CardStatements;
import com.fluia.ledger.CategoryService;
import com.fluia.ledger.TxnService;
import com.fluia.planning.RecurringService;
import com.fluia.shared.ApiException;
import com.fluia.shared.Member;
import com.fluia.transfer.SheetReader.Sheet;
import com.fluia.transfer.SheetReader.Value;
import com.fluia.transfer.Template.Column;
import com.fluia.transfer.Template.Source;
import java.io.IOException;
import java.math.BigDecimal;
import java.text.NumberFormat;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.UnaryOperator;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Carga las plantillas. La revisión guarda cada fila con las mismas reglas de los formularios y después deshace todo:
 * así muestra exactamente lo que pasaría, incluso entre hojas que se mencionan.
 */
@Service
class TemplateImport {
    static final int MAX_ROWS = 1000;

    /** exists: ya está en FLUIA y no se cambia. */
    record Row(String key, String sheet, int row, String template, String name, String detail, boolean include, boolean exists, String error, List<String> warnings) {}

    /** Una fila que FLUIA ya tiene. Nunca se reemplaza. */
    private static class Exists extends ApiException { Exists(String message) { super(HttpStatus.CONFLICT, message); } }

    private record Line(Template template, String sheet, int row, Map<String, Value> cells) {
        String key() { return sheet + "!" + row; }
        String where() { return sheet + ", fila " + row; }
    }
    private record Category(UUID id, String name, String kind, String parent, String systemCode) {
        String label() { return parent == null ? name : parent + " › " + name; }
    }

    private final JdbcClient db;
    private final AccountRepository accounts;
    private final AccountService accountService;
    private final RecurringService recurring;
    private final CategoryService categoryService;
    private final TxnService txns;
    private final TransactionTemplate whole, each;

    TemplateImport(JdbcClient db, AccountRepository accounts, AccountService accountService, RecurringService recurring, TxnService txns, CategoryService categoryService, PlatformTransactionManager tx) {
        this.categoryService = categoryService;
        this.db = db; this.accounts = accounts; this.accountService = accountService; this.recurring = recurring; this.txns = txns;
        whole = new TransactionTemplate(tx);
        each = new TransactionTemplate(tx);
        each.setPropagationBehavior(TransactionDefinition.PROPAGATION_NESTED);
    }

    static boolean matches(List<Sheet> sheets) { return sheets.stream().anyMatch(s -> !s.rows().isEmpty() && Template.of(s.rows().getFirst()) != null); }

    // --- descarga

    byte[] file(Member m, String slug, boolean samples) throws IOException {
        List<Template> chosen = slug.equals("completa") ? List.of(Template.values()) : java.util.Arrays.stream(Template.values()).filter(t -> t.slug.equals(slug)).toList();
        if (chosen.isEmpty()) throw ApiException.notFound("esa plantilla");
        // Las categorías del hogar acompañan a las hojas que las mencionan, y van después de ellas.
        if (chosen.stream().anyMatch(Template::usesCategories)) chosen = java.util.stream.Stream.concat(chosen.stream().filter(t -> t != Template.CATEGORIES), java.util.stream.Stream.of(Template.CATEGORIES)).toList();
        var all = accounts.active(m);
        var categories = categories(m);
        Map<Source, List<String>> values = new EnumMap<>(Source.class);
        values.put(Source.INSTITUTIONS, db.sql("""
                SELECT name FROM (SELECT coalesce(i.name,c.name) name, coalesce(i.hidden,false) hidden FROM institution_catalog c LEFT JOIN institution i ON i.catalog_code=c.code AND i.household_id=:h
                  UNION SELECT name,hidden FROM institution WHERE household_id=:h AND catalog_code IS NULL) x WHERE NOT hidden ORDER BY lower(name)""").param("h", m.householdId()).query(String.class).list());
        values.put(Source.LOAN_TYPES, List.copyOf(loanTypes(m, false).keySet()));
        values.put(Source.CATEGORIES, categories.stream().map(Category::label).distinct().toList());
        values.put(Source.PARENTS, categories.stream().filter(c -> c.parent() == null).map(Category::name).distinct().toList());
        values.put(Source.EXPENSES, categories.stream().filter(c -> c.kind().equals("EXPENSE")).map(Category::label).toList());
        values.put(Source.MONEY, all.stream().filter(a -> !a.type().debt()).map(AccountRow::name).toList());
        values.put(Source.PAYERS, all.stream().filter(a -> a.type() != AccountType.LOAN).map(AccountRow::name).toList());
        values.put(Source.DEBTS, all.stream().filter(a -> a.type().debt()).map(AccountRow::name).toList());
        values.put(Source.ALL, all.stream().map(AccountRow::name).toList());
        Map<String, String> codes = new HashMap<>();
        for (Category c : categories) if (c.systemCode() != null) codes.put(c.systemCode(), c.label());
        Map<Template, List<List<Object>>> filled = new EnumMap<>(Template.class);
        filled.put(Template.CATEGORIES, categories.stream().map(c -> java.util.Arrays.<Object>asList(c.name(), c.kind().equals("INCOME") ? "Ingreso" : "Gasto", c.parent())).toList());
        // Desde octubre se planea el año siguiente.
        int year = m.today().getYear() + (m.today().getMonthValue() >= 10 ? 1 : 0);
        if (!samples) filled.put(Template.BUDGET, categories.stream().filter(c -> c.kind().equals("EXPENSE")).map(c -> List.<Object>of(c.label(), year)).toList());
        return TemplateWriter.write(chosen, filled, values, codes, samples, m.today());
    }

    private List<Category> categories(Member m) {
        return db.sql("SELECT c.id,c.name,c.kind,p.name parent,c.system_code FROM category c LEFT JOIN category p ON p.id=c.parent_id WHERE c.household_id=? AND NOT c.archived ORDER BY c.kind,lower(coalesce(p.name,c.name)),c.parent_id IS NOT NULL,lower(c.name)")
                .param(m.householdId()).query(Category.class).list();
    }

    /** Nombre visible y clave, con los cambios que hizo el hogar. */
    private Map<String, String> loanTypes(Member m, boolean hidden) {
        Map<String, String> result = new LinkedHashMap<>();
        db.sql("""
                SELECT name,key FROM (SELECT coalesce(t.name,c.name) name,c.code AS key,coalesce(t.hidden,false) hidden FROM loan_type_catalog c LEFT JOIN loan_type t ON t.catalog_code=c.code AND t.household_id=:h
                  UNION ALL SELECT name,id::text,hidden FROM loan_type WHERE household_id=:h AND catalog_code IS NULL) x WHERE :all OR NOT hidden ORDER BY key='OTHER',lower(name)""")
                .param("h", m.householdId()).param("all", hidden).query((rs, i) -> result.put(rs.getString(1), rs.getString(2))).list();
        return result;
    }

    // --- revisión y carga

    private static List<Line> lines(List<Sheet> sheets, List<String> notices) {
        List<Line> lines = new ArrayList<>();
        int unused = 0;
        for (Sheet s : sheets) {
            Template t = s.rows().isEmpty() ? null : Template.of(s.rows().getFirst());
            if (t == null || s.name().equals(TemplateWriter.LISTS)) continue; // esa hoja solo muestra opciones
            Map<Integer, String> at = new HashMap<>();
            var head = s.rows().getFirst();
            for (int c = 0; c < head.size(); c++) {
                if (head.get(c).blank()) continue;
                String key = BudgetLayout.compact(head.get(c).text());
                if (t.columns.stream().noneMatch(x -> x.key().equals(key))) notices.add("La columna «" + head.get(c).text() + "» de " + s.name() + " no es de la plantilla y no se tiene en cuenta");
                else if (at.containsValue(key)) throw ApiException.invalid("La columna «" + head.get(c).text() + "» está repetida en " + s.name());
                else at.put(c, key);
            }
            for (Column c : t.columns) if (c.required() && !at.containsValue(c.key())) throw ApiException.invalid("A la hoja " + s.name() + " le falta la columna «" + c.name() + "». Descarga la plantilla otra vez");
            for (int r = 1; r < s.rows().size(); r++) {
                Map<String, Value> cells = new HashMap<>();
                var row = s.rows().get(r);
                at.forEach((c, key) -> { if (c < row.size() && !row.get(c).blank()) cells.put(key, row.get(c)); });
                // La plantilla trae todas las categorías: las que quedan sin valores no se presupuestan.
                if (t == Template.BUDGET && cells.containsKey("ano") && Set.of("categoriapresupuestada", "ano", "nota").containsAll(cells.keySet())) { unused++; continue; }
                if (!cells.isEmpty()) lines.add(new Line(t, s.name(), r + 1, cells));
            }
        }
        if (unused > 0) notices.add(unused == 1 ? "Una categoría sin valores no se presupuesta" : unused + " categorías sin valores no se presupuestan");
        if (lines.isEmpty()) throw nothing();
        if (lines.size() > MAX_ROWS) throw ApiException.invalid("El archivo tiene más de " + MAX_ROWS + " filas. Divídelo en varios");
        return lines;
    }

    private static ApiException nothing() { return ApiException.invalid("La plantilla no tiene datos nuevos. Llénala, guárdala y vuelve a subirla"); }

    List<Row> review(Member m, List<Sheet> sheets, List<String> notices) {
        List<Line> lines = lines(sheets, notices);
        if (lines.stream().anyMatch(l -> l.cells().values().stream().anyMatch(v -> v.text().contains(Template.SAMPLE)))) notices.add("Este archivo trae datos de ejemplo. Si los importas, quedan junto a los tuyos");
        Map<String, Row> rows = new HashMap<>();
        whole.executeWithoutResult(tx -> {
            tx.setRollbackOnly();
            Loader loader = new Loader(m);
            for (Line l : ordered(lines)) {
                List<String> warnings = new ArrayList<>();
                String error = null;
                boolean exists = false;
                try { each.executeWithoutResult(x -> loader.save(l, warnings)); }
                catch (Exists e) { exists = true; error = e.getMessage(); }
                catch (ApiException | IllegalArgumentException e) { error = e.getMessage(); }
                catch (DataAccessException e) { error = "Los datos no cumplen una regla de integridad"; }
                loader.reload();
                rows.put(l.key(), new Row(l.key(), l.sheet(), l.row(), l.template().name(), name(l), detail(l), error == null, exists, error, warnings));
            }
        });
        // Las categorías que ya venían en la plantilla no son una novedad.
        var result = lines.stream().map(l -> rows.get(l.key())).filter(r -> !(r.exists() && r.template().equals(Template.CATEGORIES.name()))).toList();
        if (result.isEmpty()) throw nothing();
        return result;
    }

    /** Guarda las filas elegidas. Corre en la transacción de quien llama: todo o nada. */
    Map<Template, Integer> save(Member m, List<Sheet> sheets, Set<String> chosen, List<String> notes) {
        Map<Template, Integer> count = new EnumMap<>(Template.class);
        var lines = lines(sheets, new ArrayList<>());
        if (!lines.stream().map(Line::key).collect(java.util.stream.Collectors.toSet()).containsAll(chosen)) throw ApiException.invalid("Una fila no pertenece a este archivo");
        Loader loader = new Loader(m);
        for (Line l : ordered(lines)) if (chosen.contains(l.key())) {
            List<String> warnings = new ArrayList<>();
            try { loader.save(l, warnings); }
            catch (ApiException e) { throw new ApiException(e.status(), l.where() + ": " + e.getMessage()); }
            catch (IllegalArgumentException e) { throw ApiException.invalid(l.where() + ": " + e.getMessage()); }
            loader.reload();
            warnings.forEach(w -> notes.add(l.where() + ": " + w));
            count.merge(l.template(), 1, Integer::sum);
        }
        return count;
    }

    /** Cuentas antes que lo que las menciona. Los movimientos van por fecha, primero lo que entra, para no dejar una cuenta en negativo por el orden del archivo. */
    private static List<Line> ordered(List<Line> lines) {
        return lines.stream().sorted(Comparator.comparing(Line::template).thenComparing(l -> l.template() != Template.MOVEMENTS || l.cells().get("fechadelmovimiento") == null ? null : LocalFormat.date(l.cells().get("fechadelmovimiento").text()), Comparator.nullsFirst(Comparator.naturalOrder()))
                .thenComparing(l -> l.template() == Template.CATEGORIES && l.cells().containsKey("dentrode"))
                .thenComparing(l -> l.template() == Template.MOVEMENTS && l.cells().containsKey("salede"))).toList();
    }

    private static String name(Line l) {
        Value v = l.cells().get(l.template() == Template.MOVEMENTS ? "descripcion" : l.template().columns.getFirst().key());
        return v == null ? "Sin nombre" : v.text();
    }

    private static String detail(Line l) {
        List<String> parts = new ArrayList<>();
        var format = NumberFormat.getNumberInstance(Locale.of("es", "CO"));
        format.setMaximumFractionDigits(2);
        for (Column c : l.template().columns) {
            Value v = l.cells().get(c.key());
            if (v == null || v.text().equals(name(l)) || c.choices() != null && v.text().equals("No")) continue;
            BigDecimal n = c.kind() == Template.Kind.MONEY || c.kind() == Template.Kind.SIGNED ? v.number() != null ? v.number() : LocalFormat.number(v.text()) : null;
            LocalDate d = c.kind() == Template.Kind.DATE || c.kind() == Template.Kind.PAST ? LocalFormat.date(v.text()) : null;
            parts.add(c.name() + ": " + (n != null ? "$ " + format.format(n) : d != null ? com.fluia.shared.Dates.day(d) : v.text()));
        }
        return String.join(". ", parts);
    }

    /** Lee los campos de una fila y la guarda con el servicio de su formulario. */
    private class Loader {
        private final Member m;
        private List<Category> categories;
        private final Map<String, String> loanTypes = new HashMap<>();
        private final Map<String, Integer> same = new HashMap<>();
        private List<AccountRow> known;
        private Map<String, Value> cells;
        private Template template;

        Loader(Member m) {
            this.m = m;
            loanTypes(m, true).forEach((name, key) -> loanTypes.put(BudgetLayout.compact(name), key));
            reload();
        }

        final void reload() {
            if (categories == null || template == Template.CATEGORIES) categories = categories(m);
            if (known == null || template != null && template.compareTo(Template.LOANS) <= 0) known = accounts.active(m);
        }

        void save(Line l, List<String> warnings) {
            cells = l.cells();
            template = l.template();
            for (Column c : template.columns) if (c.required() && !cells.containsKey(c.key())) throw ApiException.invalid("Falta «" + c.name() + "»");
            switch (template) {
                case CATEGORIES -> newCategory();
                case ACCOUNTS -> {
                    String name = fresh("Nombre de la cuenta");
                    accountService.create(m, new AccountService.Request(name, AccountType.valueOf(choice("Tipo")), text("Entidad"), money("Saldo"), orToday(date("Fecha del saldo")), yes("Privada"), yes("Cobra 4x1000"), null, null));
                }
                case CARDS -> card();
                case LOANS -> loan();
                case ASSETS -> asset();
                case RECURRING -> recurring();
                case BUDGET -> budget(warnings);
                case MOVEMENTS -> movement(warnings);
            }
        }

        private void newCategory() {
            String name = text("Nombre de la categoría"), kind = choice("Tipo"), parent = text("Dentro de");
            UUID inside = parent == null ? null : categories.stream().filter(c -> c.parent() == null && c.kind().equals(kind) && BudgetLayout.compact(c.name()).equals(BudgetLayout.compact(parent))).map(Category::id).findFirst()
                    .orElseThrow(() -> ApiException.invalid("No existe la categoría principal «" + parent + "» de ese tipo"));
            if (categoryService.list(m.householdId()).stream().anyMatch(c -> c.kind().equals(kind) && java.util.Objects.equals(c.parentId(), inside) && BudgetLayout.compact(c.name()).equals(BudgetLayout.compact(name)))) throw new Exists("Ya existe en FLUIA con ese nombre");
            categoryService.create(m, new CategoryService.Request(name, kind, inside));
        }

        private void card() {
            String name = fresh("Nombre de la tarjeta");
            LocalDate cut = date("Corte del extracto"), start = date("Inicio del período"), due = date("Fecha límite del extracto");
            BigDecimal total = money("Pago total del extracto"), minimum = money("Pago mínimo del extracto");
            boolean any = cut != null || start != null || due != null || total != null || minimum != null;
            if (any && (cut == null || due == null || total == null)) throw ApiException.invalid("Para el extracto escribe el corte, la fecha límite y el pago total, o déjalo vacío");
            accountService.create(m, new AccountService.Request(name, AccountType.CREDIT_CARD, text("Entidad"), money("Deuda actual"), orToday(date("Fecha de la deuda")), yes("Privada"), false,
                    new AccountService.Card(money("Cupo total"), whole("Día de corte"), whole("Día de pago"), rate("Tasa efectiva anual (%)"), money("Cuota de manejo"), money("Pago mensual previsto"),
                            any ? new CardStatements.Request(cut, start, due, total, minimum) : null), null));
        }

        private void loan() {
            String name = fresh("Nombre del crédito"), type = loanTypes.get(BudgetLayout.compact(text("Tipo de crédito")));
            if (type == null) throw ApiException.invalid("No existe el tipo de crédito «" + text("Tipo de crédito") + "». Míralos en Ajustes");
            BigDecimal quota = money("Cuota mensual"), insurance = money("Seguros por mes");
            BigDecimal installment = insurance == null ? quota : quota.subtract(insurance);
            if (installment.signum() <= 0) throw ApiException.invalid("La cuota debe ser mayor que los seguros");
            String day = choice("El banco cobra intereses por");
            accountService.create(m, new AccountService.Request(name, AccountType.LOAN, text("Entidad"), money("Cuánto debes"), orToday(date("Fecha de ese saldo")), yes("Privado"), false, null,
                    new AccountService.Loan(type, rate("Tasa (%)"), Rates.Type.valueOf(choice("Modalidad de la tasa")), whole("Cuotas que faltan"), installment, insurance, whole("Día de pago"), positive("Monto desembolsado"),
                            date("Fecha de desembolso"), whole("Cuotas pactadas"), digits("Últimos 4 dígitos"), choice("La tasa es"), day == null ? null : Rates.DayCount.valueOf(day), account("Pagas desde"), true)));
        }

        private void asset() {
            String name = text("Nombre del bien");
            if (db.sql("SELECT name FROM asset WHERE household_id=? AND NOT archived AND (NOT is_private OR owner_id=?)").params(m.householdId(), m.userId()).query(String.class).list().stream().anyMatch(n -> BudgetLayout.compact(n).equals(BudgetLayout.compact(name))))
                throw new Exists("Ya existe en FLUIA con ese nombre");
            UUID id = db.sql("INSERT INTO asset (household_id,owner_id,kind,name,is_private) VALUES (?,?,?,?,?) RETURNING id").params(m.householdId(), m.userId(), choice("Tipo"), name, yes("Privado")).query(UUID.class).single();
            db.sql("INSERT INTO asset_valuation (asset_id,valued_on,value) VALUES (?,?,?)").params(id, orToday(date("Fecha del valor")), money("Valor")).update();
        }

        private void recurring() {
            String name = text("Nombre del recurrente");
            var items = recurring.list(m);
            if (items.stream().anyMatch(r -> r.active() && BudgetLayout.compact(r.name()).equals(BudgetLayout.compact(name)))) throw new Exists("Ya existe en FLUIA con ese nombre");
            var kind = RecurringService.Kind.valueOf(choice("Tipo"));
            UUID debt = account("Deuda que paga");
            if (debt != null && items.stream().anyMatch(r -> r.active() && debt.equals(r.debtAccountId()))) throw new Exists("Esa deuda ya tiene un pago programado");
            recurring.create(m, new RecurringService.Request(kind, name, money("Valor"), category("Categoría", kind.name()), account("Cuenta"), debt, Recurrence.Frequency.valueOf(choice("Frecuencia")),
                    date("Primera fecha"), date("Fecha final"), whole("Avisar días antes"), yes("Valor por confirmar"), yes("Privado"), true, false, date("Factura desde"), date("Factura hasta")));
        }

        private void budget(List<String> warnings) {
            UUID category = category("Categoría presupuestada", "EXPENSE");
            int year = whole("Año"), saved = 0, kept = 0;
            BigDecimal general = money("Todos los meses");
            for (int n = 1; n <= 12; n++) {
                BigDecimal own = money(Template.BUDGET.columns.get(n + 2).name()), value = own != null ? own : general;
                if (value == null) continue;
                if (db.sql("INSERT INTO budget (household_id,month,category_id,user_id,amount) VALUES (?,?,?,NULL,?) ON CONFLICT DO NOTHING").params(m.householdId(), LocalDate.of(year, n, 1), category, value).update() > 0) saved++; else kept++;
            }
            if (saved + kept == 0) throw ApiException.invalid("Escribe «Todos los meses» o el valor de algún mes");
            if (saved == 0) throw new Exists("Esa categoría ya tiene presupuesto en esos meses");
            if (kept > 0) warnings.add(kept + (kept == 1 ? " mes ya tenía" : " meses ya tenían") + " presupuesto y no cambia");
        }

        private void movement(List<String> warnings) {
            String type = choice("Tipo");
            boolean extra = type.equals("EXTRA");
            var kind = extra ? TxnService.Type.DEBT_PAYMENT : TxnService.Type.valueOf(type);
            UUID from = account("Sale de"), to = account("Entra a");
            LocalDate date = date("Fecha del movimiento");
            BigDecimal amount = positive("Valor");
            String description = text("Descripción"), base = "PLANTILLA|" + type + "|" + from + "|" + to + "|" + date + "|" + amount.stripTrailingZeros().toPlainString() + "|" + BudgetLayout.normalize(description);
            // Dos compras iguales el mismo día son legítimas: se distinguen por su orden.
            String hash = ImportService.sha((base + "|" + same.merge(base, 1, Integer::sum)).getBytes(java.nio.charset.StandardCharsets.UTF_8));
            if (db.sql("SELECT EXISTS (SELECT 1 FROM txn WHERE household_id=? AND import_hash=? AND status='POSTED')").params(m.householdId(), hash).query(Boolean.class).single()) throw new Exists("Ya se importó antes");
            if (db.sql("SELECT EXISTS (SELECT 1 FROM txn WHERE household_id=? AND import_hash IS NULL AND status='POSTED' AND parent_id IS NULL AND effective_date=? AND amount=? AND from_account_id IS NOT DISTINCT FROM ?::uuid AND to_account_id IS NOT DISTINCT FROM ?::uuid)")
                    .params(m.householdId(), date, amount, from == null ? null : from.toString(), to == null ? null : to.toString()).query(Boolean.class).single()) warnings.add("Hay un movimiento con la misma fecha, valor y cuenta");
            String side = kind == TxnService.Type.INCOME || kind == TxnService.Type.EXPENSE ? kind.name() : null;
            if (side != null && !cells.containsKey("categoria")) throw ApiException.invalid("Falta «Categoría»");
            var saved = txns.create(m, new TxnService.Request(kind, from, to, category("Categoría", side), amount, money("Intereses"), money("Seguros"), money("Otros cargos"), date, date, description, text("Notas"), null, null,
                    whole("Cuotas"), null, null, null, money("De ellos, mora"), extra), null, hash);
            warnings.addAll(saved.warnings());
        }

        // --- lectura de campos

        private Column column(String name) { return template.columns.stream().filter(c -> c.name().equals(name)).findFirst().orElseThrow(); }

        private Value cell(String name) {
            Value v = cells.get(column(name).key());
            if (v != null && v.error()) throw ApiException.invalid("«" + name + "» tiene una fórmula con error");
            return v;
        }

        private String text(String name) {
            Value v = cell(name);
            if (v == null) return null;
            String s = v.text().strip();
            int max = column(name).max();
            if (max > 0 && s.length() > max) throw ApiException.invalid("«" + name + "» supera " + max + " caracteres");
            return s;
        }

        /** Nombre de una cuenta, tarjeta o crédito que aún no existe. */
        private String fresh(String column) {
            String name = text(column);
            if (known.stream().anyMatch(a -> BudgetLayout.compact(a.name()).equals(BudgetLayout.compact(name)))) throw new Exists("Ya existe en FLUIA con ese nombre");
            return name;
        }

        private BigDecimal money(String name) {
            Value v = cell(name);
            if (v == null) return null;
            BigDecimal n = v.number() != null ? v.number() : LocalFormat.number(v.text());
            if (n == null) throw ApiException.invalid("«" + name + "» no es un valor válido: " + v.text());
            if (n.signum() < 0 && column(name).kind() != Template.Kind.SIGNED) throw ApiException.invalid("«" + name + "» no puede ser negativo");
            if (n.stripTrailingZeros().scale() > 2) throw ApiException.invalid("«" + name + "» tiene más de dos decimales");
            if (n.precision() - n.scale() > 15) throw ApiException.invalid("«" + name + "» es demasiado grande");
            return n;
        }

        private BigDecimal positive(String name) {
            BigDecimal n = money(name);
            if (n != null && n.signum() == 0) throw ApiException.invalid("«" + name + "» debe ser mayor que cero");
            return n;
        }

        private BigDecimal rate(String name) {
            Value v = cell(name);
            if (v == null) return null;
            String s = v.text().replaceAll("[%\\s]", "").replace(',', '.');
            if (!s.matches("\\d{1,3}(\\.\\d+)?") || new BigDecimal(s).compareTo(BigDecimal.valueOf(200)) > 0) throw ApiException.invalid("«" + name + "» no es una tasa válida: " + v.text() + ". Escribe 12,48 para 12,48 %");
            return new BigDecimal(s);
        }

        private Integer whole(String name) {
            Value v = cell(name);
            if (v == null) return null;
            int min = 1, max = switch (column(name).kind()) { case DAY -> 31; case INSTALLMENTS, NOTICE -> 60; case YEAR -> 2100; default -> 600; };
            if (column(name).kind() == Template.Kind.NOTICE) min = 0;
            if (column(name).kind() == Template.Kind.YEAR) min = 2000;
            if (v.text().matches("\\d{1,4}") && Integer.parseInt(v.text()) >= min && Integer.parseInt(v.text()) <= max) return Integer.valueOf(v.text());
            throw ApiException.invalid("«" + name + "» debe ser un número entero entre " + min + " y " + max);
        }

        private LocalDate date(String name) {
            Value v = cell(name);
            if (v == null) return null;
            LocalDate d = LocalFormat.date(v.text());
            if (d == null || d.getYear() < 1950 || d.getYear() > 2150) throw ApiException.invalid("«" + name + "» no es una fecha válida: " + v.text() + ". Escríbela como 31/12/2026");
            if (column(name).kind() == Template.Kind.PAST && d.isAfter(m.today())) throw ApiException.invalid("«" + name + "» no puede ser futura");
            return d;
        }

        private LocalDate orToday(LocalDate d) { return d == null ? m.today() : d; }

        private String digits(String name) {
            Value v = cell(name);
            if (v == null) return null;
            // Excel quita los ceros de la izquierda cuando la celda es un número.
            String s = v.number() != null && v.text().matches("\\d{1,3}") ? "0".repeat(4 - v.text().length()) + v.text() : v.text();
            if (!s.matches("\\d{4}")) throw ApiException.invalid("Escribe solo los últimos 4 dígitos del crédito");
            return s;
        }

        private String choice(String name) {
            Value v = cell(name);
            if (v == null) return null;
            UnaryOperator<String> c = BudgetLayout::compact;
            for (var e : column(name).choices().entrySet()) if (c.apply(e.getKey()).equals(c.apply(v.text())) || e.getValue().equalsIgnoreCase(v.text().strip())) return e.getValue();
            throw ApiException.invalid("«" + name + "» debe ser: " + String.join(", ", column(name).choices().keySet()));
        }

        private boolean yes(String name) { return "true".equals(choice(name)); }

        private UUID account(String name) {
            String s = text(name);
            if (s == null) return null;
            var found = known.stream().filter(a -> BudgetLayout.compact(a.name()).equals(BudgetLayout.compact(s))).toList();
            if (found.isEmpty()) throw ApiException.invalid("No existe «" + s + "». Créala primero o inclúyela en el mismo archivo");
            if (found.size() > 1) throw ApiException.invalid("Tienes varias cuentas llamadas «" + s + "». Cambia el nombre de una");
            return found.getFirst().id();
        }

        private UUID category(String name, String kind) {
            String s = text(name);
            if (s == null) return null;
            if (kind == null || kind.equals("OBLIGATION")) throw ApiException.invalid("Este tipo no lleva categoría");
            String key = BudgetLayout.compact(s);
            var exact = categories.stream().filter(c -> c.kind().equals(kind) && BudgetLayout.compact(c.label()).equals(key)).toList();
            var found = exact.isEmpty() ? categories.stream().filter(c -> c.kind().equals(kind) && BudgetLayout.compact(c.name()).equals(key)).toList() : exact;
            if (found.isEmpty()) throw ApiException.invalid("No existe la categoría de " + (kind.equals("INCOME") ? "ingreso" : "gasto") + " «" + s + "»");
            if (found.size() > 1) throw ApiException.invalid("Hay varias categorías «" + s + "». Escríbela así: Principal › Subcategoría");
            return found.getFirst().id();
        }
    }
}
