package com.fluia.insight;

import com.fluia.engine.Money;
import com.fluia.ledger.AccountRepository;
import com.fluia.ledger.AccountRow;
import com.fluia.ledger.AccountService;
import com.fluia.ledger.AccountType;
import com.fluia.planning.PlanningAlerts;
import com.fluia.planning.RecurringService;
import com.fluia.shared.Member;
import com.fluia.shared.Dates;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

/** Alertas internas. dedupe_key evita repetir el mismo aviso; cada canal nuevo implementa Channel. */
@Service
public class NotificationService {
    public record Alert(String kind, String severity, String title, String body, String key) {}

    /** Punto de extensión para correo u otros canales. */
    public interface Channel { void deliver(Member member, Alert alert); }

    private static final Logger log = LoggerFactory.getLogger(NotificationService.class);
    private final JdbcClient db;
    private final RecurringService recurring;
    private final AccountRepository accounts;
    private final InsightService insight;
    private final PlanningAlerts planning;
    private final List<Channel> channels;

    NotificationService(JdbcClient db, RecurringService recurring, AccountRepository accounts, InsightService insight, PlanningAlerts planning, List<Channel> channels) {
        this.db = db; this.recurring = recurring; this.accounts = accounts; this.insight = insight; this.planning = planning; this.channels = channels;
    }

    void refresh(Member m) {
        LocalDate today = m.today();
        for (var d : recurring.dues(m, today.plusDays(60))) {
            if (d.dueDate().isAfter(today.plusDays(d.reminderDays())) || d.autoPost() && !d.overdue()) continue;
            boolean income = d.kind() == RecurringService.Kind.INCOME;
            send(m, new Alert("DUE", d.overdue() && !income ? "DANGER" : "INFO", d.name() + (d.overdue() ? (income ? " sin confirmar" : " está vencido") : income ? " está por llegar" : " vence pronto"),
                    "Fecha: " + d.dueDate() + ". Valor: " + money(d.amount()) + ".", "due:" + d.recurringId() + ":" + d.dueDate() + ":" + d.overdue()));
        }
        for (var p : recurring.recentlyPosted(m))
            send(m, new Alert("AUTO_CHARGE", "INFO", "Se registró " + p.name(), money(p.amount()) + " con " + p.account() + " el " + Dates.day(p.dueDate()) + ". Si no te lo cobraron, anula el movimiento.", "auto:" + p.recurringId() + ":" + p.dueDate()));
        for (AccountRow a : accounts.active(m)) {
            LocalDate cut = a.missingCut(today);
            if (cut != null) send(m, new Alert("STATEMENT", "INFO", "Ya cerró el período de " + a.name(), "Corte del " + Dates.day(cut) + ". Registra el valor del extracto para saber cuánto pagar.", "statement:" + a.id() + ":" + cut));
            LocalDate due = a.type().debt() && a.debt().signum() > 0 ? AccountService.nextDue(a, today) : null;
            if (due != null && !due.isAfter(today.plusDays(5)))
                send(m, new Alert("DEBT_DUE", due.isBefore(today) ? "DANGER" : "WARNING", "Pago de " + a.name(), (due.isBefore(today) ? "Venció el " : "Vence el ") + Dates.day(due) + ".", "debt:" + a.id() + ":" + due + ":" + due.isBefore(today)));
            if (a.type() == AccountType.CREDIT_CARD && a.creditLimit().signum() > 0 && a.debt().compareTo(a.creditLimit().multiply(new BigDecimal("0.8"))) >= 0)
                send(m, new Alert("CARD_USE", "WARNING", a.name() + " usa más del 80 % del cupo", "Deuda actual: " + money(a.debt()) + ".", "use:" + a.id() + ":" + today.withDayOfMonth(1)));
            if (!a.type().debt() && a.available().signum() < 0)
                send(m, new Alert("LOW_BALANCE", "DANGER", a.name() + " no tiene saldo disponible", "Disponible: " + money(a.available()) + ".", "low:" + a.id() + ":" + today));
        }
        var deficit = insight.outlook(m).firstDeficit();
        if (deficit != null) send(m, new Alert("LIQUIDITY", "DANGER", "Posible falta de liquidez", "Desde el " + deficit.from() + " podrían faltarte hasta " + money(deficit.lowest().negate()) + ".", "liquidity:" + deficit.from()));
        for (var a : planning.alerts(m)) send(m, new Alert(a.kind(), a.severity(), a.title(), a.body(), a.key()));
    }

    private void send(Member m, Alert a) {
        int inserted = db.sql("INSERT INTO notification (household_id,user_id,kind,severity,title,body,dedupe_key) VALUES (?,?,?,?,?,?,?) ON CONFLICT DO NOTHING")
                .params(m.householdId(), m.userId(), a.kind(), a.severity(), a.title(), a.body(), m.householdId() + ":" + a.key()).update();
        if (inserted > 0) channels.forEach(c -> c.deliver(m, a));
    }

    private static String money(BigDecimal v) { return Money.pesos(v); }

    @Scheduled(cron = "0 5 11 * * *")
    void daily() {
        for (Member m : db.sql("SELECT m.household_id,m.user_id,m.role,u.time_zone FROM household_member m JOIN app_user u ON u.id=m.user_id").query(Member.class).list())
            try { refresh(m); } catch (RuntimeException e) { log.error("No se generaron las alertas de un integrante", e); }
        db.sql("DELETE FROM notification WHERE read_at < now() - interval '180 days'").update();
    }
}
