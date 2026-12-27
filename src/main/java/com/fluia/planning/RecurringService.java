package com.fluia.planning;

import com.fluia.engine.Recurrence;
import com.fluia.ledger.AccountRepository;
import com.fluia.ledger.AccountRow;
import com.fluia.ledger.TxnService;
import com.fluia.shared.ApiException;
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
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class RecurringService {
    public enum Kind { INCOME, EXPENSE, OBLIGATION }

    public record Request(@NotNull Kind kind, @NotBlank @Size(max = 120) String name, @NotNull @PositiveOrZero @Digits(integer = 15, fraction = 2) BigDecimal amount,
                          UUID categoryId, UUID accountId, UUID debtAccountId, @NotNull Recurrence.Frequency frequency, @NotNull LocalDate startDate, LocalDate endDate,
                          @Min(0) @Max(60) Integer reminderDays, boolean needsReview, boolean isPrivate, Boolean active) {}

    public record Item(UUID id, UUID ownerId, Kind kind, String name, BigDecimal amount, UUID categoryId, String category, UUID accountId, String account, UUID debtAccountId,
                       String debtAccount, Recurrence.Frequency frequency, LocalDate startDate, LocalDate endDate, int reminderDays, boolean needsReview, boolean isPrivate, boolean active) {}

    public record Due(UUID recurringId, Kind kind, String name, BigDecimal amount, LocalDate dueDate, boolean overdue, int reminderDays, UUID categoryId, UUID accountId, UUID debtAccountId, boolean needsReview) {}

    public record Confirm(@NotNull UUID accountId, UUID debtAccountId, UUID categoryId, @NotNull @Positive @Digits(integer = 15, fraction = 2) BigDecimal amount, @NotNull LocalDate date,
                          @PositiveOrZero @Digits(integer = 15, fraction = 2) BigDecimal interest, @PositiveOrZero @Digits(integer = 15, fraction = 2) BigDecimal insurance,
                          @PositiveOrZero @Digits(integer = 15, fraction = 2) BigDecimal fees) {}

    /** Cuánto tiempo sigue apareciendo un vencimiento sin resolver. */
    static final int OVERDUE_DAYS = 60;

    private static final String SELECT = """
            SELECT r.id,r.owner_id,r.kind,r.name,r.amount,r.category_id,c.name category,r.account_id,a.name account,r.debt_account_id,d.name debt_account,
              r.frequency,r.start_date,r.end_date,r.reminder_days,r.needs_review,r.is_private,r.active
            FROM recurring r LEFT JOIN category c ON c.id=r.category_id LEFT JOIN account a ON a.id=r.account_id LEFT JOIN account d ON d.id=r.debt_account_id
            WHERE r.household_id=:h AND (NOT r.is_private OR r.owner_id=:uid) AND (a.id IS NULL OR NOT a.is_private OR a.owner_id=:uid)
              AND (d.id IS NULL OR NOT d.is_private OR d.owner_id=:uid)""";

    private final JdbcClient db;
    private final AccountRepository accounts;
    private final TxnService txns;

    RecurringService(JdbcClient db, AccountRepository accounts, TxnService txns) { this.db = db; this.accounts = accounts; this.txns = txns; }

    public List<Item> list(Member m) { return db.sql(SELECT + " ORDER BY r.active DESC, r.kind, lower(r.name)").param("h", m.householdId()).param("uid", m.userId()).query(Item.class).list(); }

    Item get(Member m, UUID id) {
        return db.sql(SELECT + " AND r.id=:id").param("h", m.householdId()).param("uid", m.userId()).param("id", id).query(Item.class).optional().orElseThrow(() -> ApiException.notFound("ese recurrente"));
    }

    @Transactional
    public UUID create(Member m, Request r) {
        check(m, r);
        return bind(db.sql("""
                INSERT INTO recurring (household_id,owner_id,kind,name,amount,category_id,account_id,debt_account_id,frequency,start_date,end_date,reminder_days,needs_review,is_private,active)
                VALUES (:h,:owner,:kind,:name,:amount,:cat,:acc,:debt,:freq,:start,:end,:remind,:review,:private,:active) RETURNING id"""), r)
                .param("h", m.householdId()).param("owner", m.userId()).query(UUID.class).single();
    }

    @Transactional
    void update(Member m, UUID id, Request r) {
        get(m, id);
        check(m, r);
        bind(db.sql("""
                UPDATE recurring SET kind=:kind,name=:name,amount=:amount,category_id=:cat,account_id=:acc,debt_account_id=:debt,frequency=:freq,start_date=:start,end_date=:end,
                  reminder_days=:remind,needs_review=:review,is_private=:private,active=:active WHERE id=:id"""), r).param("id", id).update();
    }

    /** Si ya tiene historial se desactiva; si no, se elimina. */
    @Transactional
    void remove(Member m, UUID id) {
        get(m, id);
        if (db.sql("SELECT count(*) FROM recurring_occurrence WHERE recurring_id=?").param(id).query(Integer.class).single() > 0) db.sql("UPDATE recurring SET active=false WHERE id=?").param(id).update();
        else db.sql("DELETE FROM recurring WHERE id=?").param(id).update();
    }

    private static JdbcClient.StatementSpec bind(JdbcClient.StatementSpec s, Request r) {
        return s.param("kind", r.kind().name()).param("name", r.name().trim()).param("amount", r.amount()).param("cat", r.categoryId(), Types.OTHER).param("acc", r.accountId(), Types.OTHER)
                .param("debt", r.debtAccountId(), Types.OTHER).param("freq", r.frequency().name()).param("start", r.startDate()).param("end", r.endDate(), Types.DATE)
                .param("remind", r.reminderDays() == null ? 3 : r.reminderDays()).param("review", r.needsReview()).param("private", r.isPrivate()).param("active", !Boolean.FALSE.equals(r.active()));
    }

    private void check(Member m, Request r) {
        if (r.endDate() != null && r.endDate().isBefore(r.startDate())) throw ApiException.invalid("La fecha final es anterior a la inicial");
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
                if (!done.contains(new Done(r.id(), date)))
                    result.add(new Due(r.id(), r.kind(), r.name(), r.amount(), date, date.isBefore(today), r.reminderDays(), r.categoryId(), r.accountId(), r.debtAccountId(), r.needsReview()));
        result.sort(Comparator.comparing(Due::dueDate).thenComparing(Due::name));
        return result;
    }

    /** Registra el movimiento real. La llave (recurrente, fecha) impide confirmarlo dos veces. */
    @Transactional
    TxnService.Result confirm(Member m, UUID id, LocalDate due, Confirm c) {
        Item r = get(m, id);
        reserve(r, due, "DONE");
        UUID category = c.categoryId() != null ? c.categoryId() : r.categoryId(), debt = c.debtAccountId() != null ? c.debtAccountId() : r.debtAccountId();
        if (r.kind() == Kind.OBLIGATION && debt == null) throw ApiException.invalid("Elige la tarjeta o el crédito que estás pagando");
        var type = switch (r.kind()) { case INCOME -> TxnService.Type.INCOME; case EXPENSE -> TxnService.Type.EXPENSE; case OBLIGATION -> TxnService.Type.DEBT_PAYMENT; };
        var result = txns.create(m, new TxnService.Request(type, r.kind() == Kind.INCOME ? null : c.accountId(), r.kind() == Kind.INCOME ? c.accountId() : debt,
                r.kind() == Kind.OBLIGATION ? null : category, c.amount(), c.interest(), c.insurance(), c.fees(), c.date(), c.date(), r.name(), null, null,
                r.kind() == Kind.EXPENSE ? "FIXED" : null, 1, null, null, null), null, null);
        db.sql("UPDATE recurring_occurrence SET txn_id=? WHERE recurring_id=? AND due_date=?").params(result.id(), id, due).update();
        return result;
    }

    @Transactional
    void skip(Member m, UUID id, LocalDate due) { reserve(get(m, id), due, "SKIPPED"); }

    private void reserve(Item r, LocalDate due, String status) {
        if (Recurrence.between(r.startDate(), r.endDate(), r.frequency(), due, due).isEmpty()) throw ApiException.invalid("Esa fecha no corresponde a un vencimiento");
        if (db.sql("INSERT INTO recurring_occurrence (recurring_id,due_date,status) VALUES (?,?,?) ON CONFLICT DO NOTHING").params(r.id(), due, status).update() == 0)
            throw ApiException.conflict("Ese vencimiento ya estaba resuelto");
    }
}
