package com.fluia.ledger;

import com.fluia.engine.CardPurchase;
import com.fluia.engine.Rates;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.UUID;

/** Cuenta con saldo calculado a una fecha. balance es negativo cuando se debe. */
public record AccountRow(UUID id, String name, AccountType type, String institution, String currency, BigDecimal openingBalance,
                         LocalDate openingDate, boolean isPrivate, boolean gmfApplies, boolean archived, UUID ownerId,
                         String ownerName, int version, BigDecimal balance, BigDecimal reserved,
                         BigDecimal creditLimit, Integer cutDay, Integer dueDay, BigDecimal annualRate, BigDecimal monthlyFee,
                         BigDecimal plannedPayment, String loanType, BigDecimal rate, Rates.Type rateType,
                         Integer remainingInstallments, BigDecimal installment, BigDecimal insurance, Integer paymentDay,
                         BigDecimal originalAmount, LocalDate startDate, int regularPayments, LocalDate lastPayment,
                         LocalDate statementCut, LocalDate statementDue, BigDecimal statementTotal, BigDecimal statementMinimum, BigDecimal statementPaid,
                         String loanTypeName, Integer agreedInstallments, String lastDigits, String rateBehavior, Rates.DayCount dayCount) {

    public BigDecimal debt() { return type.debt() ? balance.negate().max(BigDecimal.ZERO) : BigDecimal.ZERO; }

    /** Lo que falta pagar del último extracto, sin superar la deuda. */
    public BigDecimal statementPending() { return statementCut == null ? BigDecimal.ZERO : statementTotal.subtract(statementPaid).max(BigDecimal.ZERO).min(debt()); }

    /** El extracto sigue por pagar. Vencido y con el mínimo cubierto, el resto pasa al siguiente. */
    public boolean statementOpen(LocalDate today) {
        return statementPending().signum() > 0 && (!statementDue.isBefore(today) || statementMinimum == null || statementPaid.compareTo(statementMinimum) < 0);
    }

    /** Último corte que ya pasó sin extracto registrado; null si no falta. */
    public LocalDate missingCut(LocalDate today) {
        if (type != AccountType.CREDIT_CARD || cutDay == null) return null;
        LocalDate cut = CardPurchase.previousDay(today, cutDay);
        return !cut.isAfter(openingDate) || statementCut != null && statementCut.isAfter(cut.minusDays(15)) ? null : cut;
    }

    public BigDecimal available() { return balance.subtract(reserved); }

    public BigDecimal monthlyRate() {
        if (type == AccountType.CREDIT_CARD) return annualRate == null ? BigDecimal.ZERO : Rates.monthly(annualRate, Rates.Type.EA);
        return rate == null ? BigDecimal.ZERO : Rates.monthly(rate, rateType);
    }

    /** Cuotas que faltan: las declaradas al registrar el crédito menos los pagos ordinarios posteriores. */
    public int installmentsLeft() { return Math.max(1, remainingInstallments - regularPayments); }
}
