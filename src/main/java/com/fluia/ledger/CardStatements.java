package com.fluia.ledger;

import com.fluia.engine.CardPurchase;
import com.fluia.shared.ApiException;
import com.fluia.shared.Audit;
import com.fluia.shared.Member;
import jakarta.validation.constraints.Digits;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.PositiveOrZero;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Extractos de tarjeta: período facturado, fecha límite y valor por pagar. No cambian la deuda ni crean gastos. */
@Service
public class CardStatements {
    /** periodStart: si falta, es el día siguiente al corte anterior. */
    public record Request(@NotNull LocalDate cutDate, LocalDate periodStart, @NotNull LocalDate dueDate,
                          @NotNull @PositiveOrZero @Digits(integer = 15, fraction = 2) BigDecimal total,
                          @PositiveOrZero @Digits(integer = 15, fraction = 2) BigDecimal minimum) {}

    public enum Status { PENDING, MINIMUM, OVERDUE, PARTIAL, PAID }

    /** charges: compras registradas en FLUIA dentro del período, para comparar con el extracto. */
    public record View(LocalDate cutDate, LocalDate periodStart, LocalDate dueDate, BigDecimal total, BigDecimal minimum, BigDecimal paid, BigDecimal pending, BigDecimal charges, Status status) {}

    private record Row(LocalDate cutDate, LocalDate periodStart, LocalDate dueDate, BigDecimal total, BigDecimal minimum, LocalDate nextCut, BigDecimal paid, BigDecimal charges) {}

    private final JdbcClient db;
    private final AccountRepository accounts;
    private final Audit audit;

    CardStatements(JdbcClient db, AccountRepository accounts, Audit audit) { this.db = db; this.accounts = accounts; this.audit = audit; }

    public AccountRow card(Member m, UUID id) {
        AccountRow a = accounts.get(m, id);
        if (a.type() != AccountType.CREDIT_CARD) throw ApiException.invalid("Solo las tarjetas de crédito tienen extracto");
        return a;
    }

    public List<View> list(Member m, UUID id) {
        card(m, id);
        return db.sql("""
                SELECT s.*,
                  coalesce((SELECT sum(t.amount) FROM txn t WHERE t.to_account_id=:id AND t.status='POSTED' AND t.type='DEBT_PAYMENT'
                     AND t.effective_date>s.cut_date AND (s.next_cut IS NULL OR t.effective_date<=s.next_cut)),0) paid,
                  coalesce((SELECT sum(t.amount) FROM txn t WHERE t.from_account_id=:id AND t.status='POSTED' AND t.type='EXPENSE'
                     AND t.effective_date BETWEEN s.period_start AND s.cut_date),0) charges
                FROM (SELECT cut_date,period_start,due_date,total,minimum,lead(cut_date) OVER (ORDER BY cut_date) next_cut FROM card_statement WHERE account_id=:id) s
                ORDER BY s.cut_date DESC""").param("id", id).query(Row.class).list().stream().map(r -> {
            BigDecimal pending = r.total().subtract(r.paid()).max(BigDecimal.ZERO);
            // Lo que no se pagó de un extracto anterior ya viene sumado en el siguiente.
            Status status = pending.signum() == 0 ? Status.PAID : r.nextCut() != null ? Status.PARTIAL
                    : r.minimum() != null && r.paid().compareTo(r.minimum()) >= 0 ? Status.MINIMUM : r.dueDate().isBefore(m.today()) ? Status.OVERDUE : Status.PENDING;
            return new View(r.cutDate(), r.periodStart(), r.dueDate(), r.total(), r.minimum(), r.paid(), pending, r.charges(), status);
        }).toList();
    }

    /** Guardar otra vez el mismo corte lo corrige. */
    @Transactional
    public void save(Member m, UUID id, Request r) {
        accounts.lock(m, List.of(id));
        AccountRow a = card(m, id);
        if (r.cutDate().isAfter(m.today())) throw ApiException.invalid("El corte todavía no ha pasado. Registra el extracto cuando llegue");
        if (!r.dueDate().isAfter(r.cutDate()) || r.dueDate().isAfter(r.cutDate().plusDays(60))) throw ApiException.invalid("La fecha límite de pago debe estar entre 1 y 60 días después del corte");
        if (r.minimum() != null && r.minimum().compareTo(r.total()) > 0) throw ApiException.invalid("El pago mínimo no puede superar el pago total");
        int cutDay = a.cutDay() == null ? r.cutDate().getDayOfMonth() : a.cutDay();
        LocalDate start = r.periodStart() != null ? r.periodStart() : CardPurchase.previousDay(r.cutDate().minusDays(15), cutDay).plusDays(1);
        if (start.isAfter(r.cutDate()) || start.isBefore(r.cutDate().minusDays(70))) throw ApiException.invalid("El período debe empezar antes del corte y durar 70 días como máximo");
        if (db.sql("SELECT count(*) FROM card_statement WHERE account_id=? AND cut_date<>? AND period_start<=? AND cut_date>=?")
                .params(id, r.cutDate(), r.cutDate(), start).query(Integer.class).single() > 0) throw ApiException.conflict("Ese período se cruza con otro extracto registrado");
        db.sql("""
                INSERT INTO card_statement (account_id,cut_date,period_start,due_date,total,minimum) VALUES (?,?,?,?,?,?)
                ON CONFLICT (account_id,cut_date) DO UPDATE SET period_start=excluded.period_start,due_date=excluded.due_date,total=excluded.total,minimum=excluded.minimum""")
                .params(id, r.cutDate(), start, r.dueDate(), r.total(), r.minimum()).update();
        // Los días habituales se toman del extracto solo si la persona no los había escrito.
        db.sql("UPDATE card_detail SET cut_day=coalesce(cut_day,?),due_day=coalesce(due_day,?) WHERE account_id=?").params(r.cutDate().getDayOfMonth(), r.dueDate().getDayOfMonth(), id).update();
        audit.log(m, "STATEMENT_SAVED", "account", id);
    }

    @Transactional
    public void remove(Member m, UUID id, LocalDate cut) {
        card(m, id);
        if (db.sql("DELETE FROM card_statement WHERE account_id=? AND cut_date=?").params(id, cut).update() == 0) throw ApiException.notFound("ese extracto");
        audit.log(m, "STATEMENT_DELETED", "account", id);
    }
}
