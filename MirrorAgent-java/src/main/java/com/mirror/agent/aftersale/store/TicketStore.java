package com.mirror.agent.aftersale.store;

import com.mirror.agent.aftersale.model.AfterSaleTicket;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Collectors;

@Repository
@RequiredArgsConstructor
public class TicketStore {

    private final JdbcTemplate jdbcTemplate;

    public AfterSaleTicket create(AfterSaleTicket ticket) {
        LocalDateTime now = ticket.createdAt() == null ? LocalDateTime.now() : ticket.createdAt();
        jdbcTemplate.update("""
                        INSERT INTO after_sale_tickets
                        (ticket_no, merchant_id, order_no, buyer_nick, status, reason_type,
                         issue_summary, customer_message, requested_amount_fen, approved_amount_fen,
                         hit_clause_id, hit_clause_quote, risk_level, risk_reason, ai_reply,
                         checkpoint_json, reviewer_id, reviewer_note, billed, version, created_at, updated_at, resolved_at)
                        VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 0, ?, ?, ?)
                        """,
                ticket.ticketNo(),
                ticket.merchantId(),
                ticket.orderNo(),
                ticket.buyerNick(),
                ticket.status(),
                ticket.reasonType(),
                ticket.issueSummary(),
                ticket.customerMessage(),
                ticket.requestedAmountFen(),
                ticket.approvedAmountFen(),
                ticket.hitClauseId(),
                ticket.hitClauseQuote(),
                ticket.riskLevel(),
                ticket.riskReason(),
                ticket.aiReply(),
                ticket.checkpointJson(),
                ticket.reviewerId(),
                ticket.reviewerNote(),
                ticket.billed() ? 1 : 0,
                Timestamp.valueOf(now),
                Timestamp.valueOf(now),
                ticket.resolvedAt() == null ? null : Timestamp.valueOf(ticket.resolvedAt()));
        return findTicket(ticket.merchantId(), ticket.ticketNo());
    }

    public AfterSaleTicket findTicket(String merchantId, String ticketNo) {
        List<AfterSaleTicket> rows = jdbcTemplate.query("""
                        SELECT * FROM after_sale_tickets
                        WHERE merchant_id = ? AND ticket_no = ?
                        """,
                (rs, rowNum) -> mapTicket(rs),
                merchantId, ticketNo);
        return rows.isEmpty() ? null : rows.getFirst();
    }

    public AfterSaleTicket findLatestBlockingTicketByOrder(String merchantId, String orderNo) {
        List<AfterSaleTicket> rows = jdbcTemplate.query("""
                        SELECT * FROM after_sale_tickets
                        WHERE merchant_id = ?
                          AND order_no = ?
                          AND status IN ('EVALUATING', 'AUTO_APPROVED', 'WAITING_APPROVAL', 'HUMAN_APPROVED', 'REFUNDED')
                        ORDER BY id DESC
                        LIMIT 1
                        """,
                (rs, rowNum) -> mapTicket(rs),
                merchantId, orderNo);
        return rows.isEmpty() ? null : rows.getFirst();
    }

    public List<AfterSaleTicket> listTickets(String merchantId, String statusFilter) {
        if (statusFilter == null || statusFilter.isBlank()) {
            return jdbcTemplate.query("""
                            SELECT * FROM after_sale_tickets
                            WHERE merchant_id = ?
                            ORDER BY id DESC
                            """,
                    (rs, rowNum) -> mapTicket(rs),
                    merchantId);
        }
        return jdbcTemplate.query("""
                        SELECT * FROM after_sale_tickets
                        WHERE merchant_id = ? AND status = ?
                        ORDER BY id DESC
                        """,
                (rs, rowNum) -> mapTicket(rs),
                merchantId, statusFilter.trim());
    }

