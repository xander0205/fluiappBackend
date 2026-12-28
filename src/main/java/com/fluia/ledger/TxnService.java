package com.fluia.ledger;

import static com.fluia.engine.Money.orZero;

import com.fluia.engine.Money;
import com.fluia.shared.Access;
import com.fluia.shared.ApiException;
import com.fluia.shared.Audit;
import com.fluia.shared.Member;
import com.fluia.shared.Dates;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Digits;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.PositiveOrZero;
import jakarta.validation.constraints.Size;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.stream.Stream;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Único lugar donde se asientan movimientos. Los saldos se derivan siempre de ellos. */
@Service
public class TxnService {
    public enum Type { INCOME, EXPENSE, TRANSFER, DEBT_PAYMENT, ADJUSTMENT }

    public record Share(@NotNull UUID userId, @NotNull @PositiveOrZero @Digits(integer = 15, fraction = 2) BigDecimal amount) {}

    /** applyGmf: null usa la regla sugerida; true o false la reemplaza para este movimiento. */
    public record Request(@NotNull Type type, UUID fromAccountId, UUID toAccountId, UUID categoryId,
                          @NotNull @Positive(message = "El valor debe ser mayor que cero") @Digits(integer = 15, fraction = 2) BigDecimal amount,
                          @PositiveOrZero @Digits(integer = 15, fraction = 2) BigDecimal interest,
                          @PositiveOrZero @Digits(integer = 15, fraction = 2) BigDecimal insurance,
                          @PositiveOrZero @Digits(integer = 15, fraction = 2) BigDecimal fees,
                          @NotNull LocalDate date, LocalDate effectiveDate, @NotBlank @Size(max = 200) String description,
                          @Size(max = 1000) String notes, @Size(max = 10) List<@NotBlank @Size(max = 30) String> tags,
                          @Pattern(regexp = "FIXED|VARIABLE|OCCASIONAL") String nature, @Min(1) @Max(60) Integer installments,
                          UUID responsibleId, Boolean applyGmf, @Size(max = 20) List<@Valid Share> shares,
                          @PositiveOrZero @Digits(integer = 15, fraction = 2) BigDecimal lateInterest, Boolean extraPayment) {
        /** interest es el interés total; lateInterest, la parte que fue de mora. extraPayment: abono a capital que no es una cuota. */
        public Request(Type type, UUID from, UUID to, UUID category, BigDecimal amount, BigDecimal interest, BigDecimal insurance, BigDecimal fees, LocalDate date, LocalDate effective, String description,
                       String notes, List<String> tags, String nature, Integer installments, UUID responsible, Boolean applyGmf, List<Share> shares) {
            this(type, from, to, category, amount, interest, insurance, fees, date, effective, description, notes, tags, nature, installments, responsible, applyGmf, shares, null, null);
        }
    }

    public record Result(UUID id, BigDecimal gmf, List<String> warnings) {}

    private record Existing(UUID id, Type type, UUID fromAccountId, UUID toAccountId, UUID parentId, String status, boolean reconciled) {}

    private final JdbcClient db;
    private final AccountRepository accounts;
    private final Access access;
    private final Audit audit;

    TxnService(JdbcClient db, AccountRepository accounts, Access access, Audit audit) {
        this.db = db; this.accounts = accounts; this.access = access; this.audit = audit;
    }

    @Transactional
    public Result create(Member m, Request r, String idempotencyKey, String importHash) {
        if (idempotencyKey != null) {
            // Serializa reintentos con la misma clave: el segundo encuentra el movimiento ya guardado.
            db.sql("SELECT pg_advisory_xact_lock(hashtextextended(?,0))").param(m.userId() + idempotencyKey).query((rs, i) -> 1).list();
            var previous = db.sql("SELECT id FROM txn WHERE household_id=? AND created_by=? AND idempotency_key=?")
                    .params(m.householdId(), m.userId(), idempotencyKey).query(UUID.class).optional();
            if (previous.isPresent()) return new Result(previous.get(), gmfOf(previous.get()), List.of());
        }
        return post(m, r, idempotencyKey, importHash);
    }

