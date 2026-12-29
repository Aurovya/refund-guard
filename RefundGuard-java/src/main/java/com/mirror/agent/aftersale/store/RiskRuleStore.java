package com.mirror.agent.aftersale.store;

import com.mirror.agent.aftersale.model.MerchantRiskRule;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Timestamp;
import java.time.LocalDateTime;

@Repository
@RequiredArgsConstructor
public class RiskRuleStore {

    private final JdbcTemplate jdbcTemplate;

    @Transactional
    public MerchantRiskRule getOrInit(String merchantId) {
        jdbcTemplate.update("""
                INSERT IGNORE INTO merchant_risk_rules
                (merchant_id, auto_refund_limit_fen, max_after_sale_days, require_clause_citation, block_unpacked_non_quality)
                VALUES (?, 20000, 7, 1, 1)
                """, merchantId);
        return jdbcTemplate.queryForObject("""
                        SELECT merchant_id, auto_refund_limit_fen, max_after_sale_days,
                               require_clause_citation, block_unpacked_non_quality, updated_at
                        FROM merchant_risk_rules
                        WHERE merchant_id = ?
                        """,
                (rs, rowNum) -> {
                    Timestamp ts = rs.getTimestamp("updated_at");
                    return new MerchantRiskRule(
                            rs.getString("merchant_id"),
                            rs.getInt("auto_refund_limit_fen"),
                            rs.getInt("max_after_sale_days"),
                            rs.getInt("require_clause_citation") != 0,
                            rs.getInt("block_unpacked_non_quality") != 0,
                            ts == null ? LocalDateTime.now() : ts.toLocalDateTime()
                    );
                },
                merchantId);
    }

    @Transactional
    public MerchantRiskRule upsert(MerchantRiskRule rule) {
        int limitFen = Math.max(0, rule.autoRefundLimitFen());
        int maxDays = Math.max(1, rule.maxAfterSaleDays());
        jdbcTemplate.update("""
                        INSERT INTO merchant_risk_rules
                        (merchant_id, auto_refund_limit_fen, max_after_sale_days, require_clause_citation, block_unpacked_non_quality, updated_at)
                        VALUES (?, ?, ?, ?, ?, NOW())
                        ON DUPLICATE KEY UPDATE
                        auto_refund_limit_fen = VALUES(auto_refund_limit_fen),
                        max_after_sale_days = VALUES(max_after_sale_days),
                        require_clause_citation = VALUES(require_clause_citation),
                        block_unpacked_non_quality = VALUES(block_unpacked_non_quality),
                        updated_at = NOW()
                        """,
                rule.merchantId(),
                limitFen,
                maxDays,
                rule.requireClauseCitation() ? 1 : 0,
                rule.blockUnpackedNonQuality() ? 1 : 0);
        return getOrInit(rule.merchantId());
    }
}
