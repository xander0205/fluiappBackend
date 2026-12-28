package com.fluia.household;

import com.fluia.shared.Access;
import com.fluia.shared.ApiException;
import com.fluia.shared.Audit;
import com.fluia.shared.Member;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Digits;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.OffsetDateTime;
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

@RestController
@RequestMapping("/api")
class HouseholdController {
    record Name(@NotBlank @Size(max = 80) String name) {}
    record Plan(String code, String name, int maxMembers, int maxAccounts) {}
    record Household(UUID id, String name, String role, String planCode, String planName, int maxMembers, int maxAccounts, String features) {}
    record Person(UUID userId, String fullName, String email, String role) {}
    record InviteRequest(@NotBlank @Email @Size(max = 254) String email, @NotNull @Pattern(regexp = "ADMIN|MEMBER|VIEWER") String role) {}
    record Invite(UUID id, String email, String role, String householdName, OffsetDateTime expiresAt) {}
    record RoleRequest(@NotNull Member.Role role) {}
    record SettlementRequest(@NotNull UUID fromUserId, @NotNull UUID toUserId, @NotNull @Positive @Digits(integer = 15, fraction = 2) BigDecimal amount,
                             @NotNull LocalDate settledOn) {}
    /** positivo: le deben; negativo: debe. */
    record Balance(UUID userId, String fullName, BigDecimal paid, BigDecimal share, BigDecimal settled, BigDecimal balance) {}
    record AuditEntry(OffsetDateTime createdAt, String fullName, String action, String entity) {}

    private final JdbcClient db;
    private final Access access;
    private final HouseholdService service;
    private final Audit audit;

    HouseholdController(JdbcClient db, Access access, HouseholdService service, Audit audit) {
        this.db = db; this.access = access; this.service = service; this.audit = audit;
    }

    @GetMapping("/households") List<Household> list() {
        return db.sql("""
                SELECT h.id,h.name,m.role,p.code plan_code,p.name plan_name,p.max_members,p.max_accounts,p.features
                FROM household_member m JOIN household h ON h.id=m.household_id JOIN subscription s ON s.household_id=h.id
                JOIN plan p ON p.code=s.plan_code WHERE m.user_id=? ORDER BY m.joined_at""").param(access.userId()).query(Household.class).list();
    }

    @GetMapping("/plans") List<Plan> plans() { return db.sql("SELECT code,name,max_members,max_accounts FROM plan ORDER BY max_members,max_accounts").query(Plan.class).list(); }

    @PostMapping("/households") @ResponseStatus(HttpStatus.CREATED) UUID create(@Valid @RequestBody Name r) { return service.create(access.userId(), r.name()); }

    @PutMapping("/households/{hid}") void rename(@PathVariable UUID hid, @Valid @RequestBody Name r) {
        access.admin(hid);
        db.sql("UPDATE household SET name=? WHERE id=?").params(r.name().trim(), hid).update();
    }

    @GetMapping("/households/{hid}/members") List<Person> members(@PathVariable UUID hid) {
        access.view(hid);
        return db.sql("SELECT u.id user_id,u.full_name,u.email,m.role FROM household_member m JOIN app_user u ON u.id=m.user_id WHERE m.household_id=? ORDER BY m.joined_at")
                .param(hid).query(Person.class).list();
    }

    @PutMapping("/households/{hid}/members/{uid}") void role(@PathVariable UUID hid, @PathVariable UUID uid, @Valid @RequestBody RoleRequest r) {
        service.changeRole(access.admin(hid), uid, r.role());
    }

    @DeleteMapping("/households/{hid}/members/{uid}") void remove(@PathVariable UUID hid, @PathVariable UUID uid) { service.remove(access.view(hid), uid); }

    @GetMapping("/households/{hid}/invites") List<Invite> invites(@PathVariable UUID hid) {
        access.admin(hid);
        return db.sql("SELECT i.id,i.email,i.role,h.name household_name,i.expires_at FROM household_invite i JOIN household h ON h.id=i.household_id WHERE i.household_id=? AND i.status='PENDING' AND i.expires_at>now()")
                .param(hid).query(Invite.class).list();
    }

    @PostMapping("/households/{hid}/invites") @ResponseStatus(HttpStatus.CREATED) @Transactional
    public UUID invite(@PathVariable UUID hid, @Valid @RequestBody InviteRequest r) {
        Member m = access.admin(hid);
        service.requireMemberSlot(hid);
        if (db.sql("SELECT 1 FROM household_member m JOIN app_user u ON u.id=m.user_id WHERE m.household_id=? AND lower(u.email)=lower(?)")
                .params(hid, r.email().trim()).query(Integer.class).optional().isPresent()) throw ApiException.conflict("Esa persona ya pertenece al hogar");
        db.sql("UPDATE household_invite SET status='REVOKED' WHERE household_id=? AND lower(email)=lower(?) AND status='PENDING'").params(hid, r.email().trim()).update();
        UUID id = db.sql("INSERT INTO household_invite (household_id,email,role,invited_by,expires_at) VALUES (?,?,?,?,now() + interval '14 days') RETURNING id")
                .params(hid, r.email().trim().toLowerCase(), r.role(), m.userId()).query(UUID.class).single();
        audit.log(m, "MEMBER_INVITED", "invite", id);
        return id;
    }

