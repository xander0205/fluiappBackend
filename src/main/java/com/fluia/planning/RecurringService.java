package com.fluia.planning;

import com.fluia.engine.Money;
import com.fluia.engine.Recurrence;
import com.fluia.ledger.AccountRepository;
import com.fluia.ledger.AccountRow;
import com.fluia.ledger.AccountType;
import com.fluia.ledger.TxnService;
import com.fluia.shared.ApiException;
import com.fluia.shared.Dates;
import com.fluia.shared.Member;
import jakarta.validation.constraints.Digits;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.PositiveOrZero;
import jakarta.validation.constraints.Size;
import java.math.BigDecimal;
import java.sql.Types;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

@Service
public class RecurringService {
    public enum Kind { INCOME, EXPENSE, OBLIGATION }

    public record Request(@NotNull Kind kind, @NotBlank @Size(max = 120) String name, @NotNull @PositiveOrZero @Digits(integer = 15, fraction = 2) BigDecimal amount,
                          UUID categoryId, UUID accountId, UUID debtAccountId, @NotNull Recurrence.Frequency frequency, @NotNull LocalDate startDate, LocalDate endDate,
                          @Min(0) @Max(60) Integer reminderDays, boolean needsReview, boolean isPrivate, Boolean active, Boolean autoPost, LocalDate periodStart, LocalDate periodEnd) {}

    /** Se publica antes de registrar un pago de ese año. */
    record Paying(Member member, Item item, int year) {}
    /** Se publica antes de cambiar, desactivar o quitar un recurrente. */
    record Changing(Member member, Item before) {}

    public record Item(UUID id, UUID ownerId, Kind kind, String name, BigDecimal amount, UUID categoryId, String category, UUID accountId, String account, UUID debtAccountId,
                       String debtAccount, Recurrence.Frequency frequency, LocalDate startDate, LocalDate endDate, int reminderDays, boolean needsReview, boolean isPrivate, boolean active, LocalDate autoSince, LocalDate periodStart, LocalDate periodEnd) {
        /** Período que cubre la factura de ese vencimiento, o null si no se registró. */
        LocalDate[] billed(LocalDate due) {
            return periodStart == null ? null : Recurrence.period(periodStart, periodEnd, frequency, Recurrence.between(startDate, null, frequency, startDate, due).size() - 1);
        }
    }

    public record Due(UUID recurringId, Kind kind, String name, BigDecimal amount, LocalDate dueDate, boolean overdue, int reminderDays, UUID categoryId, UUID accountId, UUID debtAccountId, boolean needsReview, boolean autoPost, LocalDate periodStart, LocalDate periodEnd) {}

    public record Confirm(@NotNull UUID accountId, UUID debtAccountId, UUID categoryId, @NotNull @Positive @Digits(integer = 15, fraction = 2) BigDecimal amount, @NotNull LocalDate date,
                          @PositiveOrZero @Digits(integer = 15, fraction = 2) BigDecimal interest, @PositiveOrZero @Digits(integer = 15, fraction = 2) BigDecimal insurance,
                          @PositiveOrZero @Digits(integer = 15, fraction = 2) BigDecimal fees, @PositiveOrZero @Digits(integer = 15, fraction = 2) BigDecimal lateInterest) {}

    /** Cuánto tiempo sigue apareciendo un vencimiento sin resolver. */
    static final int OVERDUE_DAYS = 60;
    static final String AUTO_TAG = "automático";

    private static final String SELECT = """
            SELECT r.id,r.owner_id,r.kind,r.name,r.amount,r.category_id,c.name category,r.account_id,a.name account,r.debt_account_id,d.name debt_account,
              r.frequency,r.start_date,r.end_date,r.reminder_days,r.needs_review,r.is_private,r.active,r.auto_since,r.period_start,r.period_end
            FROM recurring r LEFT JOIN category c ON c.id=r.category_id LEFT JOIN account a ON a.id=r.account_id LEFT JOIN account d ON d.id=r.debt_account_id
            WHERE r.household_id=:h AND (NOT r.is_private OR r.owner_id=:uid) AND (a.id IS NULL OR NOT a.is_private OR a.owner_id=:uid)
              AND (d.id IS NULL OR NOT d.is_private OR d.owner_id=:uid)""";

    private static final Logger log = LoggerFactory.getLogger(RecurringService.class);
    private final JdbcClient db;
    private final AccountRepository accounts;
    private final TxnService txns;
    private final TransactionTemplate tx;
    private final ApplicationEventPublisher events;

