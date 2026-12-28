package com.fluia.ledger;

import com.fluia.shared.Access;
import com.fluia.shared.ApiException;
import com.fluia.shared.Audit;
import com.fluia.shared.Member;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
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

/** Tipos de crédito. La lista inicial es común; lo que un hogar edita o agrega queda solo en ese hogar. */
@RestController
@RequestMapping("/api/households/{hid}/loan-types")
class LoanTypeController {
    record Request(@NotBlank(message = "Escribe el nombre") @Size(max = 60) String name, @Size(max = 200) String description, boolean hidden) {}

    /** key: código de la lista inicial, o id si lo agregó el hogar. */
    record View(String key, boolean own, boolean edited, String name, String description, boolean hidden) {}

    private static final String LIST = """
            SELECT * FROM (
              SELECT c.code AS key, false own, t.id IS NOT NULL edited, coalesce(t.name,c.name) name, CASE WHEN t.id IS NULL THEN c.description ELSE t.description END description, coalesce(t.hidden,false) hidden
              FROM loan_type_catalog c LEFT JOIN loan_type t ON t.catalog_code=c.code AND t.household_id=:hid
              UNION ALL
              SELECT id::text,true,false,name,description,hidden FROM loan_type WHERE household_id=:hid AND catalog_code IS NULL) x
            ORDER BY key='OTHER', lower(name)""";

    private final Access access;
    private final JdbcClient db;
    private final Audit audit;

    LoanTypeController(Access access, JdbcClient db, Audit audit) { this.access = access; this.db = db; this.audit = audit; }

    @GetMapping public List<View> list(@PathVariable UUID hid) { access.view(hid); return all(hid); }

    @PostMapping @ResponseStatus(HttpStatus.CREATED) @Transactional
    public UUID create(@PathVariable UUID hid, @Valid @RequestBody Request r) {
        Member m = editor(hid);
        unique(hid, null, r.name());
        UUID id = db.sql("INSERT INTO loan_type (household_id,name,description,hidden) VALUES (?,?,?,?) RETURNING id")
                .params(hid, r.name().trim(), blank(r.description()), r.hidden()).query(UUID.class).single();
        audit.log(m, "LOAN_TYPE_CREATED", "loan_type", id);
        return id;
    }

    @PutMapping("/{key}") @Transactional
    public void update(@PathVariable UUID hid, @PathVariable String key, @Valid @RequestBody Request r) {
        Member m = editor(hid);
        View old = find(hid, key);
        unique(hid, key, r.name());
        UUID id = old.own()
                ? db.sql("UPDATE loan_type SET name=?,description=?,hidden=?,updated_at=now() WHERE id=?::uuid AND household_id=? RETURNING id")
                        .params(r.name().trim(), blank(r.description()), r.hidden(), key, hid).query(UUID.class).single()
                : db.sql("""
                        INSERT INTO loan_type (household_id,catalog_code,name,description,hidden) VALUES (?,?,?,?,?)
                        ON CONFLICT (household_id,catalog_code) DO UPDATE SET name=excluded.name,description=excluded.description,hidden=excluded.hidden,updated_at=now() RETURNING id""")
                        .params(hid, key, r.name().trim(), blank(r.description()), r.hidden()).query(UUID.class).single();
        audit.log(m, "LOAN_TYPE_UPDATED", "loan_type", id);
    }

    /** Vuelve a los datos de la lista inicial. */
    @PostMapping("/{key}/reset") @Transactional
    public void reset(@PathVariable UUID hid, @PathVariable String key) {
        Member m = editor(hid);
        if (find(hid, key).own()) throw ApiException.invalid("Este tipo lo agregaste tú: no tiene datos originales");
        unique(hid, key, db.sql("SELECT name FROM loan_type_catalog WHERE code=?").param(key).query(String.class).single());
        db.sql("DELETE FROM loan_type WHERE household_id=? AND catalog_code=? RETURNING id").params(hid, key).query(UUID.class).optional()
                .ifPresent(id -> audit.log(m, "LOAN_TYPE_RESET", "loan_type", id));
    }

    @DeleteMapping("/{key}") @Transactional
    public void delete(@PathVariable UUID hid, @PathVariable String key) {
        Member m = editor(hid);
        if (!find(hid, key).own()) throw ApiException.invalid("Los tipos de la lista inicial no se eliminan; puedes ocultarlos");
        UUID id = UUID.fromString(key);
        if (db.sql("SELECT EXISTS (SELECT 1 FROM loan_detail WHERE loan_type_id=?)").param(id).query(Boolean.class).single())
            throw ApiException.conflict("Hay créditos con este tipo. Cámbialos de tipo u oculta este");
        db.sql("DELETE FROM loan_type WHERE id=? AND household_id=?").params(id, hid).update();
        audit.log(m, "LOAN_TYPE_DELETED", "loan_type", id);
    }

    /** Bloquea el hogar para que dos cambios simultáneos no repitan un nombre. */
    private Member editor(UUID hid) {
        Member m = access.edit(hid);
        db.sql("SELECT id FROM household WHERE id=? FOR UPDATE").param(hid).query(UUID.class).single();
        return m;
    }

    private List<View> all(UUID hid) { return db.sql(LIST).param("hid", hid).query(View.class).list(); }

    private View find(UUID hid, String key) { return all(hid).stream().filter(v -> v.key().equals(key)).findFirst().orElseThrow(() -> ApiException.notFound("ese tipo de crédito")); }

    private void unique(UUID hid, String key, String name) {
        if (all(hid).stream().anyMatch(v -> !v.key().equals(key) && v.name().equalsIgnoreCase(name.trim()))) throw ApiException.conflict("Ya hay un tipo de crédito con ese nombre");
    }

    private static String blank(String s) { return s == null || s.isBlank() ? null : s.trim(); }
}
