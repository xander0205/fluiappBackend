package com.fluia.ledger;

import com.fluia.engine.Amortization;
import com.fluia.engine.CardPurchase;
import com.fluia.engine.Money;
import com.fluia.engine.Rates;
import com.fluia.shared.ApiException;
import com.fluia.shared.Audit;
import com.fluia.shared.Member;
import jakarta.validation.Valid;
import jakarta.validation.constraints.DecimalMax;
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
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class AccountService {
    public record Card(@NotNull @PositiveOrZero @Digits(integer = 15, fraction = 2) BigDecimal creditLimit, @Min(1) @Max(31) Integer cutDay,
                       @Min(1) @Max(31) Integer dueDay, @PositiveOrZero @DecimalMax("200") BigDecimal annualRate,
                       @PositiveOrZero @Digits(integer = 15, fraction = 2) BigDecimal monthlyFee,
                       @PositiveOrZero @Digits(integer = 15, fraction = 2) BigDecimal plannedPayment,
                       @Valid CardStatements.Request statement) {}

    public record Loan(@NotBlank @Size(max = 36) String loanType,
                       @NotNull @PositiveOrZero @DecimalMax("200") BigDecimal rate, @NotNull Rates.Type rateType,
                       @Min(1) @Max(600) Integer remainingInstallments, @Positive @Digits(integer = 15, fraction = 2) BigDecimal installment,
                       @PositiveOrZero @Digits(integer = 15, fraction = 2) BigDecimal insurance, @NotNull @Min(1) @Max(31) Integer paymentDay,
                       @Positive @Digits(integer = 15, fraction = 2) BigDecimal originalAmount, LocalDate startDate, @Min(1) @Max(600) Integer agreedInstallments,
                       @Pattern(regexp = "[0-9]{0,4}", message = "Escribe solo los últimos 4 dígitos del crédito") String lastDigits,
                       @Pattern(regexp = "FIXED|VARIABLE") String rateBehavior, Rates.DayCount dayCount,
                       UUID payFromAccountId, Boolean schedulePayment) {}

    public record LoanCreated(Member member, UUID id, UUID payFrom) {}
    public record LoanUpdated(Member member, AccountRow before) {}

    /** Un pago del extracto, para saber cómo cobra el banco. balance: capital después del pago. */
    public record PaymentSample(@NotNull @PositiveOrZero @Digits(integer = 15, fraction = 2) BigDecimal balance, @NotNull @PositiveOrZero @Digits(integer = 15, fraction = 2) BigDecimal principal,
                                @NotNull @Positive @Digits(integer = 15, fraction = 2) BigDecimal interest, @NotNull @PositiveOrZero @DecimalMax("200") BigDecimal rate, @NotNull Rates.Type rateType,
                                @NotNull LocalDate paidOn, @NotNull @Min(1) @Max(31) Integer paymentDay) {}
    public record SampleResult(BigDecimal installment, List<Rates.DayCount> matches) {}

    /** openingAmount: en cuentas es el saldo; en tarjetas y créditos, lo que se debe. */
    public record Request(@NotBlank @Size(max = 80) String name, @NotNull AccountType type, @Size(max = 80) String institution,
                          @NotNull @Digits(integer = 15, fraction = 2) BigDecimal openingAmount, @NotNull LocalDate openingDate,
                          boolean isPrivate, boolean gmfApplies, @Valid Card card, @Valid Loan loan) {}

    public record CardView(BigDecimal creditLimit, BigDecimal used, BigDecimal available, BigDecimal utilization, Integer cutDay, Integer dueDay,
                           BigDecimal annualRate, BigDecimal monthlyFee, BigDecimal plannedPayment, LocalDate nextCut, LocalDate nextDue, BigDecimal statementPending,
                           boolean statementOpen, LocalDate missingCut) {}

    public record LoanView(String loanType, BigDecimal rate, Rates.Type rateType, BigDecimal effectiveAnnualRate, int installmentsLeft,
                           Integer declaredInstallments, BigDecimal installment, BigDecimal declaredInstallment, BigDecimal insurance, Integer paymentDay,
                           BigDecimal originalAmount, LocalDate startDate, LocalDate nextDue, LocalDate endDate, BigDecimal pendingInterest, String problem,
                           String loanTypeName, Integer agreedInstallments, String lastDigits, String rateBehavior, Rates.DayCount dayCount, Integer projectedInstallments) {}

    public record View(UUID id, String name, AccountType type, String institution, String currency, BigDecimal openingAmount, LocalDate openingDate,
                       boolean isPrivate, boolean gmfApplies, boolean archived, UUID ownerId, String ownerName, BigDecimal balance,
                       BigDecimal reserved, BigDecimal available, BigDecimal debt, CardView card, LoanView loan) {}

    private final JdbcClient db;
    private final AccountRepository accounts;
    private final CardStatements statements;
    private final Audit audit;
    private final org.springframework.context.ApplicationEventPublisher events;

    AccountService(JdbcClient db, AccountRepository accounts, CardStatements statements, Audit audit, org.springframework.context.ApplicationEventPublisher events) { this.events = events; this.db = db; this.accounts = accounts; this.statements = statements; this.audit = audit; }

    @Transactional
    public UUID create(Member m, Request r) {
        validate(m, r);
        int max = db.sql("SELECT p.max_accounts FROM subscription s JOIN plan p ON p.code=s.plan_code WHERE s.household_id=? FOR UPDATE OF s")
                .param(m.householdId()).query(Integer.class).single();
        if (db.sql("SELECT count(*) FROM account WHERE household_id=? AND NOT archived").param(m.householdId()).query(Integer.class).single() >= max)
            throw ApiException.conflict("Llegaste al número de cuentas que permite tu plan");
        UUID id = db.sql("""
                INSERT INTO account (household_id,owner_id,name,type,institution,currency,opening_balance,opening_date,is_private,gmf_applies)
                SELECT ?,u.id,?,?,?,u.currency,?,?,?,? FROM app_user u WHERE u.id=? RETURNING id""")
                .params(m.householdId(), r.name().trim(), r.type().name(), blank(r.institution()), signed(r), r.openingDate(), r.isPrivate(), r.gmfApplies(), m.userId())
                .query(UUID.class).single();
        saveDetails(m, id, r);
        saveStatement(m, id, r);
        audit.log(m, "ACCOUNT_CREATED", "account", id);
        if (r.loan() != null && Boolean.TRUE.equals(r.loan().schedulePayment())) events.publishEvent(new LoanCreated(m, id, r.loan().payFromAccountId()));
        return id;
    }

    @Transactional
    public void update(Member m, UUID id, Request r) {
        accounts.lock(m, List.of(id));
        AccountRow current = accounts.get(m, id);
        requireOwnerOrAdmin(m, current);
        if (current.type() != r.type()) throw ApiException.invalid("El tipo de cuenta no se puede cambiar");
        validate(m, r);
        if (r.isPrivate() && !current.isPrivate() && !current.ownerId().equals(m.userId())) throw ApiException.forbidden("Solo su titular puede volverla privada");
        if (db.sql("SELECT count(*) FROM txn WHERE status='POSTED' AND (from_account_id=? OR to_account_id=?) AND effective_date<?").params(id, id, r.openingDate()).query(Integer.class).single() > 0)
            throw ApiException.invalid("Ya hay movimientos anteriores a esa fecha de saldo inicial");
        db.sql("UPDATE account SET name=?,institution=?,opening_balance=?,opening_date=?,is_private=?,gmf_applies=?,version=version+1 WHERE id=?")
                .params(r.name().trim(), blank(r.institution()), signed(r), r.openingDate(), r.isPrivate(), r.gmfApplies(), id).update();
        saveDetails(m, id, r);
        saveStatement(m, id, r);
        audit.log(m, "ACCOUNT_UPDATED", "account", id);
        if (r.loan() != null) events.publishEvent(new LoanUpdated(m, current));
    }

    @Transactional
    public void archive(Member m, UUID id, boolean archived) {
        accounts.lock(m, List.of(id));
        AccountRow a = accounts.get(m, id);
        requireOwnerOrAdmin(m, a);
        if (archived && a.balance().signum() != 0) throw ApiException.invalid("Para archivar la cuenta su saldo debe ser cero");
        if (archived && a.reserved().signum() != 0) throw ApiException.invalid("La cuenta tiene dinero reservado en bolsillos");
        db.sql("UPDATE account SET archived=? WHERE id=?").params(archived, id).update();
        audit.log(m, archived ? "ACCOUNT_ARCHIVED" : "ACCOUNT_RESTORED", "account", id);
    }

    private static void requireOwnerOrAdmin(Member m, AccountRow a) {
        if (!a.ownerId().equals(m.userId()) && m.role().compareTo(Member.Role.ADMIN) < 0) throw ApiException.forbidden("Solo su titular o un administrador puede cambiar esta cuenta");
    }

    private static void validate(Member m, Request r) {
        if (r.openingDate().isAfter(m.today())) throw ApiException.invalid("La fecha del saldo inicial no puede ser futura");
        if (r.type().debt() && r.openingAmount().signum() < 0) throw ApiException.invalid("Escribe la deuda como un valor positivo");
        if (r.type() == AccountType.CREDIT_CARD && r.card() == null) throw ApiException.invalid("Faltan los datos de la tarjeta");
        if (r.type() == AccountType.LOAN && r.loan() == null) throw ApiException.invalid("Faltan los datos del crédito");
        if (r.type() != AccountType.CREDIT_CARD && r.card() != null || r.type() != AccountType.LOAN && r.loan() != null) throw ApiException.invalid("Los datos no corresponden al tipo de cuenta");
        if (r.type().debt() && r.gmfApplies()) throw ApiException.invalid("El 4x1000 solo se configura en cuentas de dinero");
        if (r.type() == AccountType.LOAN && r.loan().startDate() != null && r.loan().startDate().isAfter(r.openingDate())) throw ApiException.invalid("La fecha de desembolso no puede ser posterior a la del saldo");
        if (r.type() == AccountType.LOAN) installments(m, r);
    }

    /** Cuotas que faltan: las que escribió la persona o las que resultan de su cuota. También valida que la cuota alcance. */
    private static int installments(Member m, Request r) {
        Loan l = r.loan();
        if (l.installment() == null && l.remainingInstallments() == null) throw ApiException.invalid("Escribe la cuota mensual o las cuotas que faltan");
        if (l.installment() == null || r.openingAmount().signum() == 0) return l.remainingInstallments() == null ? 1 : l.remainingInstallments();
        int months = schedulePlan(r.openingAmount(), Rates.monthly(l.rate(), l.rateType()), 1, l.installment(), Money.ZERO,
                new Amortization.Calendar(CardPurchase.nextDay(m.today(), l.paymentDay()), l.paymentDay(), basis(l.dayCount()))).months();
        if (l.remainingInstallments() != null) return l.remainingInstallments();
        if (months > 600) throw ApiException.invalid("Con esa cuota tardarías más de 50 años. Revisa la cuota y la tasa");
        return months;
    }

    private static Amortization.Plan schedulePlan(BigDecimal debt, BigDecimal rate, int left, BigDecimal installment, BigDecimal insurance, Amortization.Calendar calendar) {
        return Amortization.plan(debt, rate, left, installment, insurance, calendar, Map.of(), Amortization.Extra.REDUCE_TERM);
    }

    private static Rates.DayCount basis(Rates.DayCount v) { return v == null ? Rates.DayCount.MONTH : v; }

    public static SampleResult explain(PaymentSample s) {
        return new SampleResult(s.principal().add(s.interest()), Amortization.explain(s.balance().add(s.principal()), s.interest(), Rates.monthly(s.rate(), s.rateType()), s.paidOn(), s.paymentDay()));
    }

    private static BigDecimal signed(Request r) { return r.type().debt() ? r.openingAmount().negate() : r.openingAmount(); }

    private static String blank(String s) { return s == null || s.isBlank() ? null : s.trim(); }

    private void saveStatement(Member m, UUID id, Request r) { if (r.card() != null && r.card().statement() != null) statements.save(m, id, r.card().statement()); }

    /** Tipo de la lista inicial, o uno propio de este hogar. */
    private UUID ownLoanType(Member m, String key) {
        if (db.sql("SELECT EXISTS (SELECT 1 FROM loan_type_catalog WHERE code=?)").param(key).query(Boolean.class).single()) return null;
        return db.sql("SELECT id FROM loan_type WHERE id::text=? AND household_id=? AND catalog_code IS NULL FOR KEY SHARE").params(key, m.householdId()).query(UUID.class).optional()
                .orElseThrow(() -> ApiException.invalid("Elige un tipo de crédito de la lista"));
    }

    private void saveDetails(Member m, UUID id, Request r) {
        if (r.card() != null) {
            Card c = r.card();
            db.sql("""
                    INSERT INTO card_detail (account_id,credit_limit,cut_day,due_day,annual_rate,monthly_fee,planned_payment) VALUES (?,?,?,?,?,?,?)
                    ON CONFLICT (account_id) DO UPDATE SET credit_limit=excluded.credit_limit,cut_day=excluded.cut_day,due_day=excluded.due_day,
                      annual_rate=excluded.annual_rate,monthly_fee=excluded.monthly_fee,planned_payment=excluded.planned_payment""")
                    .params(id, c.creditLimit(), c.cutDay(), c.dueDay(), c.annualRate(), Money.orZero(c.monthlyFee()), c.plannedPayment()).update();
        }
        if (r.loan() != null) {
            Loan l = r.loan();
            UUID own = ownLoanType(m, l.loanType());
            db.sql("""
                    INSERT INTO loan_detail (account_id,loan_type,rate,rate_type,remaining_installments,installment,insurance,payment_day,original_amount,start_date,
                      loan_type_id,agreed_installments,last_digits,rate_behavior,day_count)
                    VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?) ON CONFLICT (account_id) DO UPDATE SET loan_type=excluded.loan_type,rate=excluded.rate,rate_type=excluded.rate_type,
                      remaining_installments=excluded.remaining_installments,installment=excluded.installment,insurance=excluded.insurance,
                      payment_day=excluded.payment_day,original_amount=excluded.original_amount,start_date=excluded.start_date,
                      loan_type_id=excluded.loan_type_id,agreed_installments=excluded.agreed_installments,last_digits=excluded.last_digits,rate_behavior=excluded.rate_behavior,day_count=excluded.day_count""")
                    .params(id, own == null ? l.loanType() : "OTHER", l.rate(), l.rateType().name(), installments(m, r), l.installment(), Money.orZero(l.insurance()), l.paymentDay(), l.originalAmount(), l.startDate(),
                            own, l.agreedInstallments(), blank(l.lastDigits()), l.rateBehavior(), basis(l.dayCount()).name()).update();
        }
    }

    public List<View> list(Member m) { return accounts.list(m, m.today()).stream().map(a -> view(a, m.today())).toList(); }

    public View get(Member m, UUID id) { return view(accounts.get(m, id), m.today()); }

    public Amortization.Plan schedule(Member m, UUID id) {
        AccountRow a = accounts.get(m, id);
        if (a.type() != AccountType.LOAN) throw ApiException.invalid("Solo los créditos tienen tabla de amortización");
        return schedule(a, m.today());
    }

    public static Amortization.Plan schedule(AccountRow a, LocalDate today) {
        return schedulePlan(a.debt(), a.monthlyRate(), a.installmentsLeft(), a.installment(), a.insurance(), new Amortization.Calendar(nextDue(a, today), a.paymentDay(), a.dayCount()));
    }

    /** Lo que se paga cada mes, con seguros. */
    public static BigDecimal monthlyPayment(AccountRow a, LocalDate today) {
        return (a.installment() != null ? a.installment() : schedule(a, today).rows().getFirst().installment()).add(a.insurance());
    }

    /**
     * Próximo vencimiento sin pagar. Un pago hecho hasta 20 días antes de la fecha cubre esa cuota;
     * si la anterior quedó sin pagar, se devuelve la vencida.
     */
    public static LocalDate nextDue(AccountRow a, LocalDate today) {
        if (a.statementOpen(today)) return a.statementDue();
        Integer day = a.type() == AccountType.LOAN ? a.paymentDay() : a.dueDay();
        if (day == null) return null;
        if (a.statementCut() != null && !a.statementDue().isBefore(today)) return CardPurchase.nextDay(a.statementDue().plusDays(15), day); // el extracto ya está pagado
        LocalDate next = CardPurchase.nextDay(today, day);
        LocalDate paid = a.lastPayment();
        if (a.type() == AccountType.LOAN) {
            LocalDate previous = CardPurchase.nextDay(next.minusMonths(1).withDayOfMonth(1), day);
            if (previous.isBefore(today) && previous.isAfter(a.openingDate()) && (paid == null || !paid.isAfter(previous.minusDays(20)))) return previous;
        }
        if (paid != null && paid.isAfter(next.minusDays(20))) return CardPurchase.nextDay(next.plusDays(1), day);
        return next;
    }

    public static View view(AccountRow a, LocalDate today) {
        CardView card = null;
        LoanView loan = null;
        if (a.type() == AccountType.CREDIT_CARD)
            card = new CardView(a.creditLimit(), a.debt(), a.creditLimit().add(a.balance()), Money.percent(a.debt(), a.creditLimit()), a.cutDay(), a.dueDay(),
                    a.annualRate(), a.monthlyFee(), a.plannedPayment(), a.cutDay() == null ? null : CardPurchase.nextDay(today, a.cutDay()), nextDue(a, today),
                    a.statementPending(), a.statementOpen(today), a.missingCut(today));
        if (a.type() == AccountType.LOAN) {
            BigDecimal installment = a.installment();
            LocalDate end = null;
            BigDecimal interest = Money.ZERO;
            String problem = null;
            Integer projected = null;
            if (a.debt().signum() > 0) try {
                var plan = schedule(a, today);
                installment = a.installment() != null ? a.installment() : plan.rows().getFirst().installment();
                end = plan.endDate();
                projected = plan.months();
                interest = plan.totalInterest();
            } catch (IllegalArgumentException e) { problem = e.getMessage(); }
            loan = new LoanView(a.loanType(), a.rate(), a.rateType(), Rates.effectiveAnnualPercent(a.monthlyRate()), a.installmentsLeft(), a.remainingInstallments(), installment,
                    a.installment(), a.insurance(), a.paymentDay(), a.originalAmount(), a.startDate(), a.debt().signum() > 0 ? nextDue(a, today) : null, end, interest, problem,
                    a.loanTypeName(), a.agreedInstallments(), a.lastDigits(), a.rateBehavior(), a.dayCount(), projected);
        }
        return new View(a.id(), a.name(), a.type(), a.institution(), a.currency(), a.type().debt() ? a.openingBalance().negate() : a.openingBalance(), a.openingDate(),
                a.isPrivate(), a.gmfApplies(), a.archived(), a.ownerId(), a.ownerName(), a.balance(), a.reserved(),
                a.type().debt() ? BigDecimal.ZERO : a.available(), a.debt(), card, loan);
    }
}
