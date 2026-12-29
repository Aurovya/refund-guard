package com.mirror.agent.aftersale.model;

import java.time.LocalDateTime;

/**
 * 商家硬风控红线配置（金额单位统一为分）
 */
public record MerchantRiskRule(
        String merchantId,
        int autoRefundLimitFen,
        int maxAfterSaleDays,
        boolean requireClauseCitation,
        boolean blockUnpackedNonQuality,
        LocalDateTime updatedAt
) {
    public static MerchantRiskRule defaultFor(String merchantId) {
        return new MerchantRiskRule(merchantId, 20000, 7, true, true, LocalDateTime.now());
    }
}
