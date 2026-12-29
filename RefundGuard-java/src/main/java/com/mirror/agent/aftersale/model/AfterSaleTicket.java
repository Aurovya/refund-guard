package com.mirror.agent.aftersale.model;

import java.time.LocalDateTime;

/**
 * 售后工单主记录（含乐观锁 version 与 Checkpoint JSON 快照）
 */
public record AfterSaleTicket(
        String ticketNo,
        String merchantId,
        String orderNo,
        String buyerNick,
        String status,
        String reasonType,
        String issueSummary,
        String customerMessage,
        int requestedAmountFen,
        int approvedAmountFen,
        String hitClauseId,
        String hitClauseQuote,
        String riskLevel,
        String riskReason,
        String aiReply,
        String checkpointJson,
        String reviewerId,
        String reviewerNote,
        boolean billed,
        int version,
        LocalDateTime createdAt,
        LocalDateTime updatedAt,
        LocalDateTime resolvedAt
) {
    public static final String STATUS_OPEN = "OPEN";
    public static final String STATUS_INQUIRING = "INQUIRING";
    public static final String STATUS_EVALUATING = "EVALUATING";
    public static final String STATUS_AUTO_APPROVED = "AUTO_APPROVED";
    public static final String STATUS_WAITING_APPROVAL = "WAITING_APPROVAL";
    public static final String STATUS_HUMAN_APPROVED = "HUMAN_APPROVED";
    public static final String STATUS_REFUNDED = "REFUNDED";
    public static final String STATUS_REJECTED = "REJECTED";
}