    @DeleteMapping("/households/{hid}/invites/{id}") void revoke(@PathVariable UUID hid, @PathVariable UUID id) {
        access.admin(hid);
        db.sql("UPDATE household_invite SET status='REVOKED' WHERE id=? AND household_id=? AND status='PENDING'").params(id, hid).update();
    }

    /** Invitaciones dirigidas al correo de quien inició sesión. */
    @GetMapping("/invites") List<Invite> myInvites() {
        return db.sql("""
                SELECT i.id,i.email,i.role,h.name household_name,i.expires_at FROM household_invite i JOIN household h ON h.id=i.household_id
                JOIN app_user u ON lower(u.email)=lower(i.email) WHERE u.id=? AND i.status='PENDING' AND i.expires_at>now()""")
                .param(access.userId()).query(Invite.class).list();
    }

    @PostMapping("/invites/{id}/accept") void accept(@PathVariable UUID id) { service.accept(id, access.userId()); }

    @PostMapping("/invites/{id}/decline") void decline(@PathVariable UUID id) {
        db.sql("UPDATE household_invite i SET status='DECLINED' FROM app_user u WHERE i.id=? AND u.id=? AND lower(u.email)=lower(i.email) AND i.status='PENDING'")
                .params(id, access.userId()).update();
    }

    @GetMapping("/households/{hid}/shared-balance") List<Balance> shared(@PathVariable UUID hid) {
        access.view(hid);
        return db.sql("""
                WITH people AS (
                  SELECT user_id FROM household_member WHERE household_id=:h
                  UNION SELECT s.user_id FROM expense_share s JOIN txn t ON t.id=s.txn_id WHERE t.household_id=:h
                  UNION SELECT from_user_id FROM settlement WHERE household_id=:h UNION SELECT to_user_id FROM settlement WHERE household_id=:h),
                shared AS (SELECT t.id,t.responsible_id,t.amount FROM txn t
                  WHERE t.household_id=:h AND t.status='POSTED' AND EXISTS (SELECT 1 FROM expense_share s WHERE s.txn_id=t.id)),
                x AS (SELECT p.user_id,
                  coalesce((SELECT sum(amount) FROM shared WHERE responsible_id=p.user_id),0) paid,
                  coalesce((SELECT sum(s.amount) FROM expense_share s JOIN shared t ON t.id=s.txn_id WHERE s.user_id=p.user_id),0) share,
                  coalesce((SELECT sum(amount) FROM settlement WHERE household_id=:h AND from_user_id=p.user_id),0)
                  - coalesce((SELECT sum(amount) FROM settlement WHERE household_id=:h AND to_user_id=p.user_id),0) settled FROM people p)
                SELECT x.user_id,u.full_name,x.paid,x.share,x.settled,x.paid-x.share+x.settled balance
                FROM x JOIN app_user u ON u.id=x.user_id ORDER BY u.full_name""").param("h", hid).query(Balance.class).list();
    }

    @PostMapping("/households/{hid}/settlements") @ResponseStatus(HttpStatus.CREATED) void settle(@PathVariable UUID hid, @Valid @RequestBody SettlementRequest r) {
        Member m = access.edit(hid);
        access.requireMember(hid, r.fromUserId());
        access.requireMember(hid, r.toUserId());
        if (r.fromUserId().equals(r.toUserId())) throw ApiException.invalid("Elige dos personas distintas");
        if (r.settledOn().isAfter(m.today())) throw ApiException.invalid("La fecha no puede ser futura");
        db.sql("INSERT INTO settlement (household_id,from_user_id,to_user_id,amount,settled_on) VALUES (?,?,?,?,?)")
                .params(hid, r.fromUserId(), r.toUserId(), r.amount(), r.settledOn()).update();
    }

    @GetMapping("/households/{hid}/audit") List<AuditEntry> audit(@PathVariable UUID hid) {
        access.admin(hid);
        return db.sql("SELECT a.created_at,u.full_name,a.action,a.entity FROM audit_log a LEFT JOIN app_user u ON u.id=a.user_id WHERE a.household_id=? ORDER BY a.id DESC LIMIT 100")
                .param(hid).query(AuditEntry.class).list();
    }
}
