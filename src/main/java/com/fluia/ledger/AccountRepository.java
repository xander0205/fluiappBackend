package com.fluia.ledger;

import com.fluia.shared.ApiException;
import com.fluia.shared.Member;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
public class AccountRepository {
    private static final String SELECT = """
            SELECT a.id,a.name,a.type,a.institution,a.currency,a.opening_balance,a.opening_date,a.is_private,a.gmf_applies,a.archived,
              a.owner_id,u.full_name owner_name,a.version,
              CASE WHEN a.opening_date<=:asOf THEN a.opening_balance ELSE 0 END
                + coalesce((SELECT sum(p.delta) FROM v_posting p WHERE p.account_id=a.id AND p.effective_date<=:asOf),0) balance,
              coalesce((SELECT sum(m.amount) FROM pocket k JOIN pocket_movement m ON m.pocket_id=k.id
                         WHERE k.account_id=a.id AND m.moved_on<=:asOf),0) reserved,
              c.credit_limit,c.cut_day,c.due_day,c.annual_rate,c.monthly_fee,c.planned_payment,
              coalesce(l.loan_type_id::text,l.loan_type) loan_type,l.rate,l.rate_type,l.remaining_installments,l.installment,l.insurance,l.payment_day,l.original_amount,l.start_date,
              (SELECT count(*) FROM txn t WHERE t.to_account_id=a.id AND t.status='POSTED' AND t.type='DEBT_PAYMENT'
                 AND NOT t.extra_payment AND (t.interest>0 OR l.rate=0))::int regular_payments,
              (SELECT max(t.effective_date) FROM txn t WHERE t.to_account_id=a.id AND t.status='POSTED' AND t.type='DEBT_PAYMENT'
                 AND NOT t.extra_payment AND (a.type='CREDIT_CARD' OR t.interest>0 OR l.rate=0)) last_payment,
              s.cut_date statement_cut,s.due_date statement_due,s.total statement_total,s.minimum statement_minimum,
              coalesce((SELECT sum(t.amount) FROM txn t WHERE t.to_account_id=a.id AND t.status='POSTED' AND t.type='DEBT_PAYMENT' AND t.effective_date>s.cut_date),0) statement_paid,
              coalesce(lt.name,lc.name) loan_type_name,l.agreed_installments,l.last_digits,l.rate_behavior,l.day_count
            FROM account a JOIN app_user u ON u.id=a.owner_id
            LEFT JOIN card_detail c ON c.account_id=a.id LEFT JOIN loan_detail l ON l.account_id=a.id
            LEFT JOIN loan_type_catalog lc ON lc.code=l.loan_type
            LEFT JOIN loan_type lt ON lt.household_id=a.household_id AND (lt.id=l.loan_type_id OR l.loan_type_id IS NULL AND lt.catalog_code=l.loan_type)
            LEFT JOIN LATERAL (SELECT * FROM card_statement x WHERE x.account_id=a.id ORDER BY x.cut_date DESC LIMIT 1) s ON true
            WHERE a.household_id=:hid AND (NOT a.is_private OR a.owner_id=:uid)""";

    private final JdbcClient db;

    AccountRepository(JdbcClient db) { this.db = db; }

    public List<AccountRow> list(Member m, LocalDate asOf) {
        return db.sql(SELECT + " ORDER BY a.archived, a.type, lower(a.name)").param("hid", m.householdId()).param("uid", m.userId())
                .param("asOf", asOf).query(AccountRow.class).list();
    }

    public List<AccountRow> active(Member m) { return list(m, m.today()).stream().filter(a -> !a.archived()).toList(); }

    public AccountRow get(Member m, UUID id) {
        return db.sql(SELECT + " AND a.id=:id").param("hid", m.householdId()).param("uid", m.userId()).param("asOf", m.today())
                .param("id", id).query(AccountRow.class).optional().orElseThrow(() -> ApiException.notFound("esa cuenta"));
    }

    /** Serializa las operaciones sobre las mismas cuentas. El orden por id evita bloqueos cruzados. */
    public void lock(Member m, List<UUID> ids) {
        if (ids.isEmpty()) return;
        db.sql("SELECT id FROM account WHERE household_id=:hid AND id IN (:ids) ORDER BY id FOR UPDATE")
                .param("hid", m.householdId()).param("ids", ids).query(UUID.class).list();
    }
}
