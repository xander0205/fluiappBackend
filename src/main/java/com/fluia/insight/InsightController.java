package com.fluia.insight;

import com.fluia.planning.CashFlowService;
import com.fluia.shared.Access;
import com.fluia.shared.ApiException;
import com.fluia.shared.Member;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Digits;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.PositiveOrZero;
import jakarta.validation.constraints.Size;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.YearMonth;
import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/households/{hid}")
class InsightController {
    record AssetRequest(@NotBlank @Size(max = 80) String name, @NotNull @Pattern(regexp = "PROPERTY|VEHICLE|INVESTMENT|OTHER") String kind, boolean isPrivate,
                        @NotNull @PositiveOrZero @Digits(integer = 15, fraction = 2) BigDecimal value, @NotNull LocalDate valuedOn) {}
    record Valuation(@NotNull @PositiveOrZero @Digits(integer = 15, fraction = 2) BigDecimal value, @NotNull LocalDate valuedOn) {}
    record Asset(UUID id, String name, String kind, boolean isPrivate, String ownerName, BigDecimal value, LocalDate valuedOn) {}
    record Report(List<InsightService.MonthFlow> monthly, List<InsightService.CategoryTotal> expenses, List<InsightService.CategoryTotal> incomes, List<InsightService.DebtMonth> debts) {}
    record TaxRule(String code, BigDecimal rate, LocalDate validFrom, LocalDate validTo, String source) {}
    record Notification(UUID id, String kind, String severity, String title, String body, OffsetDateTime readAt, OffsetDateTime createdAt) {}

    private final Access access;
    private final InsightService insight;
    private final CashFlowService cashFlow;
    private final NotificationService notifications;
    private final JdbcClient db;

    InsightController(Access access, InsightService insight, CashFlowService cashFlow, NotificationService notifications, JdbcClient db) {
        this.access = access; this.insight = insight; this.cashFlow = cashFlow; this.notifications = notifications; this.db = db;
    }

    private static void range(LocalDate from, LocalDate to) {
        if (to.isBefore(from) || from.plusYears(10).isBefore(to)) throw ApiException.invalid("El rango de fechas no es válido");
    }

    @GetMapping("/dashboard") InsightService.Dashboard dashboard(@PathVariable UUID hid, @RequestParam LocalDate from, @RequestParam LocalDate to) { range(from, to); return insight.dashboard(access.view(hid), from, to); }
    @GetMapping("/cashflow") CashFlowService.Result cashflow(@PathVariable UUID hid, @RequestParam(defaultValue = "30") int days, @RequestParam(defaultValue = "false") boolean budget) { return cashFlow.project(access.view(hid), Math.clamp(days, 1, 366), budget); }

    @GetMapping("/reports") Report report(@PathVariable UUID hid, @RequestParam YearMonth from, @RequestParam YearMonth to) {
        Member m = access.view(hid);
        range(from.atDay(1), to.atEndOfMonth());
        return new Report(insight.monthly(m, from, to), insight.categories(m, "EXPENSE", from.atDay(1), to.atEndOfMonth()), insight.categories(m, "INCOME", from.atDay(1), to.atEndOfMonth()), insight.debtPayments(m, from, to));
    }

    @GetMapping("/net-worth") List<InsightService.NetWorth> netWorth(@PathVariable UUID hid, @RequestParam(defaultValue = "12") int months) { return insight.netWorthHistory(access.view(hid), Math.clamp(months, 1, 36)); }

    @GetMapping("/assets") List<Asset> assets(@PathVariable UUID hid) {
        Member m = access.view(hid);
        return db.sql("""
                SELECT a.id,a.name,a.kind,a.is_private,u.full_name owner_name,v.value,v.valued_on FROM asset a JOIN app_user u ON u.id=a.owner_id
                CROSS JOIN LATERAL (SELECT value,valued_on FROM asset_valuation WHERE asset_id=a.id ORDER BY valued_on DESC LIMIT 1) v
                WHERE a.household_id=? AND NOT a.archived AND (NOT a.is_private OR a.owner_id=?) ORDER BY a.kind,lower(a.name)""").params(hid, m.userId()).query(Asset.class).list();
    }

    @PostMapping("/assets") @ResponseStatus(HttpStatus.CREATED) @Transactional public UUID asset(@PathVariable UUID hid, @Valid @RequestBody AssetRequest r) {
        Member m = access.edit(hid);
        UUID id = db.sql("INSERT INTO asset (household_id,owner_id,kind,name,is_private) VALUES (?,?,?,?,?) RETURNING id").params(hid, m.userId(), r.kind(), r.name().trim(), r.isPrivate()).query(UUID.class).single();
        value(m, id, new Valuation(r.value(), r.valuedOn()));
        return id;
    }

    @PostMapping("/assets/{id}/valuations") void valuation(@PathVariable UUID hid, @PathVariable UUID id, @Valid @RequestBody Valuation r) { value(access.edit(hid), id, r); }

    private void value(Member m, UUID id, Valuation r) {
        requireAsset(m, id);
        if (r.valuedOn().isAfter(m.today())) throw ApiException.invalid("La fecha del avalúo no puede ser futura");
        db.sql("INSERT INTO asset_valuation (asset_id,valued_on,value) VALUES (?,?,?) ON CONFLICT (asset_id,valued_on) DO UPDATE SET value=excluded.value").params(id, r.valuedOn(), r.value()).update();
    }

    @DeleteMapping("/assets/{id}") void archive(@PathVariable UUID hid, @PathVariable UUID id) {
        requireAsset(access.edit(hid), id);
        db.sql("UPDATE asset SET archived=true WHERE id=?").param(id).update();
    }

    private void requireAsset(Member m, UUID id) {
        db.sql("SELECT 1 FROM asset WHERE id=? AND household_id=? AND NOT archived AND (NOT is_private OR owner_id=?)").params(id, m.householdId(), m.userId()).query(Integer.class).optional().orElseThrow(() -> ApiException.notFound("ese bien"));
    }

    @GetMapping("/tax-rules") List<TaxRule> rules(@PathVariable UUID hid) { access.view(hid); return db.sql("SELECT code,rate,valid_from,valid_to,source FROM tax_rule ORDER BY code,valid_from DESC").query(TaxRule.class).list(); }

    @PostMapping("/notifications/refresh") List<Notification> refresh(@PathVariable UUID hid) {
        Member m = access.view(hid);
        notifications.refresh(m);
        return db.sql("SELECT id,kind,severity,title,body,read_at,created_at FROM notification WHERE user_id=? AND household_id=? ORDER BY read_at IS NOT NULL, created_at DESC LIMIT 60").params(m.userId(), hid).query(Notification.class).list();
    }

    @PostMapping("/notifications/read") void read(@PathVariable UUID hid) { db.sql("UPDATE notification SET read_at=now() WHERE user_id=? AND household_id=? AND read_at IS NULL").params(access.view(hid).userId(), hid).update(); }
}
