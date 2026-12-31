package com.fluia.planning;

import com.fluia.engine.Money;
import com.fluia.shared.Access;
import com.fluia.shared.ApiException;
import com.fluia.shared.Member;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Digits;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.PositiveOrZero;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/households/{hid}/budgets")
class BudgetController {
    record Request(@NotNull YearMonth month, @NotNull UUID categoryId, UUID userId, @NotNull @PositiveOrZero @Digits(integer = 15, fraction = 2) BigDecimal amount) {}
    record Copy(@NotNull YearMonth from, @NotNull YearMonth to) {}

    private final Access access;
    private final BudgetService service;
    private final JdbcClient db;

    BudgetController(Access access, BudgetService service, JdbcClient db) { this.access = access; this.service = service; this.db = db; }

    @GetMapping BudgetService.Month month(@PathVariable UUID hid, @RequestParam YearMonth month) { return service.full(access.view(hid), month); }

    @PutMapping void save(@PathVariable UUID hid, @Valid @RequestBody Request r) {
        access.edit(hid);
        if (r.userId() != null) access.requireMember(hid, r.userId());
        service.save(hid, r.month(), r.categoryId(), r.userId(), r.amount());
    }

    @DeleteMapping("/{id}") void delete(@PathVariable UUID hid, @PathVariable UUID id) {
        access.edit(hid);
        db.sql("DELETE FROM budget WHERE id=? AND household_id=?").params(id, hid).update();
    }

    /** Copia lo que falte en el mes de destino; no reemplaza valores ya definidos. */
    @PostMapping("/copy") int copy(@PathVariable UUID hid, @Valid @RequestBody Copy r) {
        access.edit(hid);
        return db.sql("INSERT INTO budget (household_id,month,category_id,user_id,amount) SELECT household_id,?,category_id,user_id,amount FROM budget WHERE household_id=? AND month=? ON CONFLICT DO NOTHING")
                .params(r.to().atDay(1), hid, r.from().atDay(1)).update();
    }
}

@Service
class BudgetService {
    record Raw(UUID id, UUID categoryId, UUID parentId, String category, UUID userId, String userName, BigDecimal amount, BigDecimal spent, BigDecimal previous, BigDecimal average) {}
    /**
     * amount: lo definido o, si suman más, los recurrentes de la categoría. own: lo que definió la persona, null si la fila sale solo de los recurrentes.
     * counted: entra en el total; una subcategoría no se suma si su grupo ya tiene presupuesto.
     */
    record Row(UUID id, UUID categoryId, String category, UUID userId, String userName, BigDecimal amount, BigDecimal spent, BigDecimal remaining, BigDecimal percent,
               BigDecimal previousSpent, BigDecimal averageSpent, String status, String advice, BigDecimal own, BigDecimal fixed, List<String> includes, boolean counted) {}
    record Month(YearMonth month, BigDecimal budgeted, BigDecimal spent, BigDecimal remaining, BigDecimal unbudgeted, List<Row> rows) {}

    /** Lo que un recurrente de gasto suma en un mes. */
    record Fixed(UUID categoryId, String name, BigDecimal amount) {}
    private record Parent(UUID id, UUID parentId) {}

    private final JdbcClient db;
    private final RecurringService recurring;
    private final CommitmentBudget commitments;

    BudgetService(JdbcClient db, RecurringService recurring, CommitmentBudget commitments) { this.db = db; this.recurring = recurring; this.commitments = commitments; }

    void save(UUID hid, YearMonth month, UUID category, UUID user, BigDecimal amount) {
        String kind = db.sql("SELECT kind FROM category WHERE id=? AND household_id=?").params(category, hid).query(String.class).optional().orElseThrow(() -> ApiException.notFound("esa categoría"));
        if (!kind.equals("EXPENSE")) throw ApiException.invalid("El presupuesto se define sobre categorías de gasto");
        db.sql("INSERT INTO budget (household_id,month,category_id,user_id,amount) VALUES (:h,:m,:c,:u,:a) ON CONFLICT (household_id,month,category_id,user_id) DO UPDATE SET amount=excluded.amount")
                .param("h", hid).param("m", month.atDay(1)).param("c", category).param("u", user, java.sql.Types.OTHER).param("a", amount).update();
    }

    /** El presupuesto del mes con los recurrentes ya incluidos. */
    Month full(Member m, YearMonth month) { return full(m, month, fixed(month, recurring.list(m), commitments.saved(m, month.getYear()), commitments.payoffs(m)), parents(m)); }

    static List<Fixed> fixed(YearMonth month, List<RecurringService.Item> items, Map<UUID, BigDecimal[]> saved, Map<UUID, CommitmentBudget.Payoff> payoffs) {
        List<Fixed> result = new ArrayList<>();
        for (var r : items) if (r.kind() == RecurringService.Kind.EXPENSE) {
            BigDecimal amount = CommitmentBudget.of(r, month, saved, payoffs);
            if (amount != null && amount.signum() > 0) result.add(new Fixed(r.categoryId(), r.name(), amount));
        }
        return result;
    }

