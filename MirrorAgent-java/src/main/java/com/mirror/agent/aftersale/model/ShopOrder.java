package com.mirror.agent.aftersale.model;

import java.time.LocalDateTime;

/**
 * 店铺真实订单快照（金额单位：分）
 */
public record ShopOrder(
        String orderNo,
        String merchantId,
        String buyerNick,
        String itemTitle,
        String itemCategory,
        int paidAmountFen,
        int refundedAmountFen,
        String orderStatus,
        String logisticsStatus,
        boolean unpacked,
        LocalDateTime paidAt,
        LocalDateTime deliveredAt
) {
    public int refundableAmountFen() {
        return Math.max(0, paidAmountFen - refundedAmountFen);
    }
}
