package com.fluia.transfer;

import com.fluia.engine.Recurrence;
import com.fluia.ledger.AccountRepository;
import com.fluia.ledger.AccountRow;
import com.fluia.ledger.AccountService;
import com.fluia.ledger.AccountType;
import com.fluia.ledger.TxnService;
import com.fluia.planning.RecurringService;
import com.fluia.shared.ApiException;
import com.fluia.shared.Audit;
import com.fluia.shared.Member;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Digits;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.PositiveOrZero;
import jakarta.validation.constraints.Size;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

/** Lee, muestra y solo después de confirmar guarda, todo o nada. Al terminar borra las celdas leídas. */
@Service
class ImportService {
    record Content(List<SheetReader.Sheet> sheets, BudgetLayout.Parsed budget, Mapping mapping) {}

    /** Columnas desde 0. Se usa amount con signo, o bien debit y credit por separado. */
    record Mapping(@Min(0) int sheet, @Min(0) int headerRow, @NotNull @Min(0) Integer date, @NotNull @Min(0) Integer description, @Min(0) Integer amount, @Min(0) Integer debit,
                   @Min(0) Integer credit, boolean invert, UUID accountId) {}
    record TableRow(int row, LocalDate date, String description, BigDecimal amount, String kind, UUID categoryId, boolean include, boolean duplicate, String error, List<String> warnings, String hash) {}
    record Preview(UUID id, String fileName, String layout, List<String> notices, BudgetLayout.Parsed budget, List<String> sheetNames, List<String> columns, List<List<String>> sample, Mapping mapping, List<TableRow> rows, List<TemplateImport.Row> items) {}

    record BudgetItem(@NotBlank String key, boolean include, @NotNull BudgetLayout.Target target, @NotBlank @Size(max = 120) String name, @PositiveOrZero @Digits(integer = 15, fraction = 2) BigDecimal amount,
                      @PositiveOrZero @Digits(integer = 15, fraction = 2) BigDecimal used, @PositiveOrZero @Digits(integer = 15, fraction = 2) BigDecimal total, UUID categoryId, String linkKey,
                      @Min(1) @Max(31) Integer day, @Min(1) @Max(31) Integer cutDay, boolean needsReview) {}
    record BudgetConfirm(@NotNull YearMonth month, UUID accountId, boolean createBudget, @NotNull @Size(max = 1000) List<@Valid BudgetItem> items) {}
    record RowChoice(int row, boolean include, UUID categoryId) {}
    record TableConfirm(@NotNull @Valid Mapping mapping, @NotNull @Size(max = 10000) List<@Valid RowChoice> rows) {}
    record TemplateConfirm(@NotNull @Size(min = 1, max = TemplateImport.MAX_ROWS) List<@NotBlank String> rows) {}
    record Result(int recurring, int cards, int transactions, int budgets, int skipped, List<String> notes, int accounts, int loans, int assets, int categories) {
        Result(int recurring, int cards, int transactions, int budgets, int skipped, List<String> notes) { this(recurring, cards, transactions, budgets, skipped, notes, 0, 0, 0, 0); }
    }

    private record Batch(UUID id, String fileName, String layout, String status, String content) {}

    /** Movimientos que suelen ser traslados o pagos de tarjeta y se contarían dos veces. */
    private static final Pattern INTERNAL = Pattern.compile(".*\\b(pago (de )?(tc|tarjeta)|pago tarj|traslado|transferencia (a|entre) (cuenta|mis)|abono (a )?(tarjeta|credito)).*");

    private final JdbcClient db;
    private final ObjectMapper json;
    private final AccountRepository accounts;
    private final AccountService accountService;
    private final RecurringService recurring;
    private final TxnService txns;
    private final Audit audit;
    private final TemplateImport templates;

    ImportService(JdbcClient db, ObjectMapper json, AccountRepository accounts, AccountService accountService, RecurringService recurring, TxnService txns, Audit audit, TemplateImport templates) {
        this.templates = templates;
        this.db = db; this.json = json; this.accounts = accounts; this.accountService = accountService; this.recurring = recurring; this.txns = txns; this.audit = audit;
    }