    Map<UUID, UUID> parents(Member m) {
        return db.sql("SELECT id,parent_id FROM category WHERE household_id=? AND parent_id IS NOT NULL").param(m.householdId()).query(Parent.class).list().stream().collect(Collectors.toMap(Parent::id, Parent::parentId));
    }

    Month full(Member m, YearMonth month, List<Fixed> fixed, Map<UUID, UUID> parents) {
        Month base = month(m, month);
        Set<UUID> household = base.rows().stream().filter(r -> r.userId() == null).map(Row::categoryId).collect(Collectors.toSet());
        List<Row> rows = new ArrayList<>();
        for (Row r : base.rows()) {
            var inside = r.userId() != null ? List.<Fixed>of() : fixed.stream().filter(f -> f.categoryId() != null && (f.categoryId().equals(r.categoryId()) || r.categoryId().equals(parents.get(f.categoryId())))).toList();
            rows.add(with(r, r.amount(), inside, r.counted()));
        }
        // Los recurrentes de categorías sin presupuesto entran por su valor.
        Map<UUID, List<Fixed>> alone = new LinkedHashMap<>();
        for (Fixed f : fixed) if (f.categoryId() == null || !household.contains(f.categoryId()) && !household.contains(parents.get(f.categoryId()))) alone.computeIfAbsent(f.categoryId(), k -> new ArrayList<>()).add(f);
        BigDecimal covered = Money.ZERO;
        for (var e : alone.entrySet()) {
            // Lo presupuestado para cada persona en esa categoría ya cubre parte.
            BigDecimal people = base.rows().stream().filter(r -> r.userId() != null && r.categoryId().equals(e.getKey())).map(Row::amount).reduce(Money.ZERO, BigDecimal::add);
            BigDecimal amount = total(e.getValue()).subtract(people);
            if (amount.signum() <= 0) continue;
            Row r = row(people.signum() > 0 ? new Raw(null, e.getKey(), null, name(e.getKey()), null, null, amount, Money.ZERO, Money.ZERO, Money.ZERO) : direct(m, month, e.getKey(), amount), true);
            covered = covered.add(r.spent());
            rows.add(new Row(null, r.categoryId(), r.category(), null, null, amount, r.spent(), r.remaining(), r.percent(), r.previousSpent(), r.averageSpent(), r.spent().compareTo(amount) > 0 ? "EXCEEDED" : "OK", null, null, amount, names(e.getValue()), true));
        }
        rows.sort(Comparator.comparing(Row::category, String.CASE_INSENSITIVE_ORDER));
        BigDecimal budgeted = rows.stream().filter(Row::counted).map(Row::amount).reduce(Money.ZERO, BigDecimal::add);
        return new Month(month, budgeted, base.spent(), budgeted.subtract(base.spent()), base.unbudgeted().subtract(covered).max(Money.ZERO), rows);
    }

    private static BigDecimal total(List<Fixed> list) { return list.stream().map(Fixed::amount).reduce(Money.ZERO, BigDecimal::add); }
    private static List<String> names(List<Fixed> list) { return list.stream().map(Fixed::name).toList(); }
    private String name(UUID category) { return category == null ? "Sin categoría" : db.sql("SELECT name FROM category WHERE id=?").param(category).query(String.class).single(); }

    private static Row with(Row r, BigDecimal own, List<Fixed> inside, boolean counted) {
        BigDecimal fixed = total(inside), amount = own.max(fixed), percent = Money.percent(r.spent(), amount);
        String status = r.spent().compareTo(amount) > 0 ? "EXCEEDED" : amount.compareTo(fixed) != 0 && percent != null && percent.compareTo(new BigDecimal("80")) >= 0 ? "WARNING" : "OK";
        return new Row(r.id(), r.categoryId(), r.category(), r.userId(), r.userName(), amount, r.spent(), amount.subtract(r.spent()), percent, r.previousSpent(), r.averageSpent(), status,
                amount.compareTo(own) > 0 ? null : r.advice(), own, fixed, names(inside), counted);
    }

    /** Lo gastado directamente en una categoría, sin sus subcategorías. */
    private Raw direct(Member m, YearMonth month, UUID category, BigDecimal amount) {
        record Spent(BigDecimal spent, BigDecimal previous, BigDecimal average) {}
        Spent s = db.sql("""
                SELECT coalesce(sum(r.amount) FILTER (WHERE r.effective_date>=:s),0) spent,
                  coalesce(sum(r.amount) FILTER (WHERE r.effective_date<:s AND r.effective_date>=CAST(:s AS date) - interval '1 month'),0) previous,
                  coalesce(sum(r.amount) FILTER (WHERE r.effective_date<:s),0)/3 average
                FROM v_result r JOIN account a ON a.id=r.account_id WHERE r.household_id=:h AND r.kind='EXPENSE' AND (NOT a.is_private OR a.owner_id=:uid) AND r.category_id IS NOT DISTINCT FROM :c
                  AND r.effective_date>=CAST(:s AS date) - interval '3 months' AND r.effective_date<CAST(:s AS date) + interval '1 month'""")
                .param("h", m.householdId()).param("uid", m.userId()).param("s", month.atDay(1)).param("c", category, java.sql.Types.OTHER).query(Spent.class).single();
        return new Raw(null, category, null, name(category), null, null, amount, s.spent(), s.previous(), s.average());
    }

