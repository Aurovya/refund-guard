package com.mirror.agent.aftersale.model;

/**
 * 售后编排执行或人工审批恢复后的统一返回视图
 */
public record AfterSaleProcessResult(
        AfterSaleTicket ticket,
        RefundRecord refundRecord,
        String customerReply,
        String status,
        String riskLevel,
        String riskReason,
        String hitClauseId,
        String hitClauseQuote
) {
}
