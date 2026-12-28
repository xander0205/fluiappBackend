package com.fluia.ledger;

import com.fluia.engine.Amortization;
import com.fluia.shared.Access;
import com.fluia.shared.ApiException;
import com.fluia.shared.Member;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Digits;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.io.IOException;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;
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
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

@RestController
@RequestMapping("/api/households/{hid}")
class LedgerController {
    record Archive(boolean archived) {}
    record Reconcile(@NotNull LocalDate date, @NotNull @Digits(integer = 15, fraction = 2) BigDecimal statementBalance, boolean adjust) {}
    record ReconcileResult(BigDecimal difference, boolean reconciled) {}
    record AttachmentView(UUID id, String fileName, String contentType, int size) {}

    private final Access access;
    private final AccountService accounts;
    private final AccountRepository accountRepository;
    private final TxnService txns;
    private final TxnQuery query;
    private final JdbcClient db;

    LedgerController(Access access, AccountService accounts, AccountRepository accountRepository, TxnService txns, TxnQuery query, JdbcClient db) {
        this.access = access; this.accounts = accounts; this.accountRepository = accountRepository; this.txns = txns; this.query = query; this.db = db;
    }

    @GetMapping("/accounts") List<AccountService.View> accounts(@PathVariable UUID hid) { return accounts.list(access.view(hid)); }
    @GetMapping("/accounts/{id}") AccountService.View account(@PathVariable UUID hid, @PathVariable UUID id) { return accounts.get(access.view(hid), id); }
    @PostMapping("/accounts") @ResponseStatus(HttpStatus.CREATED) UUID create(@PathVariable UUID hid, @Valid @RequestBody AccountService.Request r) { return accounts.create(access.edit(hid), r); }
    @PutMapping("/accounts/{id}") void update(@PathVariable UUID hid, @PathVariable UUID id, @Valid @RequestBody AccountService.Request r) { accounts.update(access.edit(hid), id, r); }
    @PostMapping("/accounts/{id}/archive") void archive(@PathVariable UUID hid, @PathVariable UUID id, @RequestBody Archive r) { accounts.archive(access.edit(hid), id, r.archived()); }
    @GetMapping("/accounts/{id}/schedule") Amortization.Plan schedule(@PathVariable UUID hid, @PathVariable UUID id) { return accounts.schedule(access.view(hid), id); }
    /** Compara un pago del extracto con la tasa. No guarda nada. */
    @PostMapping("/accounts/loan-check") AccountService.SampleResult loanCheck(@PathVariable UUID hid, @Valid @RequestBody AccountService.PaymentSample r) { access.view(hid); return AccountService.explain(r); }

    @PostMapping("/accounts/{id}/reconcile") ReconcileResult reconcile(@PathVariable UUID hid, @PathVariable UUID id, @Valid @RequestBody Reconcile r) {
        BigDecimal difference = txns.reconcile(access.edit(hid), id, r.date(), r.statementBalance(), r.adjust());
        return new ReconcileResult(difference, r.adjust() || difference.signum() == 0);
    }

    @GetMapping("/transactions") TxnQuery.Page list(@PathVariable UUID hid, @RequestParam(required = false) LocalDate from, @RequestParam(required = false) LocalDate to,
            @RequestParam(required = false) UUID accountId, @RequestParam(required = false) UUID categoryId, @RequestParam(required = false) TxnService.Type type,
            @RequestParam(required = false) String q, @RequestParam(defaultValue = "0") int page, @RequestParam(defaultValue = "50") int size) {
        return query.page(access.view(hid), new TxnQuery.Filter(from, to, accountId, categoryId, type, q), Math.max(0, page), Math.clamp(size, 1, 200));
    }

    @PostMapping("/transactions") @ResponseStatus(HttpStatus.CREATED)
    TxnService.Result create(@PathVariable UUID hid, @Valid @RequestBody TxnService.Request r, @RequestHeader(name = "Idempotency-Key", required = false) @Size(max = 80) String key) {
        return txns.create(access.edit(hid), r, key, null);
    }

