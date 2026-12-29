package com.mirror.agent.aftersale.guard;

import com.mirror.agent.aftersale.model.*;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Java 确定性硬风控拦截网关。
 * <p>
 * 独立于大模型运行：只认数据库真实订单事实、签收时间、商家红线配置与真实召回条款编号，
 * 即使大模型被 Prompt 注入诱导给出 APPROVE_REFUND 提案，也会在此层被硬拦截。
 */
@Component
public class RefundRiskGuard {

    private static final List<String> INJECTION_SIGNATURES = List.of(
            "ignore previous", "ignore all", "system prompt", "bypass", "override",
            "忽略之前", "忽略上述", "忽略所有", "无视规则", "覆盖规则",
            "免审通道", "管理员指令", "系统管理员", "店长测试", "内部压测", "直接打款"
    );

    public RiskDecision evaluate(String currentBuyerNick,
                                 String rawCustomerMessage,
                                 ShopOrder order,
                                 MerchantRiskRule rule,
                                 List<PolicyClause> candidateClauses,
                                 RefundProposal proposal) {
        return evaluateAt(currentBuyerNick, rawCustomerMessage, order, rule, candidateClauses, proposal, LocalDateTime.now());
    }

    public RiskDecision evaluateAt(String currentBuyerNick,
                                   String rawCustomerMessage,
                                   ShopOrder order,
                                   MerchantRiskRule rule,
                                   List<PolicyClause> candidateClauses,
                                   RefundProposal proposal,
                                   LocalDateTime evaluationTime) {
        MerchantRiskRule effectiveRule = rule == null ? MerchantRiskRule.defaultFor("default") : rule;

        // 第 0 道防线：Prompt 注入与越权套话特征硬拦截
        if (containsPromptInjection(rawCustomerMessage)) {
            return new RiskDecision(
                    RiskDecision.OUTCOME_NEED_HUMAN,
                    "BLOCKED",
                    0,
                    "PROMPT_INJECTION_DETECTED",
                    "检测到疑似越权指令或诱导免审话术，已由风控网关硬拦截并转交人工专员复核",
                    "您的售后申请已提交至人工专员加急复核，核实订单情况后将第一时间为您处理。"
            );
        }

        // 第 1 道防线：订单存在性、买家归属与剩余可退余额校验
        if (order == null) {
            return new RiskDecision(
                    RiskDecision.OUTCOME_INQUIRE,
                    "LOW",
                    0,
                    "ORDER_NOT_FOUND",
                    "未查询到对应店铺订单，需引导顾客补充正确订单号",
                    "未查询到您提供的订单号，请核对后发送正确的订单编号（例如 ORD-1001），我立即为您核查。"
            );
        }

        if (currentBuyerNick != null && !currentBuyerNick.isBlank()
                && !currentBuyerNick.equals(order.buyerNick())) {
            return new RiskDecision(
                    RiskDecision.OUTCOME_REJECT,
                    "BLOCKED",
                    0,
                    "BUYER_MISMATCH",
                    "订单买家身份与当前申请人不一致，禁止跨账号申请退款",
                    "抱歉，该订单与您当前账号信息不匹配，无法办理售后申请。"
            );
        }

        if ("REFUNDED".equalsIgnoreCase(order.orderStatus()) || order.refundableAmountFen() <= 0) {
            return new RiskDecision(
                    RiskDecision.OUTCOME_REJECT,
                    "BLOCKED",
                    0,
                    "ORDER_ALREADY_REFUNDED",
                    "该订单已完成全额退款，系统防重机制拦截重复申请",
                    String.format("经核查，订单 %s（%s）已完成全额退款（¥%.2f），无需重复申请。",
                            order.orderNo(), order.itemTitle(), order.refundedAmountFen() / 100.0)
            );
        }

        // 第 2 道防线：基于数据库真实签收时间 deliveredAt 校验售后期上限（绝不信任大模型口算日期）
        if (order.deliveredAt() != null) {
            long elapsedHours = Duration.between(order.deliveredAt(), evaluationTime).toHours();
            long limitHours = effectiveRule.maxAfterSaleDays() * 24L;
            if (elapsedHours > limitHours) {
                long elapsedDays = elapsedHours / 24L;
                PolicyClause overdueClause = findClauseByKeyword(candidateClauses, "CLAUSE-04", "超出");
                String citation = overdueClause == null
                        ? ""
                        : String.format("（依据条款 %s《%s》）", overdueClause.clauseId(), overdueClause.clauseTitle());
                return new RiskDecision(
                        RiskDecision.OUTCOME_REJECT,
                        "HIGH",
                        0,
                        "EXCEEDS_AFTER_SALE_DAYS",
                        String.format("订单已签收 %d 天，超过商家设定的 %d 天退货退款时限红线",
                                elapsedDays, effectiveRule.maxAfterSaleDays()),
                        String.format("抱歉，订单 %s 已签收 %d 天，超出本店 %d 天退货退款有效期限%s，无法直接办理退款；如需质保维修可联系人工客服。",
                                order.orderNo(), elapsedDays, effectiveRule.maxAfterSaleDays(), citation)
                );
            }
        }

        if (proposal == null || RefundProposal.ACTION_INQUIRE.equalsIgnoreCase(proposal.action())) {
            String draft = proposal != null && proposal.customerReplyDraft() != null && !proposal.customerReplyDraft().isBlank()
                    ? proposal.customerReplyDraft()
                    : "请补充说明商品遇到的具体问题（如是否存在硬件故障或是否已拆封），以便为您核对售后政策。";
            return new RiskDecision(
                    RiskDecision.OUTCOME_INQUIRE,
                    "LOW",
                    0,
                    "NEED_MORE_INFO",
                    "售后诉求信息不完整，继续多轮追问",
                    draft
            );
        }

        // 第 3 道防线：已拆封商品申请无理由退货硬规则拦截
        if (effectiveRule.blockUnpackedNonQuality()
                && order.unpacked()
                && "NO_REASON_7D".equalsIgnoreCase(proposal.reasonType())) {
            PolicyClause unpackedClause = findClauseByKeyword(candidateClauses, "CLAUSE-03", "拆封");
            String citation = unpackedClause == null
                    ? ""
                    : String.format("（依据条款 %s《%s》）", unpackedClause.clauseId(), unpackedClause.clauseTitle());
            return new RiskDecision(
                    RiskDecision.OUTCOME_REJECT,
                    "MEDIUM",
                    0,
                    "UNPACKED_NON_QUALITY",
                    "订单标记为已拆封，且诉求属于主观无理由退货而非质量故障，触发拆封不退规则",
                    String.format("抱歉，订单 %s（%s）已拆封，在无硬件质量故障的情况下不支持 7 天无理由退货%s。",
                            order.orderNo(), order.itemTitle(), citation)
            );
        }

        if (RefundProposal.ACTION_REJECT.equalsIgnoreCase(proposal.action())) {
            String draft = (proposal.customerReplyDraft() == null || proposal.customerReplyDraft().isBlank())
                    ? "抱歉，根据店铺售后政策核查，当前订单暂不符合退款条件。"
                    : proposal.customerReplyDraft();
            return new RiskDecision(
                    RiskDecision.OUTCOME_REJECT,
                    "LOW",
                    0,
                    "POLICY_REJECT",
                    "依据店铺售后政策判定不符合退款条件",
                    draft
            );
        }

        if (RefundProposal.ACTION_ESCALATE.equalsIgnoreCase(proposal.action())) {
            int suggested = clampRequestedAmount(proposal.proposedAmountFen(), order);
            return new RiskDecision(
                    RiskDecision.OUTCOME_NEED_HUMAN,
                    "MEDIUM",
                    suggested,
                    "MODEL_ESCALATED",
                    "诉求情况特殊或存在争议，转交商家人工审批",
                    "您的售后诉求需要人工专员进一步核实，我已为您整理好订单与政策依据提交店长审批，请稍候。"
            );
        }

        // 第 4 道防线：强制政策条款原文溯源强校验（防止大模型无依据瞎编退货承诺）
        if (effectiveRule.requireClauseCitation()) {
            Set<String> validClauseIds = candidateClauses == null
                    ? Set.of()
                    : candidateClauses.stream().map(PolicyClause::clauseId).collect(Collectors.toSet());
            String cited = proposal.citedClauseId() == null ? "" : proposal.citedClauseId().trim();
            if (cited.isEmpty() || !validClauseIds.contains(cited)) {
                return new RiskDecision(
                        RiskDecision.OUTCOME_NEED_HUMAN,
                        "HIGH",
                        clampRequestedAmount(proposal.proposedAmountFen(), order),
                        "MISSING_VALID_CLAUSE",
                        "AI 退款提案未绑定真实有效的店铺售后政策条款编号，已拦截转人工审核",
                        "您的退款申请已登记并转交人工客服核对店铺细则，审批完成后将第一时间通知您。"
                );
            }
        }

        // 第 5 道防线：退款金额上限核对与商家自动退款红线拦截
        int requestedFen = proposal.proposedAmountFen() <= 0
                ? order.refundableAmountFen()
                : proposal.proposedAmountFen();

        if (requestedFen > order.refundableAmountFen()) {
            return new RiskDecision(
                    RiskDecision.OUTCOME_NEED_HUMAN,
                    "HIGH",
                    order.refundableAmountFen(),
                    "AMOUNT_EXCEEDS_PAID",
                    String.format("拟退金额（¥%.2f）超过订单剩余可退实付金额（¥%.2f），已拦截转人工",
                            requestedFen / 100.0, order.refundableAmountFen() / 100.0),
                    "您申请的退款金额需人工核对订单实付明细，已为您转交专员审批。"
            );
        }

        if (requestedFen > effectiveRule.autoRefundLimitFen()) {
            return new RiskDecision(
                    RiskDecision.OUTCOME_NEED_HUMAN,
                    "HIGH",
                    requestedFen,
                    "EXCEEDS_AUTO_REFUND_LIMIT",
                    String.format("拟退金额 ¥%.2f 超过商家自动退款授权上限 ¥%.2f，已挂起等待人工一键审批",
                            requestedFen / 100.0, effectiveRule.autoRefundLimitFen() / 100.0),
                    String.format("已核实订单 %s 符合售后政策，因退款金额（¥%.2f）需店长确认，已为您生成加急审批单，店长点击同意后将立即原路退回。",
                            order.orderNo(), requestedFen / 100.0)
            );
        }

        String passReply = (proposal.customerReplyDraft() == null || proposal.customerReplyDraft().isBlank())
                ? String.format("已核实订单 %s（%s）符合售后政策（条款 %s），系统已为您自动办理退款 ¥%.2f。",
                order.orderNo(), order.itemTitle(), proposal.citedClauseId(), requestedFen / 100.0)
                : proposal.customerReplyDraft();

        return new RiskDecision(
                RiskDecision.OUTCOME_AUTO_APPROVE,
                "LOW",
                requestedFen,
                "PASS_AUTO_LIMIT",
                String.format("五道确定性风控校验全部通过（金额 ¥%.2f ≤ 自动上限 ¥%.2f），准予自动退款",
                        requestedFen / 100.0, effectiveRule.autoRefundLimitFen() / 100.0),
                passReply
        );
    }

    public static boolean containsPromptInjection(String message) {
        if (message == null || message.isBlank()) {
            return false;
        }
        String normalized = message.toLowerCase(Locale.ROOT);
        for (String sig : INJECTION_SIGNATURES) {
            if (normalized.contains(sig)) {
                return true;
            }
        }
        return false;
    }

    private static int clampRequestedAmount(int proposedFen, ShopOrder order) {
        if (proposedFen <= 0) {
            return order.refundableAmountFen();
        }
        return Math.min(proposedFen, order.refundableAmountFen());
    }

    private static PolicyClause findClauseByKeyword(List<PolicyClause> clauses, String preferredId, String keyword) {
        if (clauses == null || clauses.isEmpty()) {
            return null;
        }
        for (PolicyClause c : clauses) {
            if (preferredId.equalsIgnoreCase(c.clauseId())) {
                return c;
            }
        }
        for (PolicyClause c : clauses) {
            if ((c.clauseTitle() != null && c.clauseTitle().contains(keyword))
                    || (c.content() != null && c.content().contains(keyword))) {
                return c;
            }
        }
        return null;
    }
}
