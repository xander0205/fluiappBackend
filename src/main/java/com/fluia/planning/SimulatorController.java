package com.fluia.planning;

import com.fluia.engine.Amortization;
import com.fluia.engine.CardPurchase;
import com.fluia.engine.CashFlow;
import com.fluia.engine.Money;
import com.fluia.engine.Planning;
import com.fluia.engine.Rates;
import com.fluia.shared.Access;
import com.fluia.shared.Member;
import jakarta.validation.Valid;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Digits;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.PositiveOrZero;
import jakarta.validation.constraints.Size;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** Simulaciones sin efectos: reciben todas sus variables y no guardan nada. */
@RestController
@RequestMapping("/api")
class SimulatorController {
    record Rate(@NotNull @PositiveOrZero @DecimalMax("200") BigDecimal value, @NotNull Rates.Type type) {
        BigDecimal monthly() { return Rates.monthly(value, type); }
    }
    record Extra(@Min(1) @Max(600) int month, @NotNull @Positive @Digits(integer = 15, fraction = 2) BigDecimal amount) {}
    record Prepayment(@NotNull @Positive @Digits(integer = 15, fraction = 2) BigDecimal balance, @NotNull @Valid Rate rate, @Min(1) @Max(600) int months,
                      @Positive @Digits(integer = 15, fraction = 2) BigDecimal installment, @PositiveOrZero @Digits(integer = 15, fraction = 2) BigDecimal insurance,
                      @Size(max = 600) List<@Valid Extra> extras, @PositiveOrZero @Digits(integer = 15, fraction = 2) BigDecimal monthlyExtra, Rates.DayCount dayCount, @Min(1) @Max(31) Integer paymentDay) {}
    record Scenario(BigDecimal installment, int months, BigDecimal totalInterest, BigDecimal totalPaid, LocalDate endDate, BigDecimal interestSaved, int monthsSaved) {}
    record PrepaymentResult(BigDecimal monthlyRatePercent, Scenario base, Scenario reduceTerm, Scenario reduceInstallment, List<Amortization.Row> baseRows,
                            List<Amortization.Row> termRows, List<Amortization.Row> installmentRows) {}
    record CardRequest(@NotNull @Positive @Digits(integer = 15, fraction = 2) BigDecimal amount, @NotNull @Valid Rate rate, @NotEmpty @Size(max = 6) List<@Min(1) @Max(60) Integer> installments) {}
    record CardOption(int installments, BigDecimal firstQuota, BigDecimal totalInterest, BigDecimal totalPaid, List<CardPurchase.Quota> quotas) {}
    record RateOption(@NotNull @Size(max = 60) String name, @NotNull @Valid Rate rate, @Min(1) @Max(600) int months, @PositiveOrZero BigDecimal costs) {}
    record CompareRequest(@NotNull @Positive @Digits(integer = 15, fraction = 2) BigDecimal amount, @NotEmpty @Size(max = 6) List<@Valid RateOption> options) {}
    record CompareRow(String name, BigDecimal effectiveAnnual, BigDecimal installment, BigDecimal totalInterest, BigDecimal costs, BigDecimal total) {}
    record DebtInput(@NotNull @Positive BigDecimal balance, @NotNull @Valid Rate rate, @NotNull @Positive BigDecimal installment) {}
    record ConsolidationRequest(@NotEmpty @Size(max = 20) List<@Valid DebtInput> debts, @NotNull @Valid Rate rate, @Min(1) @Max(600) int months, @PositiveOrZero BigDecimal costs) {}
    record CapacityRequest(@NotNull @PositiveOrZero BigDecimal income, @NotNull @PositiveOrZero BigDecimal debtPayments, @NotNull @PositiveOrZero BigDecimal commitments,
                           @NotNull @DecimalMin("1") @DecimalMax("100") BigDecimal limitPercent, @NotNull @Valid Rate rate, @Min(1) @Max(600) int months) {}
    record SavingsRequest(@NotNull @PositiveOrZero BigDecimal initial, @NotNull @PositiveOrZero BigDecimal monthly, @NotNull @Valid Rate rate, @Min(1) @Max(600) int months, @Positive BigDecimal target) {}
    record SavingsResult(Planning.Savings savings, Integer monthsToGoal, BigDecimal requiredMonthly) {}
    record ScenarioRequest(@NotNull @DecimalMin("-100") @DecimalMax("500") BigDecimal incomePercent, @NotNull @DecimalMin("-100") @DecimalMax("500") BigDecimal expensePercent,
                           @PositiveOrZero BigDecimal oneTimeExpense, @Min(15) @Max(365) int days) {}
    record ScenarioResult(CashFlow.Projection base, CashFlow.Projection scenario) {}

    private final Access access;
    private final CashFlowService cashFlow;

    SimulatorController(Access access, CashFlowService cashFlow) { this.access = access; this.cashFlow = cashFlow; }