    Preview upload(Member m, String fileName, byte[] bytes) {
        List<SheetReader.Sheet> sheets = SheetReader.read(bytes);
        if (fileName != null && fileName.toLowerCase(java.util.Locale.ROOT).endsWith(".xlsx") && bytes[0] != 'P') throw ApiException.invalid("El archivo dice ser .xlsx, pero no es un Excel. Vuelve a guardarlo desde tu programa de hojas de cálculo.");
        boolean template = TemplateImport.matches(sheets), budget = !template && BudgetLayout.matches(sheets);
        Content content = template ? new Content(sheets, null, null) : budget ? new Content(List.of(), markExisting(m, BudgetLayout.parse(sheets)), null) : new Content(sheets, null, guess(sheets));
        String name = fileName == null ? "archivo" : fileName.replaceAll("[\\\\/\\p{Cntrl}]", "_");
        UUID id = db.sql("INSERT INTO import_batch (household_id,created_by,file_name,file_sha256,layout,content) VALUES (?,?,?,?,?,?::jsonb) RETURNING id")
                .params(m.householdId(), m.userId(), name.length() > 120 ? name.substring(0, 120) : name, sha(bytes), template ? "TEMPLATE" : budget ? "BUDGET" : "TABLE", json.writeValueAsString(content)).query(UUID.class).single();
        return preview(m, id, null);
    }

    Preview preview(Member m, UUID id, Mapping mapping) {
        Batch b = batch(m, id, false);
        Content c = json.readValue(b.content(), Content.class);
        List<String> notices = new ArrayList<>();
        if (db.sql("SELECT count(*) FROM import_batch x JOIN import_batch y ON y.file_sha256=x.file_sha256 AND y.household_id=x.household_id WHERE x.id=? AND y.status='CONFIRMED'").param(id).query(Integer.class).single() > 0)
            notices.add("Este mismo archivo ya se importó antes en este hogar");
        if (c.budget() != null) return new Preview(id, b.fileName(), b.layout(), notices, c.budget(), null, null, null, null, null, null);
        if (b.layout().equals("TEMPLATE")) {
            var items = templates.review(m, c.sheets(), notices);
            return new Preview(id, b.fileName(), b.layout(), notices, null, null, null, null, null, null, items);
        }
        Mapping used = mapping != null ? mapping : c.mapping();
        int at = used == null ? 0 : used.sheet();
        if (at >= c.sheets().size()) throw ApiException.invalid("Esa hoja no existe");
        var rows = c.sheets().get(at).rows();
        int header = used == null ? 0 : used.headerRow();
        if (!rows.isEmpty() && header >= rows.size()) throw ApiException.invalid("Esa fila de encabezados no existe");
        List<String> columns = new ArrayList<>();
        int width = rows.stream().mapToInt(List::size).max().orElse(0);
        for (int i = 0; i < width; i++) columns.add(rows.isEmpty() || i >= rows.get(header).size() || rows.get(header).get(i).blank() ? "Columna " + (i + 1) : rows.get(header).get(i).text());
        var sample = rows.stream().limit(15).map(r -> r.stream().map(v -> v.text() == null ? "" : v.text()).toList()).toList();
        return new Preview(id, b.fileName(), b.layout(), notices, null, c.sheets().stream().map(SheetReader.Sheet::name).toList(), columns, sample, used, used == null ? List.of() : table(m, rows, used), null);
    }

    private Batch batch(Member m, UUID id, boolean lock) {
        Batch b = db.sql("SELECT id,file_name,layout,status,content::text content FROM import_batch WHERE id=? AND household_id=? AND created_by=?" + (lock ? " FOR UPDATE" : ""))
                .params(id, m.householdId(), m.userId()).query(Batch.class).optional().orElseThrow(() -> ApiException.notFound("esa importación"));
        if (!b.status().equals("PREVIEW")) throw ApiException.conflict("Esa importación ya se procesó");
        return b;
    }

