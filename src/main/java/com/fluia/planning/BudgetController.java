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
import java.util.List;
import java.util.UUID;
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

    @GetMapping BudgetService.Month month(@PathVariable UUID hid, @RequestParam YearMonth month) { return service.month(access.view(hid), month); }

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
    record Row(UUID id, UUID categoryId, String category, UUID userId, String userName, BigDecimal amount, BigDecimal spent, BigDecimal remaining, BigDecimal percent,
               BigDecimal previousSpent, BigDecimal averageSpent, String status, String advice) {}
    record Month(YearMonth month, BigDecimal budgeted, BigDecimal spent, BigDecimal remaining, BigDecimal unbudgeted, List<Row> rows) {}

    private final JdbcClient db;

    BudgetService(JdbcClient db) { this.db = db; }

    void save(UUID hid, YearMonth month, UUID category, UUID user, BigDecimal amount) {
        String kind = db.sql("SELECT kind FROM category WHERE id=? AND household_id=?").params(category, hid).query(String.class).optional().orElseThrow(() -> ApiException.notFound("esa categoría"));
        if (!kind.equals("EXPENSE")) throw ApiException.invalid("El presupuesto se define sobre categorías de gasto");
        db.sql("INSERT INTO budget (household_id,month,category_id,user_id,amount) VALUES (:h,:m,:c,:u,:a) ON CONFLICT (household_id,month,category_id,user_id) DO UPDATE SET amount=excluded.amount")
                .param("h", hid).param("m", month.atDay(1)).param("c", category).param("u", user, java.sql.Types.OTHER).param("a", amount).update();
    }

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
        List<Row> rows = raw.stream().map(BudgetService::row).toList();
        // El total no repite: el presupuesto del hogar incluye los individuales, y el de un grupo incluye sus subcategorías.
        var household = raw.stream().filter(r -> r.userId() == null).map(Raw::categoryId).collect(java.util.stream.Collectors.toSet());
        BigDecimal budgeted = raw.stream().filter(r -> (r.userId() == null || !household.contains(r.categoryId())) && (r.parentId() == null || !household.contains(r.parentId())))
                .map(Raw::amount).reduce(Money.ZERO, BigDecimal::add);
        return new Month(month, budgeted, spentAll, budgeted.subtract(spentAll), unbudgeted, rows);
    }

    private static Row row(Raw r) {
        BigDecimal percent = Money.percent(r.spent(), r.amount()), average = r.average().setScale(2, RoundingMode.HALF_UP);
        String status = r.spent().compareTo(r.amount()) > 0 ? "EXCEEDED" : percent != null && percent.compareTo(new BigDecimal("80")) >= 0 ? "WARNING" : "OK";
        String advice = average.signum() > 0 && average.compareTo(r.amount().multiply(new BigDecimal("1.10"))) > 0 ? "Tu promedio de los tres meses anteriores fue mayor que este presupuesto." : null;
        return new Row(r.id(), r.categoryId(), r.category(), r.userId(), r.userName(), r.amount(), r.spent(), r.amount().subtract(r.spent()), percent, r.previous(), average, status, advice);
    }
}
