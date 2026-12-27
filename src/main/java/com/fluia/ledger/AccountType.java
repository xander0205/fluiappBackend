package com.fluia.ledger;

public enum AccountType {
    CASH, BANK, SAVINGS, WALLET, CREDIT_CARD, LOAN;

    public boolean debt() { return this == CREDIT_CARD || this == LOAN; }
}