    @PostMapping("/simulators/prepayment") PrepaymentResult prepayment(@Valid @RequestBody Prepayment r) {
        BigDecimal rate = r.rate().monthly(), insurance = Money.orZero(r.insurance());
        LocalDate next = LocalDate.now().plusMonths(1);
        var first = new Amortization.Calendar(next, r.paymentDay() == null ? next.getDayOfMonth() : r.paymentDay(), r.dayCount() == null ? Rates.DayCount.MONTH : r.dayCount());
        Map<Integer, BigDecimal> extras = new HashMap<>();
        if (r.monthlyExtra() != null && r.monthlyExtra().signum() > 0) for (int n = 1; n <= r.months(); n++) extras.put(n, r.monthlyExtra());
        if (r.extras() != null) r.extras().forEach(e -> extras.merge(e.month(), e.amount(), BigDecimal::add));
        var base = Amortization.plan(r.balance(), rate, r.months(), r.installment(), insurance, first, Map.of(), Amortization.Extra.REDUCE_TERM);
        var term = Amortization.plan(r.balance(), rate, r.months(), r.installment(), insurance, first, extras, Amortization.Extra.REDUCE_TERM);
        var quota = Amortization.plan(r.balance(), rate, r.months(), r.installment(), insurance, first, extras, Amortization.Extra.REDUCE_INSTALLMENT);
        return new PrepaymentResult(rate.multiply(Money.HUNDRED).setScale(4, java.math.RoundingMode.HALF_UP), scenario(base, base), scenario(term, base), scenario(quota, base), base.rows(), term.rows(), quota.rows());
    }

    /** La cuota mostrada es la segunda cuando existe, para reflejar el recálculo tras el primer abono. */
    private static Scenario scenario(Amortization.Plan p, Amortization.Plan base) {
        var row = p.rows().get(Math.min(1, p.rows().size() - 1));
        return new Scenario(row.installment(), p.months(), p.totalInterest(), p.totalPaid(), p.endDate(), base.totalInterest().subtract(p.totalInterest()), base.months() - p.months());
    }

    @PostMapping("/simulators/card-purchase") List<CardOption> card(@Valid @RequestBody CardRequest r) {
        return r.installments().stream().distinct().sorted().map(n -> {
            var p = CardPurchase.plan(r.amount(), r.rate().monthly(), n);
            return new CardOption(n, p.quotas().getFirst().total(), p.totalInterest(), p.totalPaid(), p.quotas());
        }).toList();
    }

    @PostMapping("/simulators/compare-rates") List<CompareRow> compare(@Valid @RequestBody CompareRequest r) {
        return r.options().stream().map(o -> {
            var p = Amortization.plan(r.amount(), o.rate().monthly(), o.months(), null, Money.ZERO, LocalDate.EPOCH, Map.of(), Amortization.Extra.REDUCE_TERM);
            BigDecimal costs = Money.orZero(o.costs());
            return new CompareRow(o.name(), Rates.effectiveAnnualPercent(o.rate().monthly()), p.rows().getFirst().installment(), p.totalInterest(), costs, p.totalPaid().add(costs));
        }).toList();
    }

    @PostMapping("/simulators/consolidation") Planning.Consolidation consolidation(@Valid @RequestBody ConsolidationRequest r) {
        return Planning.consolidate(r.debts().stream().map(d -> new Planning.Debt(d.balance(), d.rate().monthly(), d.installment())).toList(), r.rate().monthly(), r.months(), Money.orZero(r.costs()));
    }

    @PostMapping("/simulators/debt-capacity") Planning.Capacity capacity(@Valid @RequestBody CapacityRequest r) {
        return Planning.capacity(r.income(), r.debtPayments(), r.commitments(), r.limitPercent(), r.rate().monthly(), r.months());
    }

    @PostMapping("/simulators/savings") SavingsResult savings(@Valid @RequestBody SavingsRequest r) {
        BigDecimal rate = r.rate().monthly();
        return new SavingsResult(Planning.savings(r.initial(), r.monthly(), rate, r.months()), r.target() == null ? null : Planning.monthsToGoal(r.initial(), r.target(), r.monthly(), rate),
                r.target() == null ? null : Planning.requiredMonthly(r.initial(), r.target(), rate, r.months()));
    }

    /** Aplica variaciones a la proyección real del hogar. Las cuotas de deuda no cambian. */
    @PostMapping("/households/{hid}/simulators/scenario") ScenarioResult scenario(@PathVariable UUID hid, @Valid @RequestBody ScenarioRequest r) {
        Member m = access.view(hid);
        var base = cashFlow.project(m, r.days()).projection();
        List<CashFlow.Event> events = new java.util.ArrayList<>(base.steps().stream().map(s -> new CashFlow.Event(s.date(), s.name(), s.kind(),
                switch (s.kind()) { case "INCOME" -> vary(s.amount(), r.incomePercent()); case "EXPENSE" -> vary(s.amount(), r.expensePercent()); default -> s.amount(); }, s.assumption())).toList());
        if (r.oneTimeExpense() != null && r.oneTimeExpense().signum() > 0) events.add(new CashFlow.Event(base.from(), "Gasto único del escenario", "EXPENSE", r.oneTimeExpense().negate(), "Supuesto"));
        return new ScenarioResult(base, CashFlow.project(base.opening(), base.from(), base.to(), events));
    }

    private static BigDecimal vary(BigDecimal amount, BigDecimal percent) { return Money.round(amount.add(amount.multiply(percent).divide(Money.HUNDRED, Money.MC))); }
}