    public boolean saveEvaluationOutcome(String merchantId,
                                         String ticketNo,
                                         int expectedVersion,
                                         String nextStatus,
                                         String reasonType,
                                         String issueSummary,
                                         int requestedAmountFen,
                                         int approvedAmountFen,
                                         String hitClauseId,
                                         String hitClauseQuote,
                                         String riskLevel,
                                         String riskReason,
                                         String aiReply,
                                         String checkpointJson,
                                         LocalDateTime resolvedAt) {
        int updated = jdbcTemplate.update("""
                        UPDATE after_sale_tickets
                        SET status = ?,
                            reason_type = ?,
                            issue_summary = ?,
                            requested_amount_fen = ?,
                            approved_amount_fen = ?,
                            hit_clause_id = ?,
                            hit_clause_quote = ?,
                            risk_level = ?,
                            risk_reason = ?,
                            ai_reply = ?,
                            checkpoint_json = ?,
                            resolved_at = ?,
                            version = version + 1,
                            updated_at = NOW()
                        WHERE merchant_id = ?
                          AND ticket_no = ?
                          AND version = ?
                        """,
                nextStatus,
                reasonType,
                issueSummary,
                requestedAmountFen,
                approvedAmountFen,
                hitClauseId,
                hitClauseQuote,
                riskLevel,
                riskReason,
                aiReply,
                checkpointJson,
                resolvedAt == null ? null : Timestamp.valueOf(resolvedAt),
                merchantId,
                ticketNo,
                expectedVersion);
        return updated == 1;
    }

    /**
     * 基于乐观版本号 + 允许前置状态的 CAS 状态跃迁（防并发重复审批或重复退款）。
     */
    public boolean casTransitionStatus(String merchantId,
                                       String ticketNo,
                                       List<String> allowedFromStatuses,
                                       int expectedVersion,
                                       String targetStatus,
                                       int approvedAmountFen,
                                       String reviewerId,
                                       String reviewerNote,
                                       String aiReply,
                                       LocalDateTime resolvedAt) {
        if (allowedFromStatuses == null || allowedFromStatuses.isEmpty()) {
            return false;
        }
        String placeholders = allowedFromStatuses.stream().map(s -> "?").collect(Collectors.joining(", "));
        String sql = """
                UPDATE after_sale_tickets
                SET status = ?,
                    approved_amount_fen = ?,
                    reviewer_id = COALESCE(?, reviewer_id),
                    reviewer_note = COALESCE(?, reviewer_note),
                    ai_reply = COALESCE(?, ai_reply),
                    resolved_at = COALESCE(?, resolved_at),
                    version = version + 1,
                    updated_at = NOW()
                WHERE merchant_id = ?
                  AND ticket_no = ?
                  AND version = ?
                  AND status IN (""" + placeholders + ")";

        List<Object> params = new ArrayList<>();
        params.add(targetStatus);
        params.add(approvedAmountFen);
        params.add(reviewerId);
        params.add(reviewerNote);
        params.add(aiReply);
        params.add(resolvedAt == null ? null : Timestamp.valueOf(resolvedAt));
        params.add(merchantId);
        params.add(ticketNo);
        params.add(expectedVersion);
        params.addAll(allowedFromStatuses);

        int updated = jdbcTemplate.update(sql, params.toArray());
        return updated == 1;
    }

    private static AfterSaleTicket mapTicket(ResultSet rs) throws SQLException {
        Timestamp createdTs = rs.getTimestamp("created_at");
        Timestamp updatedTs = rs.getTimestamp("updated_at");
        Timestamp resolvedTs = rs.getTimestamp("resolved_at");
        return new AfterSaleTicket(
                rs.getString("ticket_no"),
                rs.getString("merchant_id"),
                rs.getString("order_no"),
                rs.getString("buyer_nick"),
                rs.getString("status"),
                rs.getString("reason_type"),
                rs.getString("issue_summary"),
                rs.getString("customer_message"),
                rs.getInt("requested_amount_fen"),
                rs.getInt("approved_amount_fen"),
                rs.getString("hit_clause_id"),
                rs.getString("hit_clause_quote"),
                rs.getString("risk_level"),
                rs.getString("risk_reason"),
                rs.getString("ai_reply"),
                rs.getString("checkpoint_json"),
                rs.getString("reviewer_id"),
                rs.getString("reviewer_note"),
                rs.getInt("billed") != 0,
                rs.getInt("version"),
                createdTs == null ? null : createdTs.toLocalDateTime(),
                updatedTs == null ? null : updatedTs.toLocalDateTime(),
                resolvedTs == null ? null : resolvedTs.toLocalDateTime()
        );
    }
}
