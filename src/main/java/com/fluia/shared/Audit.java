package com.fluia.shared;

import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/** Registro de operaciones sensibles. No guarda montos ni descripciones. */
@Component
public class Audit {
    private final JdbcClient db;

    Audit(JdbcClient db) { this.db = db; }

    public void log(UUID householdId, UUID userId, String action, String entity, Object id) {
        db.sql("INSERT INTO audit_log (household_id,user_id,action,entity,entity_id) VALUES (?,?,?,?,?)")
                .params(householdId, userId, action, entity, id == null ? null : id.toString()).update();
    }

    public void log(Member m, String action, String entity, Object id) { log(m.householdId(), m.userId(), action, entity, id); }
}
