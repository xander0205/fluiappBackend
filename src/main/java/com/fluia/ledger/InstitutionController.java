package com.fluia.ledger;

import com.fluia.shared.Access;
import com.fluia.shared.ApiException;
import com.fluia.shared.Audit;
import com.fluia.shared.Member;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/** Entidades financieras. El catálogo es común; lo que un hogar edita o agrega queda solo en ese hogar. */
@RestController
@RequestMapping("/api/households/{hid}/institutions")
class InstitutionController {
    enum Kind { BANK, FINANCING_COMPANY, FINANCIAL_CORPORATION, COOPERATIVE, E_DEPOSIT, SPECIAL, OTHER }

    record Request(@NotBlank(message = "Escribe el nombre") @Size(max = 80) String name, @NotNull Kind kind, @Size(max = 200) String legalName,
                   @Pattern(regexp = "[0-9.\\- ]{0,20}", message = "Escribe solo números, puntos y guion") String taxId,
                   @Size(max = 200) @Pattern(regexp = "|(https?://)?([A-Za-z0-9-]+\\.)+[A-Za-z]{2,}(:\\d{1,5})?([/?#]\\S*)?", message = "Escribe una dirección web válida") String website,
                   @Pattern(regexp = "[0-9+()#*\\- ]{0,40}", message = "Escribe un teléfono válido") String phone, @Size(max = 500) String notes, boolean hidden) {}

    /** key: código del catálogo, o id si la agregó el hogar. */
    record View(String key, boolean own, boolean edited, Kind kind, String name, String legalName, String taxId, String website, String phone, String notes, boolean hidden) {}

    private static final String LIST = """
            SELECT c.code AS key, false own, i.id IS NOT NULL edited, coalesce(i.kind,c.kind) kind, coalesce(i.name,c.name) name,
              CASE WHEN i.id IS NULL THEN c.legal_name ELSE i.legal_name END legal_name, CASE WHEN i.id IS NULL THEN c.tax_id ELSE i.tax_id END tax_id,
              CASE WHEN i.id IS NULL THEN c.website ELSE i.website END website, i.phone, i.notes, coalesce(i.hidden,false) hidden
            FROM institution_catalog c LEFT JOIN institution i ON i.catalog_code=c.code AND i.household_id=:hid
            UNION ALL
            SELECT id::text,true,false,kind,name,legal_name,tax_id,website,phone,notes,hidden FROM institution WHERE household_id=:hid AND catalog_code IS NULL""";

    private final Access access;
    private final JdbcClient db;
    private final Audit audit;

    InstitutionController(Access access, JdbcClient db, Audit audit) { this.access = access; this.db = db; this.audit = audit; }

    @GetMapping public List<View> list(@PathVariable UUID hid) { access.view(hid); return all(hid); }

    @PostMapping @ResponseStatus(HttpStatus.CREATED) @Transactional
    public UUID create(@PathVariable UUID hid, @Valid @RequestBody Request r) {
        Member m = editor(hid);
        unique(hid, null, r.name());
        UUID id = db.sql("INSERT INTO institution (household_id,kind,name,legal_name,tax_id,website,phone,notes,hidden) VALUES (?,?,?,?,?,?,?,?,?) RETURNING id")
                .params(hid, r.kind().name(), r.name().trim(), blank(r.legalName()), blank(r.taxId()), web(r.website()), blank(r.phone()), blank(r.notes()), r.hidden()).query(UUID.class).single();
        audit.log(m, "INSTITUTION_CREATED", "institution", id);
        return id;
    }

