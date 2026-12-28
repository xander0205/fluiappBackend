package com.fluia.transfer;

import com.fluia.ledger.AccountRepository;
import com.fluia.ledger.AccountRow;
import com.fluia.ledger.AccountService;
import com.fluia.ledger.AccountType;
import com.fluia.ledger.TxnQuery;
import com.fluia.shared.Access;
import com.fluia.shared.ApiException;
import com.fluia.shared.Audit;
import com.fluia.shared.Member;
import jakarta.validation.Valid;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.apache.commons.csv.CSVFormat;
import org.apache.poi.xssf.streaming.SXSSFWorkbook;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

@RestController
@RequestMapping("/api/households/{hid}")
class TransferController {
    private final Access access;
    private final ImportService imports;
    private final TxnQuery txns;
    private final AccountRepository accounts;
    private final JdbcClient db;
    private final Audit audit;
    private final TemplateImport templates;

    TransferController(Access access, ImportService imports, TxnQuery txns, AccountRepository accounts, JdbcClient db, Audit audit, TemplateImport templates) {
        this.templates = templates;
        this.access = access; this.imports = imports; this.txns = txns; this.accounts = accounts; this.db = db; this.audit = audit;
    }

    @PostMapping("/imports") @ResponseStatus(HttpStatus.CREATED) ImportService.Preview upload(@PathVariable UUID hid, @RequestParam MultipartFile file) throws IOException { return imports.upload(access.edit(hid), file.getOriginalFilename(), file.getBytes()); }
    @PostMapping("/imports/{id}/preview") ImportService.Preview preview(@PathVariable UUID hid, @PathVariable UUID id, @Valid @RequestBody ImportService.Mapping r) { return imports.preview(access.edit(hid), id, r); }
    @PostMapping("/imports/{id}/confirm-budget") ImportService.Result budget(@PathVariable UUID hid, @PathVariable UUID id, @Valid @RequestBody ImportService.BudgetConfirm r) { return imports.confirmBudget(access.edit(hid), id, r); }
    @PostMapping("/imports/{id}/confirm-table") ImportService.Result table(@PathVariable UUID hid, @PathVariable UUID id, @Valid @RequestBody ImportService.TableConfirm r) { return imports.confirmTable(access.edit(hid), id, r); }
    @PostMapping("/imports/{id}/confirm-template") ImportService.Result template(@PathVariable UUID hid, @PathVariable UUID id, @Valid @RequestBody ImportService.TemplateConfirm r) { return imports.confirmTemplate(access.edit(hid), id, r); }
    @GetMapping("/templates/{slug}") ResponseEntity<byte[]> template(@PathVariable UUID hid, @PathVariable String slug, @RequestParam(defaultValue = "false") boolean samples) throws IOException {
        byte[] file = templates.file(access.view(hid), slug, samples);
        return ResponseEntity.ok().contentType(MediaType.parseMediaType("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"))
                .header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.attachment().filename("plantilla-" + slug + (samples ? "-ejemplo" : "") + ".xlsx").build().toString()).body(file);
    }
    @DeleteMapping("/imports/{id}") void cancel(@PathVariable UUID hid, @PathVariable UUID id) { imports.cancel(access.edit(hid), id); }

    @GetMapping("/export/{what}") ResponseEntity<byte[]> export(@PathVariable UUID hid, @PathVariable String what, @RequestParam(defaultValue = "xlsx") String format, @RequestParam LocalDate from, @RequestParam LocalDate to) throws IOException {
        Member m = access.view(hid);
        List<List<Object>> rows = switch (what) {
            case "movimientos" -> movements(m, from, to);
            case "presupuestos" -> budgets(m, from, to);
            case "obligaciones" -> obligations(m);
            default -> throw ApiException.notFound("ese reporte");
        };
        boolean csv = format.equals("csv");
        audit.log(m, "DATA_EXPORTED", what, null);
        return ResponseEntity.ok().contentType(MediaType.parseMediaType(csv ? "text/csv;charset=UTF-8" : "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"))
                .header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.attachment().filename("fluia-" + what + "-" + m.today() + (csv ? ".csv" : ".xlsx")).build().toString()).body(csv ? csv(rows) : xlsx(what, rows));
    }

    private List<List<Object>> movements(Member m, LocalDate from, LocalDate to) {
        List<List<Object>> rows = new ArrayList<>();
        rows.add(List.of("Fecha", "Tipo", "Descripción", "Categoría", "Origen", "Destino", "Valor", "Intereses", "De ellos, mora", "Seguros", "Cargos", "Responsable", "Etiquetas"));
        for (var t : txns.all(m, new TxnQuery.Filter(from, to, null, null, null, null)))
            rows.add(java.util.Arrays.asList(t.effectiveDate(), t.extraPayment() ? "Abono extra a crédito" : label(t.type().name()), t.description(), t.category(), t.fromAccount(), t.toAccount(), t.amount(), t.interest(), t.lateInterest(), t.insurance(), t.fees(), t.responsible(), t.tags()));
        return rows;
    }

    private static String label(String type) {
        return switch (type) { case "INCOME" -> "Ingreso"; case "EXPENSE" -> "Gasto"; case "TRANSFER" -> "Transferencia"; case "DEBT_PAYMENT" -> "Pago de deuda"; default -> "Ajuste"; };
    }

    private List<List<Object>> budgets(Member m, LocalDate from, LocalDate to) {
        List<List<Object>> rows = new ArrayList<>();
        rows.add(List.of("Mes", "Categoría", "Integrante", "Presupuesto"));
        db.sql("SELECT b.month,c.name,u.full_name,b.amount FROM budget b JOIN category c ON c.id=b.category_id LEFT JOIN app_user u ON u.id=b.user_id WHERE b.household_id=? AND b.month BETWEEN ? AND ? ORDER BY 1,2")
                .params(m.householdId(), YearMonth.from(from).atDay(1), to).query((rs, i) -> rows.add(java.util.Arrays.asList(rs.getObject(1, LocalDate.class).toString().substring(0, 7), rs.getString(2), rs.getString(3), rs.getBigDecimal(4)))).list();
        return rows;
    }

    private List<List<Object>> obligations(Member m) {
        List<List<Object>> rows = new ArrayList<>();
        rows.add(List.of("Obligación", "Tipo", "Entidad", "Deuda", "Cupo", "Tasa EA %", "Próximo pago"));
        for (AccountRow a : accounts.active(m)) if (a.type().debt()) {
            var v = AccountService.view(a, m.today());
            rows.add(java.util.Arrays.asList(a.name(), a.type() == AccountType.LOAN ? "Crédito" : "Tarjeta", a.institution(), a.debt(), a.creditLimit(), v.loan() != null ? v.loan().effectiveAnnualRate() : a.annualRate(), AccountService.nextDue(a, m.today())));
        }
        return rows;
    }

    private static byte[] csv(List<List<Object>> rows) throws IOException {
        StringBuilder out = new StringBuilder("\uFEFF");
        try (var printer = CSVFormat.EXCEL.builder().setDelimiter(';').get().print(out)) {
            for (var row : rows) printer.printRecord(row.stream().map(v -> v instanceof BigDecimal n ? n.toPlainString().replace('.', ',') : v instanceof String s ? safe(s) : v).toList());
        }
        return out.toString().getBytes(StandardCharsets.UTF_8);
    }

    /** Evita que un texto se ejecute como fórmula al abrir el CSV en Excel. */
    static String safe(String s) { return !s.isEmpty() && "=+-@\t\r".indexOf(s.charAt(0)) >= 0 ? "'" + s : s; }

    private static byte[] xlsx(String name, List<List<Object>> rows) throws IOException {
        try (var book = new SXSSFWorkbook(200); var out = new ByteArrayOutputStream()) {
            var sheet = book.createSheet(name);
            var money = book.createCellStyle();
            money.setDataFormat(book.createDataFormat().getFormat("#,##0.00"));
            var date = book.createCellStyle();
            date.setDataFormat(book.createDataFormat().getFormat("yyyy-mm-dd"));
            for (int i = 0; i < rows.size(); i++) {
                var row = sheet.createRow(i);
                for (int c = 0; c < rows.get(i).size(); c++) switch (rows.get(i).get(c)) {
                    case null -> { }
                    case BigDecimal n -> { var cell = row.createCell(c); cell.setCellValue(n.doubleValue()); cell.setCellStyle(money); }
                    case LocalDate d -> { var cell = row.createCell(c); cell.setCellValue(d); cell.setCellStyle(date); }
                    case Object o -> row.createCell(c).setCellValue(o.toString());
                }
            }
            for (int c = 0; c < rows.getFirst().size(); c++) sheet.setColumnWidth(c, 20 * 256);
            sheet.createFreezePane(0, 1);
            book.write(out);
            return out.toByteArray();
        }
    }
}