    // --- presupuesto

    private BudgetLayout.Parsed markExisting(Member m, BudgetLayout.Parsed parsed) {
        var known = recurring.list(m).stream().filter(RecurringService.Item::active).map(r -> BudgetLayout.compact(r.name())).collect(Collectors.toSet());
        var cards = accounts.active(m).stream().filter(a -> a.type() == AccountType.CREDIT_CARD).map(a -> BudgetLayout.compact(a.name())).collect(Collectors.toSet());
        return new BudgetLayout.Parsed(parsed.items().stream().map(i -> {
            if (!(i.target() == BudgetLayout.Target.CARD ? cards : known).contains(BudgetLayout.compact(i.name()))) return i;
            var warnings = new ArrayList<>(i.warnings());
            warnings.add("Ya existe en FLUIA con ese nombre");
            return new BudgetLayout.Item(i.key(), i.sheet(), i.row(), i.target(), i.name(), i.amount(), i.used(), i.total(), i.categoryCode(), i.linkKey(), false, i.needsReview(), warnings);
        }).toList(), parsed.checks());
    }

    @Transactional
    Result confirmBudget(Member m, UUID id, BudgetConfirm r) {
        Batch b = batch(m, id, true);
        if (!b.layout().equals("BUDGET")) throw ApiException.invalid("Este archivo se importa como tabla de movimientos");
        var known = json.readValue(b.content(), Content.class).budget().items().stream().collect(Collectors.toMap(BudgetLayout.Item::key, i -> i));
        if (r.items().stream().map(BudgetItem::key).distinct().count() != r.items().size()) throw ApiException.invalid("Hay filas repetidas en la confirmación");
        Map<String, UUID> cards = new HashMap<>();
        for (var a : accounts.active(m)) if (a.type() == AccountType.CREDIT_CARD)
            known.values().stream().filter(k -> k.target() == BudgetLayout.Target.CARD && BudgetLayout.compact(k.name()).equals(BudgetLayout.compact(a.name()))).forEach(k -> cards.put(k.key(), a.id()));
        int recurringCount = 0, cardCount = 0, skipped = 0;
        Map<UUID, BigDecimal> budget = new HashMap<>();
        // Las tarjetas van primero para poder vincular sus pagos.
        for (BudgetItem i : r.items().stream().sorted(java.util.Comparator.comparing(x -> x.target() != BudgetLayout.Target.CARD)).toList()) {
            var origin = known.get(i.key());
            if (origin == null) throw ApiException.invalid("Una fila no pertenece a este archivo");
            if (!i.include()) { skipped++; continue; }
            try {
                if ((origin.target() == BudgetLayout.Target.CARD) != (i.target() == BudgetLayout.Target.CARD)) throw ApiException.invalid("Una tarjeta no puede cambiar de tipo");
                if (i.target() == BudgetLayout.Target.CARD) {
                    if (i.used() == null || i.total() == null) throw ApiException.invalid("Falta el valor usado o el cupo");
                    cards.put(i.key(), accountService.create(m, new AccountService.Request(i.name(), AccountType.CREDIT_CARD, null, i.used(), m.today(), false, false,
                            new AccountService.Card(i.total(), i.cutDay(), i.day(), null, null, null, null), null)));
                    cardCount++;
                    continue;
                }
                if (i.amount() == null) throw ApiException.invalid("Falta el valor");
                var kind = RecurringService.Kind.valueOf(i.target().name());
                UUID link = i.linkKey() == null || kind != RecurringService.Kind.OBLIGATION ? null : cards.get(i.linkKey());
                UUID category = kind == RecurringService.Kind.OBLIGATION ? null : i.categoryId();
                recurring.create(m, new RecurringService.Request(kind, i.name(), i.amount(), category, r.accountId(), link, Recurrence.Frequency.MONTHLY, day(r.month(), i.day() == null ? 1 : i.day()), null, 3,
                        i.needsReview() || i.day() == null, false, true, null, null, null));
                recurringCount++;
                if (kind == RecurringService.Kind.EXPENSE && category != null) budget.merge(category, i.amount(), BigDecimal::add);
            } catch (ApiException e) { throw new ApiException(e.status(), origin.sheet() + ", fila " + origin.row() + " («" + i.name() + "»): " + e.getMessage()); }
        }
        int budgets = 0;
        if (r.createBudget()) for (var e : budget.entrySet()) if (e.getValue().signum() > 0)
            budgets += db.sql("INSERT INTO budget (household_id,month,category_id,amount) VALUES (?,?,?,?) ON CONFLICT DO NOTHING").params(m.householdId(), r.month().atDay(1), e.getKey(), e.getValue()).update();
        return finish(m, id, new Result(recurringCount, cardCount, 0, budgets, skipped, List.of("Los valores quedaron como compromisos previstos. Ningún saldo de cuenta cambió, salvo la deuda inicial de las tarjetas creadas.")));
    }