    RecurringService(JdbcClient db, AccountRepository accounts, TxnService txns, TransactionTemplate tx, ApplicationEventPublisher events) { this.events = events; this.db = db; this.accounts = accounts; this.txns = txns; this.tx = tx; }

    public List<Item> list(Member m) { return db.sql(SELECT + " ORDER BY r.active DESC, r.kind, lower(r.name)").param("h", m.householdId()).param("uid", m.userId()).query(Item.class).list(); }

    Item get(Member m, UUID id) {
        return db.sql(SELECT + " AND r.id=:id").param("h", m.householdId()).param("uid", m.userId()).param("id", id).query(Item.class).optional().orElseThrow(() -> ApiException.notFound("ese recurrente"));
    }

    @Transactional
    public UUID create(Member m, Request r) {
        check(m, r);
        return bind(db.sql("""
                INSERT INTO recurring (household_id,owner_id,kind,name,amount,category_id,account_id,debt_account_id,frequency,start_date,end_date,reminder_days,needs_review,is_private,active,auto_since,period_start,period_end)
                VALUES (:h,:owner,:kind,:name,:amount,:cat,:acc,:debt,:freq,:start,:end,:remind,:review,:private,:active,:auto,:pstart,:pend) RETURNING id"""), m, r)
                .param("h", m.householdId()).param("owner", m.userId()).query(UUID.class).single();
    }

    @Transactional
    void update(Member m, UUID id, Request r) {
        Item before = get(m, id);
        check(m, r);
        events.publishEvent(new Changing(m, before));
        bind(db.sql("""
                UPDATE recurring SET kind=:kind,name=:name,amount=:amount,category_id=:cat,account_id=:acc,debt_account_id=:debt,frequency=:freq,start_date=:start,end_date=:end,
                  reminder_days=:remind,needs_review=:review,is_private=:private,active=:active,auto_since=:auto,period_start=:pstart,period_end=:pend WHERE id=:id"""), m, r).param("id", id).update();
    }

    /** Si ya tiene historial se desactiva; si no, se elimina. */
    @Transactional
    void remove(Member m, UUID id) {
        events.publishEvent(new Changing(m, get(m, id)));
        if (db.sql("SELECT count(*) FROM recurring_occurrence WHERE recurring_id=?").param(id).query(Integer.class).single() > 0) db.sql("UPDATE recurring SET active=false WHERE id=?").param(id).update();
        else db.sql("DELETE FROM recurring WHERE id=?").param(id).update();
    }

    private static JdbcClient.StatementSpec bind(JdbcClient.StatementSpec s, Member m, Request r) {
        return s.param("kind", r.kind().name()).param("name", r.name().trim()).param("amount", r.amount()).param("cat", r.categoryId(), Types.OTHER).param("acc", r.accountId(), Types.OTHER)
                .param("debt", r.debtAccountId(), Types.OTHER).param("freq", r.frequency().name()).param("start", r.startDate()).param("end", r.endDate(), Types.DATE)
                .param("pstart", r.periodStart(), Types.DATE).param("pend", r.periodEnd(), Types.DATE)
                .param("remind", r.reminderDays() == null ? 3 : r.reminderDays()).param("review", r.needsReview()).param("private", r.isPrivate()).param("active", !Boolean.FALSE.equals(r.active()))
                // Cada cambio reinicia la fecha: nunca se registran cobros anteriores sin que la persona los confirme.
                .param("auto", Boolean.TRUE.equals(r.autoPost()) ? m.today() : null, Types.DATE);
    }