    /** Editar anula el movimiento y asienta otro, de modo que el historial se conserva. */
    @Transactional
    public Result replace(Member m, UUID id, Request r) {
        if (r.type() == Type.ADJUSTMENT) throw ApiException.invalid("Un ajuste no se edita; anúlalo y concilia de nuevo");
        Existing old = lockTxn(m, id);
        if (old.type() == Type.ADJUSTMENT) throw ApiException.invalid("Un ajuste no se edita; anúlalo y concilia de nuevo");
        accounts.lock(m, Stream.of(old.fromAccountId(), old.toAccountId(), r.fromAccountId(), r.toAccountId()).filter(Objects::nonNull).distinct().toList());
        markVoid(old);
        Result result = post(m, r, null, null);
        db.sql("UPDATE txn SET import_hash=(SELECT import_hash FROM txn WHERE id=?) WHERE id=?").params(id, result.id()).update();
        db.sql("UPDATE attachment SET txn_id=? WHERE txn_id=?").params(result.id(), id).update();
        db.sql("UPDATE recurring_occurrence SET txn_id=? WHERE txn_id=?").params(result.id(), id).update();
        audit.log(m, "TXN_REPLACED", "txn", id);
        return result;
    }

    @Transactional
    public void cancel(Member m, UUID id) {
        Existing old = lockTxn(m, id);
        accounts.lock(m, Stream.of(old.fromAccountId(), old.toAccountId()).filter(Objects::nonNull).toList());
        markVoid(old);
        // Un cobro automático anulado queda omitido; si no, se registraría de nuevo.
        db.sql("UPDATE recurring_occurrence o SET status='SKIPPED',txn_id=NULL FROM recurring r WHERE r.id=o.recurring_id AND r.auto_since IS NOT NULL AND o.txn_id=?").param(id).update();
        db.sql("DELETE FROM recurring_occurrence WHERE txn_id=?").param(id).update(); // el vencimiento vuelve a quedar pendiente
        requireSolvent(m, old.toAccountId(), null);
        audit.log(m, "TXN_VOIDED", "txn", id);
    }

    private Existing lockTxn(Member m, UUID id) {
        Existing t = db.sql("SELECT id,type,from_account_id,to_account_id,parent_id,status,reconciled FROM txn WHERE id=? AND household_id=? FOR UPDATE")
                .params(id, m.householdId()).query(Existing.class).optional().orElseThrow(() -> ApiException.notFound("ese movimiento"));
        // Quien no ve alguna de las cuentas no puede alterarlo.
        Stream.of(t.fromAccountId(), t.toAccountId()).filter(Objects::nonNull).forEach(a -> accounts.get(m, a));
        if (t.status().equals("VOID")) throw ApiException.conflict("Ese movimiento ya estaba anulado");
        if (t.parentId() != null) throw ApiException.invalid("El 4x1000 se cambia desde el movimiento que lo originó");
        if (t.reconciled()) throw ApiException.conflict("El movimiento ya está conciliado; quita la conciliación antes de cambiarlo");
        return t;
    }

    private void markVoid(Existing t) { db.sql("UPDATE txn SET status='VOID' WHERE id=? OR parent_id=?").params(t.id(), t.id()).update(); }