    private static LocalDate day(YearMonth month, int day) { return month.atDay(Math.min(day, month.lengthOfMonth())); }

    // --- tabla de movimientos

    private static Mapping guess(List<SheetReader.Sheet> sheets) {
        for (int s = 0; s < sheets.size(); s++) {
            var rows = sheets.get(s).rows();
            for (int i = 0; i < Math.min(rows.size(), 30); i++) {
                Integer date = null, description = null, amount = null, debit = null, credit = null;
                var row = rows.get(i);
                for (int c = 0; c < row.size(); c++) {
                    if (row.get(c).blank()) continue;
                    String h = BudgetLayout.normalize(row.get(c).text());
                    if (date == null && h.startsWith("fecha")) date = c;
                    else if (description == null && h.matches("(descripcion|concepto|detalle|movimiento|transaccion|comercio).*")) description = c;
                    else if (debit == null && h.matches("(debito|cargo|retiro|salida|egreso)s?.*")) debit = c;
                    else if (credit == null && h.matches("(credito|abono|deposito|entrada|ingreso)s?.*")) credit = c;
                    else if (amount == null && h.matches("(valor|monto|importe).*")) amount = c;
                }
                if (date != null && description != null && (amount != null || debit != null || credit != null)) return new Mapping(s, i, date, description, amount, amount != null ? null : debit, amount != null ? null : credit, false, null);
            }
        }
        return null;
    }

