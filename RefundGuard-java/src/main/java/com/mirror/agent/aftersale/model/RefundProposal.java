package com.mirror.agent.aftersale.model;

/**
 * 大模型输出的只读结构化售后提案（无直接打款权限，必须经 RefundRiskGuard 独立裁决）
 */
public record RefundProposal(
        String action,
        String reasonType,
        int proposedAmountFen,
        String citedClauseId,
        String issueSummary,
        String customerReplyDraft
) {
    public static final String ACTION_APPROVE = "APPROVE_REFUND";
    public static final String ACTION_REJECT = "REJECT_REFUND";
    public static final String ACTION_INQUIRE = "NEED_MORE_INFO";
    public static final String ACTION_ESCALATE = "ESCALATE_HUMAN";
}