    private Result post(Member m, Request r, String idempotencyKey, String importHash) {
        LocalDate effective = r.effectiveDate() != null ? r.effectiveDate() : r.date();
        if (effective.isAfter(m.today()) || r.date().isAfter(m.today()))
            throw ApiException.invalid("Los movimientos no llevan fecha futura. Para lo que está por venir usa un recurrente.");
        List<UUID> ids = Stream.of(r.fromAccountId(), r.toAccountId()).filter(Objects::nonNull).distinct().toList();
        accounts.lock(m, ids);
        AccountRow from = r.fromAccountId() == null ? null : usable(m, r.fromAccountId(), effective);
        AccountRow to = r.toAccountId() == null ? null : usable(m, r.toAccountId(), effective);
        BigDecimal interest = orZero(r.interest()), insurance = orZero(r.insurance()), fees = orZero(r.fees());
        BigDecimal charges = interest.add(insurance).add(fees);
        checkShape(r, from, to, charges);
        checkCategory(m, r);
        UUID responsible = r.responsibleId() == null ? m.userId() : r.responsibleId();
        access.requireMember(m.householdId(), responsible);

        List<String> warnings = new ArrayList<>();
        if (to != null && r.type() == Type.DEBT_PAYMENT) {
            BigDecimal principal = r.amount().subtract(charges);
            if (to.type() == AccountType.LOAN && principal.compareTo(to.debt()) > 0) throw ApiException.invalid("El abono a capital supera lo que se debe");
            if (to.type() == AccountType.CREDIT_CARD && principal.compareTo(to.debt()) > 0) warnings.add("El pago supera la deuda: la tarjeta queda con saldo a favor");
        }
        int installments = from != null && from.type() == AccountType.CREDIT_CARD && r.type() == Type.EXPENSE && r.installments() != null ? r.installments() : 1;
        UUID id = insert(m, r, effective, interest, insurance, fees, installments, responsible, null, idempotencyKey, importHash);
        saveShares(m, id, r);
        BigDecimal gmf = chargeGmf(m, r, from, to, effective, responsible, id);

        if (from != null) {
            requireSolvent(m, from.id(), warnings);
            AccountRow after = accounts.get(m, from.id());
            if (after.type() == AccountType.CREDIT_CARD && after.debt().compareTo(after.creditLimit()) > 0) warnings.add("La tarjeta queda por encima de su cupo");
        }
        return new Result(id, gmf, warnings);
    }

    private AccountRow usable(Member m, UUID id, LocalDate date) {
        AccountRow a = accounts.get(m, id);
        if (a.archived()) throw ApiException.invalid("La cuenta «" + a.name() + "» está archivada");
        if (date.isBefore(a.openingDate())) throw ApiException.invalid("La cuenta «" + a.name() + "» parte del saldo del " + Dates.day(a.openingDate()) + "; un movimiento anterior ya está incluido en él");
        return a;
    }

    private static void checkShape(Request r, AccountRow from, AccountRow to, BigDecimal charges) {
        if (from != null && to != null && from.id().equals(to.id())) throw ApiException.invalid("Elige dos cuentas distintas");
        if (r.type() != Type.DEBT_PAYMENT && charges.signum() > 0) throw ApiException.invalid("Intereses, seguros y cargos solo van en pagos de deuda");
        if (orZero(r.lateInterest()).compareTo(orZero(r.interest())) > 0) throw ApiException.invalid("El interés de mora no puede superar el interés total");
        if (Boolean.TRUE.equals(r.extraPayment())) {
            if (r.type() != Type.DEBT_PAYMENT || to == null || to.type() != AccountType.LOAN) throw ApiException.invalid("Un abono extra se hace a un crédito");
            if (charges.signum() > 0) throw ApiException.invalid("Un abono extra va completo a capital, sin intereses ni seguros");
        }
        if (charges.compareTo(r.amount()) > 0) throw ApiException.invalid("Intereses, seguros y cargos superan el valor pagado");
        String problem = switch (r.type()) {
            case INCOME -> from != null || to == null ? "Un ingreso necesita solo la cuenta que lo recibe"
                    : to.type().debt() ? "Un abono a una tarjeta o crédito no es un ingreso; regístralo como pago" : null;
            case EXPENSE -> from == null || to != null ? "Un gasto necesita solo la cuenta o tarjeta con que se pagó"
                    : from.type() == AccountType.LOAN ? "Los cargos de un crédito se registran al pagarlo" : null;
            case TRANSFER -> from == null || to == null ? "Una transferencia necesita cuenta de origen y de destino"
                    : to.type().debt() ? "Para abonar a una tarjeta o crédito usa «Pago de deuda»" : null;
            case DEBT_PAYMENT -> from == null || to == null || !to.type().debt() ? "Elige la cuenta de pago y la tarjeta o crédito que se paga"
                    : to.type() == AccountType.CREDIT_CARD && charges.signum() > 0
                        ? "En tarjetas, registra intereses y cuota de manejo como gastos hechos con la tarjeta; el pago solo baja la deuda" : null;
            case ADJUSTMENT -> "Los ajustes se crean al conciliar una cuenta";
        };
        if (problem != null) throw ApiException.invalid(problem);
    }

