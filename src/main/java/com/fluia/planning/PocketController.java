package com.fluia.planning;

import com.fluia.engine.Money;
import com.fluia.engine.Planning;
import com.fluia.ledger.AccountRepository;
import com.fluia.shared.Access;
import com.fluia.shared.ApiException;
import com.fluia.shared.Member;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Digits;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/households/{hid}/pockets")
class PocketController {
    private final Access access;
    private final PocketService service;

    PocketController(Access access, PocketService service) { this.access = access; this.service = service; }

    @GetMapping List<PocketService.View> list(@PathVariable UUID hid) { return service.list(access.view(hid)); }
    @PostMapping @ResponseStatus(HttpStatus.CREATED) UUID create(@PathVariable UUID hid, @Valid @RequestBody PocketService.Request r) { return service.create(access.edit(hid), r); }
    @PutMapping("/{id}") void update(@PathVariable UUID hid, @PathVariable UUID id, @Valid @RequestBody PocketService.Request r) { service.update(access.edit(hid), id, r); }
    @PostMapping("/{id}/archive") void archive(@PathVariable UUID hid, @PathVariable UUID id) { service.archive(access.edit(hid), id); }
    @GetMapping("/{id}/movements") List<PocketService.Movement> movements(@PathVariable UUID hid, @PathVariable UUID id) { return service.movements(access.view(hid), id); }
    @PostMapping("/{id}/movements") @ResponseStatus(HttpStatus.CREATED) void move(@PathVariable UUID hid, @PathVariable UUID id, @Valid @RequestBody PocketService.MoveRequest r) { service.move(access.edit(hid), id, r); }
}

/** Reservar no mueve dinero: solo reduce lo disponible de la cuenta. */
@Service
class PocketService {
    record Request(@NotBlank @Size(max = 80) String name, @NotNull @Pattern(regexp = "POCKET|GOAL") String kind, @NotNull UUID accountId,
                   @Positive @Digits(integer = 15, fraction = 2) BigDecimal targetAmount, LocalDate targetDate) {}
    record MoveRequest(@NotNull @Pattern(regexp = "IN|OUT") String direction, @NotNull @Positive @Digits(integer = 15, fraction = 2) BigDecimal amount, @Size(max = 200) String note) {}
    record Movement(UUID id, BigDecimal amount, LocalDate movedOn, String note, String author) {}
    record Raw(UUID id, String kind, String name, UUID accountId, String account, BigDecimal targetAmount, LocalDate targetDate, BigDecimal balance, BigDecimal recent, LocalDate firstMove) {}
    record View(UUID id, String kind, String name, UUID accountId, String account, BigDecimal targetAmount, LocalDate targetDate, BigDecimal balance, BigDecimal percent,
                BigDecimal monthlyAverage, YearMonth projected, BigDecimal requiredMonthly, String status) {}

    private static final String SELECT = """
            SELECT k.id,k.kind,k.name,k.account_id,a.name account,k.target_amount,k.target_date,coalesce(sum(m.amount),0) balance,
              coalesce(sum(m.amount) FILTER (WHERE m.moved_on > CAST(:today AS date) - 90),0) recent, min(m.moved_on) first_move
            FROM pocket k JOIN account a ON a.id=k.account_id LEFT JOIN pocket_movement m ON m.pocket_id=k.id
            WHERE k.household_id=:h AND NOT k.archived AND (NOT a.is_private OR a.owner_id=:uid)""";
    private static final String GROUP = " GROUP BY k.id,a.name ORDER BY k.kind,lower(k.name)";

    private final JdbcClient db;
    private final AccountRepository accounts;

    PocketService(JdbcClient db, AccountRepository accounts) { this.db = db; this.accounts = accounts; }

    List<View> list(Member m) { return bind(SELECT + GROUP, m).query(Raw.class).list().stream().map(r -> view(r, m.today())).toList(); }

    private JdbcClient.StatementSpec bind(String sql, Member m) { return db.sql(sql).param("h", m.householdId()).param("uid", m.userId()).param("today", m.today()); }

    private Raw get(Member m, UUID id) {
        return bind(SELECT + " AND k.id=:id" + GROUP, m).param("id", id).query(Raw.class).optional().orElseThrow(() -> ApiException.notFound("ese bolsillo"));
    }