    private List<TableRow> table(Member m, List<List<SheetReader.Value>> rows, Mapping map) {
        if (map.amount() == null && map.debit() == null && map.credit() == null) throw ApiException.invalid("Elige la columna del valor, o las de débito y crédito");
        AccountRow account = map.accountId() == null ? null : accounts.get(m, map.accountId());
        if (account != null && account.type() == AccountType.LOAN) throw ApiException.invalid("Importa los movimientos en una cuenta o tarjeta");
        Map<String, UUID> categories = new HashMap<>();
        db.sql("SELECT system_code,id FROM category WHERE household_id=? AND system_code IS NOT NULL").param(m.householdId()).query((rs, i) -> categories.put(rs.getString(1), rs.getObject(2, UUID.class))).list();
        record Known(String importHash, LocalDate effectiveDate, BigDecimal amount) {}
        List<Known> existing = account == null ? List.of() : db.sql("SELECT import_hash,effective_date,amount FROM txn WHERE status='POSTED' AND parent_id IS NULL AND (from_account_id=? OR to_account_id=?)").params(account.id(), account.id()).query(Known.class).list();
        var hashes = existing.stream().map(Known::importHash).filter(java.util.Objects::nonNull).collect(Collectors.toSet());
        var manual = existing.stream().filter(k -> k.importHash() == null).map(k -> k.effectiveDate() + "|" + k.amount().stripTrailingZeros().toPlainString()).collect(Collectors.toSet());
        Map<String, Integer> repeated = new HashMap<>();
        List<TableRow> result = new ArrayList<>();
        for (int i = map.headerRow() + 1; i < rows.size(); i++) {
            var row = rows.get(i);
            if (row.stream().allMatch(SheetReader.Value::blank)) continue;
            LocalDate date = LocalFormat.date(text(row, map.date()));
            String description = text(row, map.description());
            BigDecimal amount = amount(row, map);
            if (amount != null && map.invert()) amount = amount.negate();
            String error = date == null ? "Fecha no reconocida" : amount == null ? "Valor no reconocido" : amount.signum() == 0 ? "El valor es cero" : amount.stripTrailingZeros().scale() > 2 ? "El valor tiene más de dos decimales" : date.isAfter(m.today()) ? "La fecha es futura"
                    : account != null && date.isBefore(account.openingDate()) ? "Es anterior al saldo inicial de la cuenta (" + account.openingDate() + ")" : null;
            if (error == null && account != null && account.type() == AccountType.CREDIT_CARD && amount.signum() > 0) error = "Es un abono a la tarjeta: regístralo como pago de deuda";
            if (description == null || description.isBlank()) description = "Sin descripción";
            if (description.length() > 200) description = description.substring(0, 200);
            if (error != null) { result.add(new TableRow(i + 1, date, description, amount, null, null, false, false, error, List.of(), null)); continue; }
            String base = map.accountId() + "|" + date + "|" + amount.stripTrailingZeros().toPlainString() + "|" + BudgetLayout.normalize(description);
            // Dos compras iguales el mismo día en el mismo extracto son legítimas: se distinguen por su orden.
            String hash = sha((base + "|" + repeated.merge(base, 1, Integer::sum)).getBytes(StandardCharsets.UTF_8));
            List<String> warnings = new ArrayList<>();
            boolean duplicate = hashes.contains(hash), internal = INTERNAL.matcher(BudgetLayout.normalize(description)).matches();
            if (duplicate) warnings.add("Ya se importó antes");
            else if (manual.contains(date + "|" + amount.abs().stripTrailingZeros().toPlainString())) { duplicate = true; warnings.add("Hay un movimiento con la misma fecha y valor"); }
            if (internal) warnings.add("Parece un traslado o pago de tarjeta. Si lo es, regístralo así para no contarlo como gasto o ingreso");
            boolean in = amount.signum() > 0;
            String code = in ? "OTHER_INCOME" : BudgetLayout.categoryFor(description);
            result.add(new TableRow(i + 1, date, description, amount, in ? "INCOME" : "EXPENSE", categories.get(code == null ? "OTHER_EXPENSE" : code), !duplicate && !internal, duplicate, null, warnings, hash));
        }
        return result;
    }

    private static String text(List<SheetReader.Value> row, Integer at) { return at == null || at >= row.size() ? null : row.get(at).text(); }

    private static BigDecimal number(List<SheetReader.Value> row, Integer at) {
        if (at == null || at >= row.size()) return null;
        return row.get(at).number() != null ? row.get(at).number() : LocalFormat.number(row.get(at).text());
    }

    private static BigDecimal amount(List<SheetReader.Value> row, Mapping map) {
        if (map.amount() != null) return number(row, map.amount());
        BigDecimal debit = number(row, map.debit()), credit = number(row, map.credit());
        if (debit == null && credit == null) return null;
        return (credit == null ? BigDecimal.ZERO : credit.abs()).subtract(debit == null ? BigDecimal.ZERO : debit.abs());
    }