    private void checkCategory(Member m, Request r) {
        boolean needs = r.type() == Type.INCOME || r.type() == Type.EXPENSE;
        if (!needs) {
            if (r.categoryId() != null) throw ApiException.invalid("Este tipo de movimiento no lleva categoría");
            return;
        }
        if (r.categoryId() == null) throw ApiException.invalid("Elige una categoría");
        String kind = db.sql("SELECT kind FROM category WHERE id=? AND household_id=?").params(r.categoryId(), m.householdId())
                .query(String.class).optional().orElseThrow(() -> ApiException.notFound("esa categoría"));
        if (!kind.equals(r.type().name())) throw ApiException.invalid("La categoría no corresponde al tipo de movimiento");
    }

    private UUID insert(Member m, Request r, LocalDate effective, BigDecimal interest, BigDecimal insurance, BigDecimal fees, int installments,
                        UUID responsible, UUID parent, String idempotencyKey, String importHash) {
        return db.sql("""
                INSERT INTO txn (household_id,type,from_account_id,to_account_id,category_id,amount,interest,late_interest,extra_payment,insurance,fees,txn_date,effective_date,
                  description,notes,tags,nature,installments,responsible_id,parent_id,idempotency_key,import_hash,created_by)
                VALUES (:h,:type,:from,:to,:cat,:amount,:interest,:late,:extra,:insurance,:fees,:date,:effective,:description,:notes,
                  string_to_array(:tags,','),:nature,:installments,:responsible,:parent,:idem,:hash,:by) RETURNING id""")
                .param("h", m.householdId()).param("type", r.type().name()).param("from", r.fromAccountId(), java.sql.Types.OTHER).param("to", r.toAccountId(), java.sql.Types.OTHER)
                .param("cat", r.categoryId(), java.sql.Types.OTHER).param("amount", r.amount()).param("interest", interest).param("late", orZero(r.lateInterest())).param("extra", Boolean.TRUE.equals(r.extraPayment())).param("insurance", insurance).param("fees", fees)
                .param("date", r.date()).param("effective", effective).param("description", r.description().trim()).param("notes", r.notes(), java.sql.Types.VARCHAR)
                .param("tags", r.tags() == null ? "" : String.join(",", r.tags().stream().map(t -> t.replace(",", " ").trim()).toList()))
                .param("nature", r.nature(), java.sql.Types.VARCHAR).param("installments", installments).param("responsible", responsible)
                .param("parent", parent, java.sql.Types.OTHER).param("idem", idempotencyKey, java.sql.Types.VARCHAR).param("hash", importHash, java.sql.Types.VARCHAR)
                .param("by", m.userId()).query(UUID.class).single();
    }

    private void saveShares(Member m, UUID id, Request r) {
        if (r.shares() == null || r.shares().isEmpty()) return;
        if (r.type() != Type.EXPENSE) throw ApiException.invalid("Solo los gastos se reparten");
        if (r.shares().stream().map(Share::amount).reduce(BigDecimal.ZERO, BigDecimal::add).compareTo(r.amount()) != 0)
            throw ApiException.invalid("Las partes deben sumar el valor del gasto");
        var seen = new HashSet<UUID>();
        for (Share s : r.shares()) {
            if (!seen.add(s.userId())) throw ApiException.invalid("Hay una persona repetida en el reparto");
            access.requireMember(m.householdId(), s.userId());
            db.sql("INSERT INTO expense_share (txn_id,user_id,amount) VALUES (?,?,?)").params(id, s.userId(), s.amount()).update();
        }
    }

    private BigDecimal chargeGmf(Member m, Request r, AccountRow from, AccountRow to, LocalDate date, UUID responsible, UUID parent) {
        if (from == null || !from.gmfApplies() || Boolean.FALSE.equals(r.applyGmf())) return Money.ZERO;
        if (r.applyGmf() == null && r.type() == Type.TRANSFER && ownTransferExempt(from, to, date)) return Money.ZERO;
        BigDecimal rate = rule("GMF", date);
        if (rate == null) return Money.ZERO;
        BigDecimal value = Money.round(r.amount().multiply(rate));
        if (value.signum() == 0) return Money.ZERO;
        UUID category = db.sql("SELECT id FROM category WHERE household_id=? AND system_code='GMF'").param(m.householdId()).query(UUID.class).single();
        insert(m, new Request(Type.EXPENSE, from.id(), null, category, value, null, null, null, r.date(), date, "4x1000 · " + cut(r.description()), null, null,
                "VARIABLE", 1, responsible, false, null), date, Money.ZERO, Money.ZERO, Money.ZERO, 1, responsible, parent, null, null);
        return value;
    }