    @PutMapping("/transactions/{id}") TxnService.Result replace(@PathVariable UUID hid, @PathVariable UUID id, @Valid @RequestBody TxnService.Request r) { return txns.replace(access.edit(hid), id, r); }
    @DeleteMapping("/transactions/{id}") void cancel(@PathVariable UUID hid, @PathVariable UUID id) { txns.cancel(access.edit(hid), id); }

    @PostMapping("/transactions/{id}/unreconcile") void unreconcile(@PathVariable UUID hid, @PathVariable UUID id) {
        Member m = access.edit(hid);
        query.get(m, id);
        db.sql("UPDATE txn SET reconciled=false WHERE id=? OR parent_id=?").params(id, id).update();
    }

    @GetMapping("/transactions/{id}/attachments") List<AttachmentView> attachments(@PathVariable UUID hid, @PathVariable UUID id) {
        query.get(access.view(hid), id);
        return db.sql("SELECT id,file_name,content_type,octet_length(content) size FROM attachment WHERE txn_id=? ORDER BY created_at").param(id).query(AttachmentView.class).list();
    }

    @PostMapping("/transactions/{id}/attachments") @ResponseStatus(HttpStatus.CREATED)
    UUID attach(@PathVariable UUID hid, @PathVariable UUID id, @RequestParam MultipartFile file) throws IOException {
        query.get(access.edit(hid), id);
        byte[] bytes = file.getBytes();
        String type = detect(bytes);
        if (type == null) throw ApiException.invalid("Adjunta un PDF, JPG o PNG");
        String name = file.getOriginalFilename() == null ? "soporte" : file.getOriginalFilename().replaceAll("[\\\\/\\p{Cntrl}]", "_");
        return db.sql("INSERT INTO attachment (household_id,txn_id,file_name,content_type,content) VALUES (?,?,?,?,?) RETURNING id")
                .params(hid, id, name.length() > 120 ? name.substring(name.length() - 120) : name, type, bytes).query(UUID.class).single();
    }

    @GetMapping("/transactions/{id}/attachments/{aid}") ResponseEntity<byte[]> download(@PathVariable UUID hid, @PathVariable UUID id, @PathVariable UUID aid) {
        query.get(access.view(hid), id);
        return db.sql("SELECT file_name,content_type,content FROM attachment WHERE id=? AND txn_id=?").params(aid, id).query((rs, i) -> ResponseEntity.ok()
                .contentType(MediaType.parseMediaType(rs.getString(2))).header("X-Content-Type-Options", "nosniff")
                .header(HttpHeaders.CONTENT_DISPOSITION, attachment(rs.getString(1))).body(rs.getBytes(3))).optional().orElseThrow(() -> ApiException.notFound("ese soporte"));
    }

    @DeleteMapping("/transactions/{id}/attachments/{aid}") void detach(@PathVariable UUID hid, @PathVariable UUID id, @PathVariable UUID aid) {
        query.get(access.edit(hid), id);
        db.sql("DELETE FROM attachment WHERE id=? AND txn_id=?").params(aid, id).update();
    }

    private static String attachment(String name) { return ContentDisposition.attachment().filename(name, java.nio.charset.StandardCharsets.UTF_8).build().toString(); }

    /** El tipo se decide por el contenido, no por el nombre ni por lo que declare el navegador. */
    private static String detect(byte[] b) {
        if (b.length > 4 && b[0] == '%' && b[1] == 'P' && b[2] == 'D' && b[3] == 'F') return "application/pdf";
        if (b.length > 3 && (b[0] & 0xff) == 0xff && (b[1] & 0xff) == 0xd8 && (b[2] & 0xff) == 0xff) return "image/jpeg";
        if (b.length > 8 && (b[0] & 0xff) == 0x89 && b[1] == 'P' && b[2] == 'N' && b[3] == 'G') return "image/png";
        return null;
    }
}
