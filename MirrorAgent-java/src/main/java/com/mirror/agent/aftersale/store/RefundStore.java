package com.mirror.agent.aftersale.store;

import com.mirror.agent.aftersale.model.RefundRecord;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.List;

@Repository
@RequiredArgsConstructor
public class RefundStore {

    private final JdbcTemplate jdbcTemplate;

    public RefundRecord findByIdempotencyKey(String idempotencyKey) {
        List<RefundRecord> rows = jdbcTemplate.query("""
                        SELECT refund_no, ticket_no, order_no, merchant_id, refund_amount_fen,
                               status, trigger_mode, idempotency_key, created_at
                        FROM refund_records
                        WHERE idempotency_key = ?
                        """,
                (rs, rowNum) -> mapRefund(rs),
                idempotencyKey);
        return rows.isEmpty() ? null : rows.getFirst();
    }

    public List<RefundRecord> listByMerchant(String merchantId) {
        return jdbcTemplate.query("""
                        SELECT refund_no, ticket_no, order_no, merchant_id, refund_amount_fen,
                               status, trigger_mode, idempotency_key, created_at
                        FROM refund_records
                        WHERE merchant_id = ?
                        ORDER BY id DESC
                        """,
                (rs, rowNum) -> mapRefund(rs),
                merchantId);
    }

    public void insert(RefundRecord record) {
        jdbcTemplate.update("""
                        INSERT INTO refund_records
                        (refund_no, ticket_no, order_no, merchant_id, refund_amount_fen,
                         status, trigger_mode, idempotency_key, created_at)
                        VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
                        """,
                record.refundNo(),
                record.ticketNo(),
                record.orderNo(),
                record.merchantId(),
                record.refundAmountFen(),
                record.status(),
                record.triggerMode(),
                record.idempotencyKey(),
                Timestamp.valueOf(record.createdAt() == null ? LocalDateTime.now() : record.createdAt()));
    }

    private static RefundRecord mapRefund(ResultSet rs) throws SQLException {
        Timestamp createdTs = rs.getTimestamp("created_at");
        return new RefundRecord(
                rs.getString("refund_no"),
                rs.getString("ticket_no"),
                rs.getString("order_no"),
                rs.getString("merchant_id"),
                rs.getInt("refund_amount_fen"),
                rs.getString("status"),
                rs.getString("trigger_mode"),
                rs.getString("idempotency_key"),
                createdTs == null ? null : createdTs.toLocalDateTime()
        );
    }
}