    private static String cut(String s) { return s.length() > 180 ? s.substring(0, 180) : s.trim(); }

    /** Sugerencia: no se cobra dentro de la misma entidad y titular, ni entre entidades desde que rija la exención. El efectivo sí es un retiro. */
    private boolean ownTransferExempt(AccountRow from, AccountRow to, LocalDate date) {
        if (to.type() == AccountType.CASH || !from.ownerId().equals(to.ownerId())) return false;
        boolean sameBank = from.institution() != null && from.institution().equalsIgnoreCase(to.institution());
        return sameBank || rule("GMF_OWN_TRANSFER_EXEMPT", date) != null;
    }

    private BigDecimal rule(String code, LocalDate date) {
        return db.sql("SELECT rate FROM tax_rule WHERE code=? AND valid_from<=? AND (valid_to IS NULL OR valid_to>=?) ORDER BY valid_from DESC LIMIT 1")
                .params(code, date, date).query(BigDecimal.class).optional().orElse(null);
    }

    /** El efectivo y las billeteras no pueden quedar en negativo; un banco sí puede sobregirarse, con aviso. */
    private void requireSolvent(Member m, UUID accountId, List<String> warnings) {
        if (accountId == null) return;
        AccountRow a = accounts.get(m, accountId);
        if (a.type().debt()) return;
        if (a.balance().signum() < 0) {
            if (a.type() == AccountType.CASH || a.type() == AccountType.WALLET) throw ApiException.invalid("No hay saldo suficiente en «" + a.name() + "»");
            if (warnings != null) warnings.add("«" + a.name() + "» queda sobregirada");
        } else if (a.available().signum() < 0 && warnings != null) warnings.add("Estás usando dinero reservado en bolsillos de «" + a.name() + "»");
    }

    /** Iguala el saldo registrado con el del extracto. La diferencia queda como ajuste, nunca como ingreso o gasto. */
    @Transactional
    public BigDecimal reconcile(Member m, UUID accountId, LocalDate date, BigDecimal statementBalance, boolean adjust) {
        accounts.lock(m, List.of(accountId));
        AccountRow a = accounts.get(m, accountId);
        if (date.isAfter(m.today()) || date.isBefore(a.openingDate())) throw ApiException.invalid("Elige una fecha entre el saldo inicial y hoy");
        BigDecimal recorded = accounts.list(m, date).stream().filter(x -> x.id().equals(accountId)).findFirst().orElseThrow().balance();
        BigDecimal target = a.type().debt() ? statementBalance.negate() : statementBalance;
        BigDecimal difference = target.subtract(recorded);
        if (difference.signum() != 0 && !adjust) return difference;
        if (difference.signum() != 0) {
            boolean in = difference.signum() > 0;
            var request = new Request(Type.ADJUSTMENT, in ? null : accountId, in ? accountId : null, null, difference.abs(), null, null, null, date, date,
                    "Ajuste por conciliación", null, null, null, 1, m.userId(), false, null);
            insert(m, request, date, Money.ZERO, Money.ZERO, Money.ZERO, 1, m.userId(), null, null, null);
        }
        db.sql("UPDATE txn SET reconciled=true WHERE household_id=? AND status='POSTED' AND effective_date<=? AND (from_account_id=? OR to_account_id=?)")
                .params(m.householdId(), date, accountId, accountId).update();
        audit.log(m, "ACCOUNT_RECONCILED", "account", accountId);
        return difference;
    }

    private BigDecimal gmfOf(UUID id) {
        return db.sql("SELECT coalesce(sum(amount),0) FROM txn WHERE parent_id=? AND status='POSTED'").param(id).query(BigDecimal.class).single();
    }
}
