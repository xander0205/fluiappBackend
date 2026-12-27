package com.fluia.shared;

import com.fluia.shared.Member.Role;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;

/** Punto único de autorización por hogar. Quien no pertenece recibe 404 para no revelar que el hogar existe. */
@Component
public class Access {
    private final JdbcClient db;

    Access(JdbcClient db) { this.db = db; }

    public UUID userId() { return (UUID) SecurityContextHolder.getContext().getAuthentication().getPrincipal(); }

    public Member view(UUID householdId) { return require(householdId, Role.VIEWER); }
    public Member edit(UUID householdId) { return require(householdId, Role.MEMBER); }
    public Member admin(UUID householdId) { return require(householdId, Role.ADMIN); }
    public Member owner(UUID householdId) { return require(householdId, Role.OWNER); }

    private Member require(UUID householdId, Role minimum) {
        Member member = db.sql("""
                SELECT m.household_id, m.user_id, m.role, u.time_zone FROM household_member m
                JOIN app_user u ON u.id = m.user_id WHERE m.household_id = ? AND m.user_id = ?""")
                .params(householdId, userId()).query(Member.class).optional()
                .orElseThrow(() -> ApiException.notFound("ese hogar"));
        if (member.role().compareTo(minimum) < 0) throw ApiException.forbidden("Tu rol en este hogar no permite esta acción");
        return member;
    }

    public void requireMember(UUID householdId, UUID userId) {
        if (db.sql("SELECT 1 FROM household_member WHERE household_id=? AND user_id=?").params(householdId, userId)
                .query(Integer.class).optional().isEmpty())
            throw ApiException.invalid("Esa persona no pertenece al hogar");
    }
}