    private void check(Member m, Request r) {
        if (Boolean.TRUE.equals(r.autoPost())) {
            if (r.kind() != Kind.EXPENSE || r.accountId() == null || accounts.get(m, r.accountId()).type() != AccountType.CREDIT_CARD) throw ApiException.invalid("Solo se registran solos los gastos que se cobran a una tarjeta de crédito");
            if (r.categoryId() == null || r.amount().signum() == 0 || r.needsReview()) throw ApiException.invalid("Para que se registre solo, elige la categoría y confirma el valor");
        }
        if (r.endDate() != null && r.endDate().isBefore(r.startDate())) throw ApiException.invalid("La fecha final es anterior a la inicial");
        if (r.periodStart() != null || r.periodEnd() != null) {
            if (r.kind() != Kind.EXPENSE) throw ApiException.invalid("Solo un gasto lleva período facturado");
            if (r.periodStart() == null || r.periodEnd() == null) throw ApiException.invalid("Escribe el inicio y el fin del período facturado, o deja ambos vacíos");
            if (r.periodEnd().isBefore(r.periodStart()) || r.periodEnd().isAfter(r.periodStart().plusDays(370))) throw ApiException.invalid("El período facturado debe terminar después de empezar y durar un año como máximo");
        }
        if (r.accountId() != null) {
            AccountRow a = accounts.get(m, r.accountId());
            if (r.kind() == Kind.INCOME && a.type().debt()) throw ApiException.invalid("Un ingreso se recibe en una cuenta de dinero");
        }
        if (r.debtAccountId() != null) {
            if (r.kind() != Kind.OBLIGATION) throw ApiException.invalid("Solo una obligación se vincula con una deuda");
            if (!accounts.get(m, r.debtAccountId()).type().debt()) throw ApiException.invalid("Vincula una tarjeta o un crédito");
        }
        if (r.categoryId() != null) {
            if (r.kind() == Kind.OBLIGATION) throw ApiException.invalid("El pago de una deuda no lleva categoría de gasto");
            String kind = db.sql("SELECT kind FROM category WHERE id=? AND household_id=?").params(r.categoryId(), m.householdId()).query(String.class).optional().orElseThrow(() -> ApiException.notFound("esa categoría"));
            if (!kind.equals(r.kind().name())) throw ApiException.invalid("La categoría no corresponde al tipo");
        }
    }

    /** Vencimientos sin resolver hasta la fecha, incluidos los atrasados recientes. */
    public List<Due> dues(Member m, LocalDate to) {
        record Done(UUID recurringId, LocalDate dueDate) {}
        LocalDate today = m.today();
        var done = new java.util.HashSet<>(db.sql("SELECT o.recurring_id,o.due_date FROM recurring_occurrence o JOIN recurring r ON r.id=o.recurring_id WHERE r.household_id=?").param(m.householdId()).query(Done.class).list());
        List<Due> result = new ArrayList<>();
        for (Item r : list(m)) if (r.active())
            for (LocalDate date : Recurrence.between(r.startDate(), r.endDate(), r.frequency(), today.minusDays(OVERDUE_DAYS), to))
                if (!done.contains(new Done(r.id(), date))) {
                    LocalDate[] billed = r.billed(date);
                    result.add(new Due(r.id(), r.kind(), r.name(), r.amount(), date, date.isBefore(today), r.reminderDays(), r.categoryId(), r.accountId(), r.debtAccountId(), r.needsReview(), r.autoSince() != null, billed == null ? null : billed[0], billed == null ? null : billed[1]));
                }
        result.sort(Comparator.comparing(Due::dueDate).thenComparing(Due::name));
        return result;
    }

    /** Registra el movimiento real. La llave (recurrente, fecha) impide confirmarlo dos veces. */
    @Transactional
    TxnService.Result confirm(Member m, UUID id, LocalDate due, Confirm c) {
        Item r = get(m, id);
        var result = settle(m, r, due, c, null);
        if (r.kind() == Kind.INCOME) return result;
        // Aviso inmediato si lo pagado en el mes supera lo presupuestado para este compromiso.
        LocalDate month = due.withDayOfMonth(1);
        var over = db.sql("""
                SELECT (SELECT coalesce(sum(t.amount),0) FROM recurring_occurrence o JOIN txn t ON t.id=o.txn_id WHERE o.recurring_id=b.recurring_id AND t.status='POSTED' AND o.due_date BETWEEN ? AND ?) - b.amount
                FROM recurring_budget b WHERE b.recurring_id=? AND b.month=?""").params(month, month.plusMonths(1).minusDays(1), id, month).query(BigDecimal.class).optional().orElse(BigDecimal.ZERO);
        if (over.signum() <= 0) return result;
        var warnings = new ArrayList<>(result.warnings());
        warnings.add("Pagaste " + Money.pesos(over) + " más de lo presupuestado para este mes");
        return new TxnService.Result(result.id(), result.gmf(), warnings);
    }

