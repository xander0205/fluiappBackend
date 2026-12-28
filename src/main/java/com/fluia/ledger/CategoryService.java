package com.fluia.ledger;

import com.fluia.shared.ApiException;
import com.fluia.shared.Audit;
import com.fluia.shared.Member;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Categorías en dos niveles: principales y subcategorías. El código del sistema no cambia aunque se renombren. */
@Service
public class CategoryService {
    public record Request(@NotBlank(message = "Escribe el nombre") @Size(max = 60) String name, @NotNull @Pattern(regexp = "INCOME|EXPENSE") String kind, UUID parentId) {}
    public record Change(@NotBlank(message = "Escribe el nombre") @Size(max = 60) String name, UUID parentId, boolean archived) {}
    public record Category(UUID id, UUID parentId, String kind, String name, String systemCode, boolean archived) {}

    /** FLUIA las usa por su cuenta al registrar pagos de deuda, el 4x1000 y las importaciones. */
    private static final Set<String> ALWAYS = Set.of("FINANCIAL_COST", "GMF", "OTHER_EXPENSE", "OTHER_INCOME");

    private final JdbcClient db;
    private final Audit audit;

    CategoryService(JdbcClient db, Audit audit) { this.db = db; this.audit = audit; }

    public List<Category> list(UUID hid) {
        return db.sql("SELECT id,parent_id,kind,name,system_code,archived FROM category WHERE household_id=? ORDER BY kind DESC, lower(name)").param(hid).query(Category.class).list();
    }

    @Transactional
    public UUID create(Member m, Request r) {
        lock(m);
        parent(m, null, r.kind(), r.parentId());
        try {
            UUID id = db.sql("INSERT INTO category (household_id,kind,name,parent_id) VALUES (?,?,?,?::uuid) RETURNING id").params(m.householdId(), r.kind(), r.name().trim(), text(r.parentId())).query(UUID.class).single();
            archive(m, id, false);
            audit.log(m, "CATEGORY_CREATED", "category", id);
            return id;
        } catch (DuplicateKeyException e) { throw repeated(); }
    }

    @Transactional
    void update(Member m, UUID id, Change r) {
        lock(m);
        Category c = get(m, id);
        parent(m, id, c.kind(), r.parentId());
        if (r.parentId() != null && !r.parentId().equals(c.parentId()) && list(m.householdId()).stream().anyMatch(x -> id.equals(x.parentId())))
            throw ApiException.invalid("«" + c.name() + "» tiene subcategorías. Muévelas antes de ponerla dentro de otra");
        try { db.sql("UPDATE category SET name=?,parent_id=?::uuid WHERE id=?").params(r.name().trim(), text(r.parentId()), id).update(); }
        catch (DuplicateKeyException e) { throw repeated(); }
        archive(m, id, r.archived());
        audit.log(m, "CATEGORY_UPDATED", "category", id);
    }

    /** Ocultar una principal oculta sus subcategorías; mostrar una subcategoría muestra su principal. */
    @Transactional
    void archive(Member m, UUID id, boolean archived) {
        lock(m);
        Category c = get(m, id);
        if (archived) {
            var fixed = list(m.householdId()).stream().filter(x -> (x.id().equals(id) || id.equals(x.parentId())) && x.systemCode() != null && ALWAYS.contains(x.systemCode())).findFirst();
            if (fixed.isPresent()) throw ApiException.invalid("FLUIA usa «" + fixed.get().name() + "» para registros automáticos y no se puede ocultar");
            db.sql("UPDATE category SET archived=true WHERE id=? OR parent_id=?").params(id, id).update();
        } else db.sql("UPDATE category SET archived=false WHERE id=? OR id=?::uuid").params(id, text(c.parentId())).update();
    }

    @Transactional
    void delete(Member m, UUID id) {
        lock(m);
        Category c = get(m, id);
        if (c.systemCode() != null) throw ApiException.invalid("Las categorías iniciales no se eliminan. Puedes ocultarla");
        if (db.sql("SELECT EXISTS (SELECT 1 FROM category WHERE parent_id=:id) OR EXISTS (SELECT 1 FROM txn WHERE category_id=:id) OR EXISTS (SELECT 1 FROM budget WHERE category_id=:id) OR EXISTS (SELECT 1 FROM recurring WHERE category_id=:id)")
                .param("id", id).query(Boolean.class).single()) throw ApiException.conflict("«" + c.name() + "» ya se usa. Ocúltala para conservar tu historial");
        db.sql("DELETE FROM category WHERE id=?").param(id).update();
        audit.log(m, "CATEGORY_DELETED", "category", id);
    }

    /** Un cambio a la vez por hogar: evita que dos personas armen un tercer nivel. */
    private void lock(Member m) { db.sql("SELECT id FROM household WHERE id=? FOR UPDATE").param(m.householdId()).query(UUID.class).single(); }

    private Category get(Member m, UUID id) { return list(m.householdId()).stream().filter(c -> c.id().equals(id)).findFirst().orElseThrow(() -> ApiException.notFound("esa categoría")); }

    private void parent(Member m, UUID id, String kind, UUID parentId) {
        if (parentId == null) return;
        Category parent = get(m, parentId);
        if (parent.parentId() != null || !parent.kind().equals(kind) || parentId.equals(id)) throw ApiException.invalid("La categoría principal no es válida");
    }

    private static String text(UUID id) { return id == null ? null : id.toString(); }
    private static ApiException repeated() { return ApiException.conflict("Ya tienes una categoría con ese nombre en ese lugar"); }
}
