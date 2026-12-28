package com.fluia.ledger;

import com.fluia.shared.ApiException;
import com.fluia.shared.Member;
import java.math.BigDecimal;
import java.sql.Types;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
public class TxnQuery {
    public record Filter(LocalDate from, LocalDate to, UUID accountId, UUID categoryId, TxnService.Type type, String q) {}

    public record View(UUID id, TxnService.Type type, UUID fromAccountId, String fromAccount, UUID toAccountId, String toAccount, UUID categoryId, String category,
                       BigDecimal amount, BigDecimal interest, BigDecimal insurance, BigDecimal fees, LocalDate txnDate, LocalDate effectiveDate,
                       OffsetDateTime createdAt, String description, String notes, String tags, String nature, int installments, UUID responsibleId,
                       String responsible, UUID parentId, boolean reconciled, int attachments, boolean shared, BigDecimal lateInterest, boolean extraPayment) {}

    public record Page(List<View> items, long total, BigDecimal income, BigDecimal expense) {}

    /** Un movimiento se ve si alguna de sus cuentas es visible; la otra se muestra sin nombre. */
    private static final String FROM = " " + """
             FROM txn t LEFT JOIN account f ON f.id=t.from_account_id LEFT JOIN account d ON d.id=t.to_account_id
             LEFT JOIN category c ON c.id=t.category_id LEFT JOIN app_user r ON r.id=t.responsible_id
             WHERE t.household_id=:hid AND t.status='POSTED'
               AND ((f.id IS NOT NULL AND (NOT f.is_private OR f.owner_id=:uid)) OR (d.id IS NOT NULL AND (NOT d.is_private OR d.owner_id=:uid)))""";
    private static final String COLUMNS = """
            SELECT t.id,t.type,t.from_account_id,CASE WHEN f.is_private AND f.owner_id<>:uid THEN 'Cuenta privada' ELSE f.name END from_account,
              t.to_account_id,CASE WHEN d.is_private AND d.owner_id<>:uid THEN 'Cuenta privada' ELSE d.name END to_account,
              t.category_id,c.name category,t.amount,t.interest,t.insurance,t.fees,t.txn_date,t.effective_date,t.created_at,t.description,t.notes,
              array_to_string(t.tags,',') tags,t.nature,t.installments,t.responsible_id,r.full_name responsible,t.parent_id,t.reconciled,
              (SELECT count(*) FROM attachment x WHERE x.txn_id=t.id)::int attachments, EXISTS (SELECT 1 FROM expense_share s WHERE s.txn_id=t.id) shared,t.late_interest,t.extra_payment""";
    private static final String FILTER = " " + """
             AND (CAST(:from AS date) IS NULL OR t.effective_date>=:from) AND (CAST(:to AS date) IS NULL OR t.effective_date<=:to)
             AND (CAST(:acc AS uuid) IS NULL OR t.from_account_id=:acc OR t.to_account_id=:acc)
             AND (CAST(:cat AS uuid) IS NULL OR t.category_id=:cat OR c.parent_id=:cat) AND (CAST(:type AS text) IS NULL OR t.type=:type)
             AND (CAST(:q AS text) IS NULL OR strpos(lower(t.description || ' ' || coalesce(t.notes,'') || ' ' || array_to_string(t.tags,' ')), lower(:q))>0)""";

    private final JdbcClient db;

    TxnQuery(JdbcClient db) { this.db = db; }

    private JdbcClient.StatementSpec bind(String sql, Member m, Filter f) {
        return db.sql(sql).param("hid", m.householdId()).param("uid", m.userId()).param("from", f.from(), Types.DATE).param("to", f.to(), Types.DATE)
                .param("acc", f.accountId(), Types.OTHER).param("cat", f.categoryId(), Types.OTHER)
                .param("type", f.type() == null ? null : f.type().name(), Types.VARCHAR).param("q", f.q() == null || f.q().isBlank() ? null : f.q().trim(), Types.VARCHAR);
    }

    public Page page(Member m, Filter f, int page, int size) {
        record Sums(long total, BigDecimal income, BigDecimal expense) {}
        Sums s = bind("""
                SELECT count(*) total, coalesce(sum(t.amount) FILTER (WHERE t.type='INCOME'),0) income,
                  coalesce(sum(CASE t.type WHEN 'EXPENSE' THEN t.amount WHEN 'DEBT_PAYMENT' THEN t.interest+t.insurance+t.fees END),0) expense""" + FROM + FILTER, m, f)
                .query(Sums.class).single();
        var items = bind(COLUMNS + FROM + FILTER + " ORDER BY t.effective_date DESC, t.created_at DESC, t.id LIMIT :size OFFSET :offset", m, f)
                .param("size", size).param("offset", (long) page * size).query(View.class).list();
        return new Page(items, s.total(), s.income(), s.expense());
    }

    public List<View> all(Member m, Filter f) {
        return bind(COLUMNS + FROM + FILTER + " ORDER BY t.effective_date, t.created_at, t.id LIMIT 50000", m, f).query(View.class).list();
    }

    public View get(Member m, UUID id) {
        return db.sql(COLUMNS + FROM + " AND t.id=:id").param("hid", m.householdId()).param("uid", m.userId()).param("id", id).query(View.class).optional()
                .orElseThrow(() -> ApiException.notFound("ese movimiento"));
    }
}