    private TxnService.Result settle(Member m, Item r, LocalDate due, Confirm c, List<String> tags) {
        events.publishEvent(new Paying(m, r, due.getYear()));
        reserve(r, due, "DONE");
        UUID category = c.categoryId() != null ? c.categoryId() : r.categoryId(), debt = c.debtAccountId() != null ? c.debtAccountId() : r.debtAccountId();
        if (r.kind() == Kind.OBLIGATION && debt == null) throw ApiException.invalid("Elige la tarjeta o el crédito que estás pagando");
        var type = switch (r.kind()) { case INCOME -> TxnService.Type.INCOME; case EXPENSE -> TxnService.Type.EXPENSE; case OBLIGATION -> TxnService.Type.DEBT_PAYMENT; };
        LocalDate[] billed = r.billed(due);
        String notes = billed == null ? null : "Factura del " + Dates.day(billed[0]) + " al " + Dates.day(billed[1]);
        var result = txns.create(m, new TxnService.Request(type, r.kind() == Kind.INCOME ? null : c.accountId(), r.kind() == Kind.INCOME ? c.accountId() : debt,
                r.kind() == Kind.OBLIGATION ? null : category, c.amount(), c.interest(), c.insurance(), c.fees(), c.date(), c.date(), r.name(), notes, tags,
                r.kind() == Kind.EXPENSE ? "FIXED" : null, 1, null, null, null, c.lateInterest(), null), null, null);
        db.sql("UPDATE recurring_occurrence SET txn_id=? WHERE recurring_id=? AND due_date=?").params(result.id(), r.id(), due).update();
        return result;
    }

    /** Al arrancar y cada hora: si el equipo estuvo apagado, se ponen al día los cobros de esas fechas. */
    @EventListener(ApplicationReadyEvent.class)
    @Scheduled(cron = "0 10 * * * *")
    public void postAllDue() {
        for (Member m : db.sql("""
                SELECT m.household_id,m.user_id,m.role,u.time_zone FROM household_member m JOIN app_user u ON u.id=m.user_id
                WHERE m.role<>'VIEWER' AND EXISTS (SELECT 1 FROM recurring r WHERE r.household_id=m.household_id AND r.owner_id=m.user_id AND r.active AND r.auto_since IS NOT NULL)""").query(Member.class).list())
            postDue(m);
    }

    /** Registra los cobros automáticos de esta persona que ya llegaron, cada uno en su propia transacción. */
    void postDue(Member m) {
        for (Item r : list(m)) {
            if (!r.active() || r.autoSince() == null || !r.ownerId().equals(m.userId())) continue;
            try {
                AccountRow card = accounts.get(m, r.accountId());
                if (card.archived()) continue;
                LocalDate from = r.autoSince().isBefore(card.openingDate()) ? card.openingDate() : r.autoSince();
                var done = new HashSet<>(db.sql("SELECT due_date FROM recurring_occurrence WHERE recurring_id=?").param(r.id()).query(LocalDate.class).list());
                for (LocalDate due : Recurrence.between(r.startDate(), r.endDate(), r.frequency(), from, m.today()))
                    if (!done.contains(due))
                        tx.executeWithoutResult(s -> settle(m, r, due, new Confirm(r.accountId(), null, null, r.amount(), due, null, null, null, null), List.of(AUTO_TAG)));
            } catch (RuntimeException e) { log.warn("Un cobro automático no se registró y sigue pendiente ({}): {}", r.id(), e.getMessage()); }
        }
    }

    public record Posted(UUID recurringId, LocalDate dueDate, String name, BigDecimal amount, String account) {}

    /** Cobros que FLUIA registró sola en la última semana, para avisarlos. */
    public List<Posted> recentlyPosted(Member m) {
        return db.sql("""
                SELECT o.recurring_id,o.due_date,t.description name,t.amount,a.name account FROM recurring_occurrence o JOIN recurring r ON r.id=o.recurring_id JOIN txn t ON t.id=o.txn_id JOIN account a ON a.id=t.from_account_id
                WHERE r.household_id=:h AND (NOT r.is_private OR r.owner_id=:uid) AND (NOT a.is_private OR a.owner_id=:uid) AND t.status='POSTED' AND :tag=ANY(t.tags) AND t.created_at>now()-interval '7 days'""")
                .param("h", m.householdId()).param("uid", m.userId()).param("tag", AUTO_TAG).query(Posted.class).list();
    }

    @Transactional
    void skip(Member m, UUID id, LocalDate due) { reserve(get(m, id), due, "SKIPPED"); }

    private void reserve(Item r, LocalDate due, String status) {
        if (Recurrence.between(r.startDate(), r.endDate(), r.frequency(), due, due).isEmpty()) throw ApiException.invalid("Esa fecha no corresponde a un vencimiento");
        if (db.sql("INSERT INTO recurring_occurrence (recurring_id,due_date,status) VALUES (?,?,?) ON CONFLICT DO NOTHING").params(r.id(), due, status).update() == 0)
            throw ApiException.conflict("Ese vencimiento ya estaba resuelto");
    }
}