    private static View view(Raw r, LocalDate today) {
        // Promedio de los últimos tres meses, o del tiempo transcurrido si es más reciente.
        BigDecimal average = Money.ZERO;
        if (r.firstMove() != null) {
            long months = Math.clamp(ChronoUnit.MONTHS.between(YearMonth.from(r.firstMove()), YearMonth.from(today)) + 1, 1, 3);
            average = r.recent().divide(BigDecimal.valueOf(months), 2, RoundingMode.HALF_UP);
        }
        YearMonth projected = null;
        BigDecimal required = null;
        String status = null;
        if (r.targetAmount() != null) {
            boolean reached = r.balance().compareTo(r.targetAmount()) >= 0;
            Integer months = Planning.monthsToGoal(r.balance(), r.targetAmount(), average, BigDecimal.ZERO);
            if (months != null) projected = YearMonth.from(today).plusMonths(months);
            if (r.targetDate() != null && !reached) {
                long left = ChronoUnit.MONTHS.between(YearMonth.from(today), YearMonth.from(r.targetDate()));
                if (left >= 1) required = Planning.requiredMonthly(r.balance(), r.targetAmount(), BigDecimal.ZERO, (int) left);
            }
            status = reached ? "REACHED" : r.targetDate() == null ? null : r.targetDate().isBefore(today) ? "OVERDUE"
                    : projected == null || projected.isAfter(YearMonth.from(r.targetDate())) ? "BEHIND" : "ON_TRACK";
        }
        return new View(r.id(), r.kind(), r.name(), r.accountId(), r.account(), r.targetAmount(), r.targetDate(), r.balance(), Money.percent(r.balance(), r.targetAmount()), average, projected, required, status);
    }

    @Transactional UUID create(Member m, Request r) {
        check(m, r);
        return db.sql("INSERT INTO pocket (household_id,account_id,kind,name,target_amount,target_date) VALUES (?,?,?,?,?,?) RETURNING id")
                .params(m.householdId(), r.accountId(), r.kind(), r.name().trim(), r.targetAmount(), r.targetDate()).query(UUID.class).single();
    }

    @Transactional void update(Member m, UUID id, Request r) {
        Raw old = get(m, id);
        check(m, r);
        if (!old.accountId().equals(r.accountId()) && old.balance().signum() != 0) throw ApiException.invalid("Retira el dinero reservado antes de cambiar la cuenta");
        db.sql("UPDATE pocket SET name=?,kind=?,account_id=?,target_amount=?,target_date=? WHERE id=?").params(r.name().trim(), r.kind(), r.accountId(), r.targetAmount(), r.targetDate(), id).update();
    }

    private void check(Member m, Request r) {
        var account = accounts.get(m, r.accountId());
        if (account.type().debt() || account.archived()) throw ApiException.invalid("Elige una cuenta de dinero activa");
        if (r.kind().equals("GOAL") && r.targetAmount() == null) throw ApiException.invalid("Una meta necesita un valor objetivo");
    }

    @Transactional void move(Member m, UUID id, MoveRequest r) {
        UUID account = get(m, id).accountId();
        accounts.lock(m, List.of(account));
        Raw pocket = get(m, id); // se relee con la cuenta bloqueada
        boolean in = r.direction().equals("IN");
        if (in && r.amount().compareTo(accounts.get(m, account).available()) > 0) throw ApiException.invalid("La cuenta no tiene ese dinero disponible para reservar");
        if (!in && r.amount().compareTo(pocket.balance()) > 0) throw ApiException.invalid("El bolsillo no tiene ese valor");
        db.sql("INSERT INTO pocket_movement (pocket_id,amount,moved_on,note,created_by) VALUES (?,?,?,?,?)").params(id, in ? r.amount() : r.amount().negate(), m.today(), r.note(), m.userId()).update();
    }

    @Transactional void archive(Member m, UUID id) {
        accounts.lock(m, List.of(get(m, id).accountId()));
        if (get(m, id).balance().signum() != 0) throw ApiException.invalid("Retira primero el dinero reservado");
        db.sql("UPDATE pocket SET archived=true WHERE id=?").param(id).update();
    }

    List<Movement> movements(Member m, UUID id) {
        get(m, id);
        return db.sql("SELECT m.id,m.amount,m.moved_on,m.note,u.full_name author FROM pocket_movement m JOIN app_user u ON u.id=m.created_by WHERE m.pocket_id=? ORDER BY m.created_at DESC").param(id).query(Movement.class).list();
    }
}
