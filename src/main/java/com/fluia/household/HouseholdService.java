package com.fluia.household;

import com.fluia.shared.ApiException;
import com.fluia.shared.Audit;
import com.fluia.shared.FluiaProperties;
import com.fluia.shared.Member;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class HouseholdService {
    /** código|nombre; las subcategorías se crean desde la aplicación. */
    private static final List<String> EXPENSES = List.of("HOUSING|Vivienda", "UTILITIES|Servicios públicos y telecomunicaciones",
            "FOOD|Alimentación", "TRANSPORT|Transporte y vehículo", "HEALTH|Salud", "EDUCATION|Educación", "FAMILY|Familia",
            "INSURANCE|Seguros", "SUBSCRIPTIONS|Suscripciones", "LEISURE|Ocio y viajes", "CLOTHING|Ropa y cuidado personal",
            "FINANCIAL_COST|Intereses y costos financieros", "GMF|4x1000", "TAXES|Impuestos y retenciones", "OTHER_EXPENSE|Otros gastos");
    private static final List<String> INCOMES = List.of("SALARY|Salario", "FEES|Honorarios", "BUSINESS|Negocio", "RETURNS|Rendimientos",
            "OTHER_INCOME|Otros ingresos");

    private final JdbcClient db;
    private final FluiaProperties props;
    private final Audit audit;

    HouseholdService(JdbcClient db, FluiaProperties props, Audit audit) { this.db = db; this.props = props; this.audit = audit; }

    @Transactional
    public UUID create(UUID userId, String name) {
        UUID id = db.sql("INSERT INTO household (name,created_by) VALUES (?,?) RETURNING id").params(name.trim(), userId).query(UUID.class).single();
        db.sql("INSERT INTO household_member (household_id,user_id,role) VALUES (?,?,'OWNER')").params(id, userId).update();
        db.sql("INSERT INTO subscription (household_id,plan_code) VALUES (?,?)").params(id, props.defaultPlan()).update();
        seed(id, "EXPENSE", EXPENSES);
        seed(id, "INCOME", INCOMES);
        audit.log(id, userId, "HOUSEHOLD_CREATED", "household", id);
        return id;
    }

    private void seed(UUID household, String kind, List<String> items) {
        for (String item : items) {
            String[] parts = item.split("\\|");
            db.sql("INSERT INTO category (household_id,kind,system_code,name) VALUES (?,?,?,?)").params(household, kind, parts[0], parts[1]).update();
        }
    }

    /** Bloquea la suscripción para que dos invitaciones simultáneas no superen el cupo del plan. */
    void requireMemberSlot(UUID household) {
        int max = db.sql("SELECT p.max_members FROM subscription s JOIN plan p ON p.code=s.plan_code WHERE s.household_id=? FOR UPDATE OF s")
                .param(household).query(Integer.class).single();
        int used = db.sql("SELECT count(*) FROM household_member WHERE household_id=?").param(household).query(Integer.class).single();
        if (used >= max) throw ApiException.conflict("El plan del hogar no admite más integrantes");
    }

    @Transactional
    public void accept(UUID inviteId, UUID userId) {
        record Invite(UUID householdId, String role) {}
        Invite invite = db.sql("""
                UPDATE household_invite i SET status='ACCEPTED' FROM app_user u
                WHERE i.id=? AND u.id=? AND lower(u.email)=lower(i.email) AND i.status='PENDING' AND i.expires_at>now()
                RETURNING i.household_id, i.role""").params(inviteId, userId).query(Invite.class).optional()
                .orElseThrow(() -> ApiException.notFound("una invitación vigente para tu correo"));
        requireMemberSlot(invite.householdId());
        db.sql("INSERT INTO household_member (household_id,user_id,role) VALUES (?,?,?)").params(invite.householdId(), userId, invite.role()).update();
        audit.log(invite.householdId(), userId, "MEMBER_JOINED", "user", userId);
    }

    @Transactional
    public void changeRole(Member actor, UUID target, Member.Role role) {
        Member.Role current = roleOf(actor.householdId(), target);
        if (role == Member.Role.OWNER || current == Member.Role.OWNER) throw ApiException.invalid("El rol del propietario no se cambia desde aquí");
        if (current == Member.Role.ADMIN && actor.role() != Member.Role.OWNER) throw ApiException.forbidden("Solo el propietario cambia a un administrador");
        db.sql("UPDATE household_member SET role=? WHERE household_id=? AND user_id=?").params(role.name(), actor.householdId(), target).update();
        audit.log(actor, "ROLE_CHANGED", "user", target);
    }

    @Transactional
    public void remove(Member actor, UUID target) {
        Member.Role current = roleOf(actor.householdId(), target);
        boolean self = actor.userId().equals(target);
        if (current == Member.Role.OWNER) throw ApiException.invalid("El propietario no puede salir del hogar");
        if (!self && (actor.role().compareTo(Member.Role.ADMIN) < 0 || actor.role().compareTo(current) <= 0))
            throw ApiException.forbidden("Tu rol no permite retirar a esta persona");
        db.sql("DELETE FROM household_member WHERE household_id=? AND user_id=?").params(actor.householdId(), target).update();
        audit.log(actor, "MEMBER_REMOVED", "user", target);
    }

    private Member.Role roleOf(UUID household, UUID user) {
        return db.sql("SELECT role FROM household_member WHERE household_id=? AND user_id=? FOR UPDATE").params(household, user)
                .query(String.class).optional().map(Member.Role::valueOf).orElseThrow(() -> ApiException.notFound("a esa persona en el hogar"));
    }
}