    @PutMapping("/{key}") @Transactional
    public void update(@PathVariable UUID hid, @PathVariable String key, @Valid @RequestBody Request r) {
        Member m = editor(hid);
        View old = find(hid, key);
        unique(hid, key, r.name());
        UUID id = old.own()
                ? db.sql("UPDATE institution SET kind=?,name=?,legal_name=?,tax_id=?,website=?,phone=?,notes=?,hidden=?,updated_at=now() WHERE id=?::uuid AND household_id=? RETURNING id")
                        .params(r.kind().name(), r.name().trim(), blank(r.legalName()), blank(r.taxId()), web(r.website()), blank(r.phone()), blank(r.notes()), r.hidden(), key, hid).query(UUID.class).single()
                : db.sql("""
                        INSERT INTO institution (household_id,catalog_code,kind,name,legal_name,tax_id,website,phone,notes,hidden) VALUES (?,?,?,?,?,?,?,?,?,?)
                        ON CONFLICT (household_id,catalog_code) DO UPDATE SET kind=excluded.kind,name=excluded.name,legal_name=excluded.legal_name,tax_id=excluded.tax_id,
                          website=excluded.website,phone=excluded.phone,notes=excluded.notes,hidden=excluded.hidden,updated_at=now() RETURNING id""")
                        .params(hid, key, r.kind().name(), r.name().trim(), blank(r.legalName()), blank(r.taxId()), web(r.website()), blank(r.phone()), blank(r.notes()), r.hidden()).query(UUID.class).single();
        rename(hid, old.name(), r.name().trim());
        audit.log(m, "INSTITUTION_UPDATED", "institution", id);
    }

    /** Vuelve a los datos del catálogo. */
    @PostMapping("/{key}/reset") @Transactional
    public void reset(@PathVariable UUID hid, @PathVariable String key) {
        Member m = editor(hid);
        View old = find(hid, key);
        if (old.own()) throw ApiException.invalid("Esta entidad la agregaste tú: no tiene datos originales");
        String original = db.sql("SELECT name FROM institution_catalog WHERE code=?").param(key).query(String.class).single();
        unique(hid, key, original);
        var id = db.sql("DELETE FROM institution WHERE household_id=? AND catalog_code=? RETURNING id").params(hid, key).query(UUID.class).optional();
        if (id.isEmpty()) return;
        rename(hid, old.name(), original);
        audit.log(m, "INSTITUTION_RESET", "institution", id.get());
    }

    /** Las cuentas conservan el nombre escrito. */
    @DeleteMapping("/{key}") @Transactional
    public void delete(@PathVariable UUID hid, @PathVariable String key) {
        Member m = editor(hid);
        if (!find(hid, key).own()) throw ApiException.invalid("Las entidades del catálogo no se eliminan; puedes ocultarlas");
        db.sql("DELETE FROM institution WHERE id=?::uuid AND household_id=?").params(key, hid).update();
        audit.log(m, "INSTITUTION_DELETED", "institution", UUID.fromString(key));
    }

    /** Bloquea el hogar para que dos cambios simultáneos no repitan un nombre. */
    private Member editor(UUID hid) {
        Member m = access.edit(hid);
        db.sql("SELECT id FROM household WHERE id=? FOR UPDATE").param(hid).query(UUID.class).single();
        return m;
    }

    private List<View> all(UUID hid) { return db.sql("SELECT * FROM (" + LIST + ") x ORDER BY lower(name)").param("hid", hid).query(View.class).list(); }

    private View find(UUID hid, String key) { return all(hid).stream().filter(v -> v.key().equals(key)).findFirst().orElseThrow(() -> ApiException.notFound("esa entidad")); }

    private void unique(UUID hid, String key, String name) {
        if (all(hid).stream().anyMatch(v -> !v.key().equals(key) && v.name().equalsIgnoreCase(name.trim()))) throw ApiException.conflict("Ya hay una entidad con ese nombre");
    }

    /** Las cuentas guardan el nombre: si cambia, deben seguir juntas para reconocer traslados dentro de la misma entidad. */
    private void rename(UUID hid, String from, String to) {
        if (!from.equals(to)) db.sql("UPDATE account SET institution=? WHERE household_id=? AND lower(institution)=lower(?)").params(to, hid, from).update();
    }

    private static String blank(String s) { return s == null || s.isBlank() ? null : s.trim(); }

    private static String web(String s) { String w = blank(s); return w == null || w.matches("(?i)https?://.*") ? w : "https://" + w; }
}
