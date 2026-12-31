package com.fluia.planning;

import com.fluia.ledger.AccountRepository;
import com.fluia.ledger.AccountRow;
import com.fluia.ledger.AccountService;
import com.fluia.shared.ApiException;
import java.math.BigDecimal;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/** Al registrar un crédito, su cuota queda en Recurrentes, en el flujo de caja y en el presupuesto. Corre en la misma transacción. */
@Component
class LoanPayments {
    private final JdbcClient db;
    private final AccountRepository accounts;
    private final RecurringService recurring;
    private final CommitmentBudget budgets;

    LoanPayments(JdbcClient db, AccountRepository accounts, RecurringService recurring, CommitmentBudget budgets) { this.db = db; this.accounts = accounts; this.recurring = recurring; this.budgets = budgets; }

    @EventListener
    void created(AccountService.LoanCreated e) {
        var m = e.member();
        AccountRow loan = accounts.get(m, e.id());
        if (loan.debt().signum() == 0) return;
        if (e.payFrom() != null && accounts.get(m, e.payFrom()).type().debt()) throw ApiException.invalid("La cuota se paga desde una cuenta de dinero");
        String name = "Cuota " + loan.name();
        recurring.create(m, new RecurringService.Request(RecurringService.Kind.OBLIGATION, name, AccountService.monthlyPayment(loan, m.today()), null, e.payFrom(), loan.id(),
                com.fluia.engine.Recurrence.Frequency.MONTHLY, AccountService.nextDue(loan, m.today()), null, 3, false, loan.isPrivate(), true, false, null, null));
    }

    /** Si cambia la cuota o el día, el pago programado sigue al crédito. Lo que la persona ajustó a mano en Recurrentes se respeta. */
    @EventListener
    void updated(AccountService.LoanUpdated e) {
        var m = e.member();
        AccountRow now = accounts.get(m, e.before().id());
        if (now.debt().signum() == 0 || e.before().debt().signum() == 0) return;
        BigDecimal before = AccountService.monthlyPayment(e.before(), m.today()), after = AccountService.monthlyPayment(now, m.today());
        for (var r : recurring.list(m)) if (now.id().equals(r.debtAccountId())) budgets.changing(new RecurringService.Changing(m, r));
        if (before.compareTo(after) != 0)
            db.sql("UPDATE recurring SET amount=? WHERE debt_account_id=? AND active AND amount=?").params(after, now.id(), before).update();
        if (!e.before().paymentDay().equals(now.paymentDay()))
            db.sql("UPDATE recurring SET start_date=? WHERE debt_account_id=? AND active AND frequency='MONTHLY' AND extract(day FROM start_date)=?")
                    .params(AccountService.nextDue(now, m.today()), now.id(), e.before().paymentDay()).update();
    }
}