    /** Solo lo que definió la persona, sin recurrentes. Lo usan los avisos y el flujo de caja, que ya cuentan los recurrentes aparte. */
    Month month(Member m, YearMonth month) {
        LocalDate start = month.atDay(1);
        // El gasto incluye subcategorías y solo cuentas visibles para quien consulta.
        String visible = """
                WITH res AS (SELECT r.amount,r.effective_date,r.responsible_id,r.category_id,coalesce(c.parent_id,c.id) root FROM v_result r
                  JOIN account a ON a.id=r.account_id LEFT JOIN category c ON c.id=r.category_id
                  WHERE r.household_id=:h AND r.kind='EXPENSE' AND (NOT a.is_private OR a.owner_id=:uid) AND r.effective_date>=CAST(:s AS date) - interval '3 months' AND r.effective_date<CAST(:s AS date) + interval '1 month') """;
        List<Raw> raw = db.sql(visible + """
                SELECT b.id,b.category_id,c.parent_id,c.name category,b.user_id,u.full_name user_name,b.amount,x.spent,x.previous,x.average FROM budget b
                JOIN category c ON c.id=b.category_id LEFT JOIN app_user u ON u.id=b.user_id
                CROSS JOIN LATERAL (SELECT coalesce(sum(r.amount) FILTER (WHERE r.effective_date>=:s),0) spent,
                    coalesce(sum(r.amount) FILTER (WHERE r.effective_date<:s AND r.effective_date>=CAST(:s AS date) - interval '1 month'),0) previous,
                    coalesce(sum(r.amount) FILTER (WHERE r.effective_date<:s),0)/3 average FROM res r
                  WHERE (r.category_id=b.category_id OR r.root=b.category_id) AND (b.user_id IS NULL OR r.responsible_id=b.user_id)) x
                WHERE b.household_id=:h AND b.month=:s ORDER BY lower(c.name), u.full_name NULLS FIRST""")
                .param("h", m.householdId()).param("uid", m.userId()).param("s", start).query(Raw.class).list();
        BigDecimal spentAll = db.sql(visible + "SELECT coalesce(sum(amount),0) FROM res WHERE effective_date>=:s").param("h", m.householdId()).param("uid", m.userId()).param("s", start).query(BigDecimal.class).single();
        BigDecimal unbudgeted = db.sql(visible + """
                SELECT coalesce(sum(r.amount),0) FROM res r WHERE r.effective_date>=:s AND NOT EXISTS (SELECT 1 FROM budget b
                  WHERE b.household_id=:h AND b.month=:s AND (b.category_id=r.category_id OR b.category_id=r.root) AND (b.user_id IS NULL OR b.user_id=r.responsible_id))""")
                .param("h", m.householdId()).param("uid", m.userId()).param("s", start).query(BigDecimal.class).single();
        // El total no repite: el presupuesto del hogar incluye los individuales, y el de un grupo incluye sus subcategorías.
        var household = raw.stream().filter(r -> r.userId() == null).map(Raw::categoryId).collect(java.util.stream.Collectors.toSet());
        List<Row> rows = raw.stream().map(r -> row(r, (r.userId() == null || !household.contains(r.categoryId())) && (r.parentId() == null || !household.contains(r.parentId())))).toList();
        BigDecimal budgeted = rows.stream().filter(Row::counted).map(Row::amount).reduce(Money.ZERO, BigDecimal::add);
        return new Month(month, budgeted, spentAll, budgeted.subtract(spentAll), unbudgeted, rows);
    }

    private static Row row(Raw r, boolean counted) {
        BigDecimal percent = Money.percent(r.spent(), r.amount()), average = r.average().setScale(2, RoundingMode.HALF_UP);
        String status = r.spent().compareTo(r.amount()) > 0 ? "EXCEEDED" : percent != null && percent.compareTo(new BigDecimal("80")) >= 0 ? "WARNING" : "OK";
        String advice = average.signum() > 0 && average.compareTo(r.amount().multiply(new BigDecimal("1.10"))) > 0 ? "Tu promedio de los tres meses anteriores fue mayor que este presupuesto." : null;
        return new Row(r.id(), r.categoryId(), r.category(), r.userId(), r.userName(), r.amount(), r.spent(), r.amount().subtract(r.spent()), percent, r.previous(), average, status, advice, r.amount(), Money.ZERO, List.of(), counted);
    }
}
