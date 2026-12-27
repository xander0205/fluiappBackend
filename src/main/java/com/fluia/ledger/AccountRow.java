package com.fluia.ledger;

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
                         BigDecimal originalAmount, LocalDate startDate, int regularPayments, LocalDate lastPayment) {

    public BigDecimal debt() { return type.debt() ? balance.negate().max(BigDecimal.ZERO) : BigDecimal.ZERO; }

    public BigDecimal available() { return balance.subtract(reserved); }

    public BigDecimal monthlyRate() {
        if (type == AccountType.CREDIT_CARD) return annualRate == null ? BigDecimal.ZERO : Rates.monthly(annualRate, Rates.Type.EA);
        return rate == null ? BigDecimal.ZERO : Rates.monthly(rate, rateType);
    }

    /** Cuotas que faltan: las declaradas al registrar el crédito menos los pagos ordinarios posteriores. */
    public int installmentsLeft() { return Math.max(1, remainingInstallments - regularPayments); }
}