    @Transactional
    Result confirmTable(Member m, UUID id, TableConfirm r) {
        Batch b = batch(m, id, true);
        if (!b.layout().equals("TABLE")) throw ApiException.invalid("Este archivo se importa como presupuesto");
        if (r.mapping().accountId() == null) throw ApiException.invalid("Elige la cuenta de los movimientos");
        accounts.lock(m, List.of(r.mapping().accountId()));
        var sheets = json.readValue(b.content(), Content.class).sheets();
        if (r.mapping().sheet() >= sheets.size()) throw ApiException.invalid("Esa hoja no existe");
        // Se vuelve a calcular con la cuenta bloqueada: el navegador solo decide qué filas entran y su categoría.
        var rows = table(m, sheets.get(r.mapping().sheet()).rows(), r.mapping()).stream().collect(Collectors.toMap(TableRow::row, x -> x, (x, y) -> x, java.util.TreeMap::new));
        var choices = r.rows().stream().collect(Collectors.toMap(RowChoice::row, c -> c, (x, y) -> { throw ApiException.invalid("Hay filas repetidas en la confirmación"); }));
        int done = 0;
        // Primero los ingresos de cada fecha, para no dejar en negativo una cuenta de efectivo por el orden del archivo.
        for (TableRow row : rows.values().stream().sorted(java.util.Comparator.comparing(TableRow::date, java.util.Comparator.nullsLast(java.util.Comparator.naturalOrder())).thenComparing(x -> x.amount() == null || x.amount().signum() < 0)).toList()) {
            RowChoice c = choices.get(row.row());
            if (c == null || !c.include()) continue;
            if (row.error() != null) throw ApiException.invalid("Fila " + row.row() + ": " + row.error());
            if (row.warnings().contains("Ya se importó antes")) throw ApiException.conflict("Fila " + row.row() + ": ya se importó antes");
            boolean in = row.kind().equals("INCOME");
            try {
                txns.create(m, new TxnService.Request(in ? TxnService.Type.INCOME : TxnService.Type.EXPENSE, in ? null : r.mapping().accountId(), in ? r.mapping().accountId() : null,
                        c.categoryId() != null ? c.categoryId() : row.categoryId(), row.amount().abs(), null, null, null, row.date(), row.date(), row.description(), null, null, null, 1, null,
                        false, null), null, row.hash()); // el extracto ya trae su propio cobro de 4x1000
            } catch (ApiException e) { throw new ApiException(e.status(), "Fila " + row.row() + ": " + e.getMessage()); }
            done++;
        }
        return finish(m, id, new Result(0, 0, done, 0, rows.size() - done, List.of()));
    }

    @Transactional
    Result confirmTemplate(Member m, UUID id, TemplateConfirm r) {
        Batch b = batch(m, id, true);
        if (!b.layout().equals("TEMPLATE")) throw ApiException.invalid("Este archivo no es una plantilla de FLUIA");
        var sheets = json.readValue(b.content(), Content.class).sheets();
        List<String> notes = new ArrayList<>();
        var n = templates.save(m, sheets, new java.util.HashSet<>(r.rows()), notes);
        java.util.function.ToIntFunction<Template> of = t -> n.getOrDefault(t, 0);
        if (of.applyAsInt(Template.RECURRING) > 0) notes.add("Para llevar los recurrentes al presupuesto, abre Presupuesto, elige Año y pulsa «Presupuestar mis recurrentes»");
        return finish(m, id, new Result(of.applyAsInt(Template.RECURRING), of.applyAsInt(Template.CARDS), of.applyAsInt(Template.MOVEMENTS), of.applyAsInt(Template.BUDGET), 0, notes,
                of.applyAsInt(Template.ACCOUNTS), of.applyAsInt(Template.LOANS), of.applyAsInt(Template.ASSETS), of.applyAsInt(Template.CATEGORIES)));
    }

    private Result finish(Member m, UUID id, Result result) {
        db.sql("UPDATE import_batch SET status='CONFIRMED',confirmed_at=now(),content='{}',result=?::jsonb WHERE id=?").params(json.writeValueAsString(result), id).update();
        audit.log(m, "IMPORT_CONFIRMED", "import", id);
        return result;
    }

    void cancel(Member m, UUID id) { db.sql("UPDATE import_batch SET status='CANCELLED',content='{}' WHERE id=?").param(batch(m, id, false).id()).update(); }

    @Scheduled(cron = "0 40 3 * * *")
    void purge() { db.sql("UPDATE import_batch SET status='CANCELLED',content='{}' WHERE status='PREVIEW' AND created_at < now() - interval '1 day'").update(); }

    static String sha(byte[] bytes) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)); }
        catch (java.security.NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
    }
}
