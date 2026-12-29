package com.mirror.agent.aftersale.model;

import java.time.LocalDateTime;

/**
 * 幂等退款执行流水
 */
public record RefundRecord(
        String refundNo,
        String ticketNo,
        String orderNo,
        String merchantId,
        int refundAmountFen,
        String status,
        String triggerMode,
        String idempotencyKey,
        LocalDateTime createdAt
) {
}
