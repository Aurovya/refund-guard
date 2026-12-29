package com.mirror.agent.aftersale.model;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

/**
 * 可持久化 JSON 序列化的工单 StateGraph Checkpoint 快照。
 * 当触发人工审批时完整落库并释放工作线程，审批后反序列化从断点继续执行。
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class TicketGraphState {
    private String ticketNo;
    private String merchantId;
    private String orderNo;
    private String buyerNick;
    private String customerMessage;
    private ShopOrder orderSnapshot;
    private MerchantRiskRule riskRuleSnapshot;
    @Builder.Default
    private List<PolicyClause> retrievedClauses = new ArrayList<>();
    private RefundProposal proposal;
    private RiskDecision riskDecision;
    private String hitClauseQuote;
    private LocalDateTime suspendedAt;
}
