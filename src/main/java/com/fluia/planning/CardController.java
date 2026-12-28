package com.fluia.planning;

import com.fluia.engine.CardPurchase;
import com.fluia.ledger.AccountRow;
import com.fluia.ledger.CardStatements;
import com.fluia.ledger.TxnQuery;
import com.fluia.ledger.TxnService;
import com.fluia.shared.Access;
import com.fluia.shared.Member;
import jakarta.validation.Valid;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** Período abierto de una tarjeta, con lo ya cobrado y lo que falta por cobrarse, y sus extractos. */
@RestController
@RequestMapping("/api/households/{hid}/accounts/{id}/statements")
class CardController {
    record Period(LocalDate from, LocalDate to, LocalDate dueDate) {}
    record Charge(UUID id, LocalDate date, String description, BigDecimal amount, int installments) {}
    record Upcoming(UUID recurringId, LocalDate date, String name, BigDecimal amount, boolean autoPost) {}

    /** missing: último corte que ya pasó y no tiene extracto. current es nulo si la tarjeta no tiene día de corte. */
    record View(Period current, BigDecimal charged, List<Charge> charges, List<Upcoming> upcoming, Period missing, List<CardStatements.View> statements) {}

    private final Access access;
    private final CardStatements statements;
    private final TxnQuery txns;
    private final RecurringService recurring;

    CardController(Access access, CardStatements statements, TxnQuery txns, RecurringService recurring) { this.access = access; this.statements = statements; this.txns = txns; this.recurring = recurring; }

    @GetMapping View get(@PathVariable UUID hid, @PathVariable UUID id) {
        Member m = access.view(hid);
        AccountRow a = statements.card(m, id);
        var list = statements.list(m, id);
        if (a.cutDay() == null) return new View(null, BigDecimal.ZERO, List.of(), List.of(), null, list);
        LocalDate today = m.today(), from = CardPurchase.previousDay(today, a.cutDay()).plusDays(1), to = CardPurchase.nextDay(today, a.cutDay());
        if (a.statementCut() != null) {
            // El banco puede mover el corte unos días: manda el del último extracto.
            LocalDate next = CardPurchase.nextDay(a.statementCut().plusDays(15), a.cutDay());
            if (!next.isBefore(today)) { from = a.statementCut().plusDays(1); to = next; }
        }
        LocalDate start = from, end = to;
        var charges = txns.all(m, new TxnQuery.Filter(start, end, id, null, TxnService.Type.EXPENSE, null)).reversed().stream()
                .map(t -> new Charge(t.id(), t.effectiveDate(), t.description(), t.amount(), t.installments())).toList();
        var upcoming = recurring.dues(m, end).stream().filter(d -> id.equals(d.accountId()) && d.kind() == RecurringService.Kind.EXPENSE && !d.dueDate().isBefore(start))
                .map(d -> new Upcoming(d.recurringId(), d.dueDate(), d.name(), d.amount(), d.autoPost())).toList();
        LocalDate cut = a.missingCut(today);
        return new View(period(a, start, end), charges.stream().map(Charge::amount).reduce(BigDecimal.ZERO, BigDecimal::add), charges, upcoming,
                cut == null ? null : period(a, CardPurchase.previousDay(cut, a.cutDay()).plusDays(1), cut), list);
    }

    private static Period period(AccountRow a, LocalDate from, LocalDate to) { return new Period(from, to, a.dueDay() == null ? null : CardPurchase.dueDateFor(to, to.getDayOfMonth(), a.dueDay())); }

    @PostMapping void save(@PathVariable UUID hid, @PathVariable UUID id, @Valid @RequestBody CardStatements.Request r) { statements.save(access.edit(hid), id, r); }
    @DeleteMapping("/{cut}") void remove(@PathVariable UUID hid, @PathVariable UUID id, @PathVariable LocalDate cut) { statements.remove(access.edit(hid), id, cut); }
}
