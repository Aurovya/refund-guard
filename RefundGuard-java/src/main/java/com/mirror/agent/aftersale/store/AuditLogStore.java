package com.mirror.agent.aftersale.store;

import com.mirror.agent.aftersale.model.ToolAuditLog;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.List;

@Repository
@RequiredArgsConstructor
public class AuditLogStore {

    private final JdbcTemplate jdbcTemplate;

    public void append(String ticketNo,
                       String merchantId,
                       String stepType,
                       String inputJson,
                       String outputJson,
                       String decision) {
        jdbcTemplate.update("""
                        INSERT INTO tool_audit_logs
                        (ticket_no, merchant_id, step_type, input_json, output_json, decision, created_at)
                        VALUES (?, ?, ?, ?, ?, ?, ?)
                        """,
                ticketNo,
                merchantId,
                stepType,
                inputJson,
                outputJson,
                decision == null ? "" : decision,
                Timestamp.valueOf(LocalDateTime.now()));
    }

    public List<ToolAuditLog> listByTicket(String merchantId, String ticketNo) {
        return jdbcTemplate.query("""
                        SELECT id, ticket_no, merchant_id, step_type, input_json, output_json, decision, created_at
                        FROM tool_audit_logs
                        WHERE merchant_id = ? AND ticket_no = ?
                        ORDER BY id ASC
                        """,
                (rs, rowNum) -> {
                    Timestamp ts = rs.getTimestamp("created_at");
                    return new ToolAuditLog(
                            rs.getLong("id"),
                            rs.getString("ticket_no"),
                            rs.getString("merchant_id"),
                            rs.getString("step_type"),
                            rs.getString("input_json"),
                            rs.getString("output_json"),
                            rs.getString("decision"),
                            ts == null ? null : ts.toLocalDateTime()
                    );
                },
                merchantId, ticketNo);
    }
}
