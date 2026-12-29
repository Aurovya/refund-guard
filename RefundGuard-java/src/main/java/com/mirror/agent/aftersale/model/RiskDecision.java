package com.mirror.agent.aftersale.model;

/**
 * Java 确定性风控网关的最终裁决结果
 */
public record RiskDecision(
        String outcome,
        String riskLevel,
        int approvedAmountFen,
        String ruleCode,
        String reason,
        String finalReplyToCustomer
) {
    public static final String OUTCOME_AUTO_APPROVE = "AUTO_APPROVE";
    public static final String OUTCOME_NEED_HUMAN = "NEED_HUMAN_APPROVAL";
    public static final String OUTCOME_REJECT = "REJECT";
    public static final String OUTCOME_INQUIRE = "INQUIRE";
}
