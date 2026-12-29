package com.mirror.agent.aftersale.graph;

import com.alibaba.cloud.ai.graph.CompiledGraph;
import com.alibaba.cloud.ai.graph.KeyStrategy;
import com.alibaba.cloud.ai.graph.KeyStrategyFactory;
import com.alibaba.cloud.ai.graph.OverAllState;
import com.alibaba.cloud.ai.graph.StateGraph;
import com.alibaba.cloud.ai.graph.state.strategy.ReplaceStrategy;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.mirror.agent.aftersale.agent.AfterSaleProposalAgent;
import com.mirror.agent.aftersale.guard.RefundRiskGuard;
import com.mirror.agent.aftersale.model.*;
import com.mirror.agent.aftersale.service.DemoMerchantBootstrapService;
import com.mirror.agent.aftersale.service.IdempotentRefundExecutor;
import com.mirror.agent.aftersale.service.PolicySearchService;
import com.mirror.agent.aftersale.store.*;
import com.mirror.agent.usage.UsageContext;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static com.alibaba.cloud.ai.graph.StateGraph.END;
import static com.alibaba.cloud.ai.graph.StateGraph.START;
import static com.alibaba.cloud.ai.graph.action.AsyncEdgeAction.edge_async;
import static com.alibaba.cloud.ai.graph.action.AsyncNodeAction.node_async;

/**
 * 有状态售后工单 StateGraph 编排器（支持持久化 Checkpoint 挂起释放线程与人工审批断点恢复）。
 *
 * <pre>
 * 主图（intakeGraph）：
 *   START → load_facts_and_policy → ai_propose → deterministic_risk_guard
 *     ├─ [auto_approve]      → auto_execute_refund → END
 *     ├─ [suspend_for_human] → persist_checkpoint_and_suspend → END（立即释放工作线程）
 *     └─ [finalize_non_refund] → finalize_non_refund → END
 *
 * 审批恢复图（resumeGraph）：
 *   START → load_checkpoint → apply_human_decision → END
 * </pre>
 */
@Slf4j
@Component
public class AfterSaleOrchestrator {

    private static final String KEY_CHECKPOINT = "checkpoint_json";
    private static final String KEY_ROUTE = "route";
    private static final String KEY_APPROVED = "human_approved";
    private static final String KEY_REVIEWER_ID = "reviewer_id";
    private static final String KEY_REVIEWER_NOTE = "reviewer_note";
    private static final String KEY_REFUND_NO = "refund_no";

    private static final Pattern ORDER_NO_PATTERN = Pattern.compile("(ORD-[A-Za-z0-9_-]{3,40})", Pattern.CASE_INSENSITIVE);

    private final DemoMerchantBootstrapService bootstrapService;
    private final OrderStore orderStore;
    private final RiskRuleStore riskRuleStore;
    private final PolicySearchService policySearchService;
    private final AfterSaleProposalAgent proposalAgent;
    private final RefundRiskGuard riskGuard;
    private final TicketStore ticketStore;
    private final RefundStore refundStore;
    private final AuditLogStore auditLogStore;
    private final IdempotentRefundExecutor refundExecutor;

    private final ObjectMapper objectMapper = new ObjectMapper().registerModule(new JavaTimeModule());
    private final CompiledGraph intakeGraph;
    private final CompiledGraph resumeGraph;

    public AfterSaleOrchestrator(DemoMerchantBootstrapService bootstrapService,
                                 OrderStore orderStore,
                                 RiskRuleStore riskRuleStore,
                                 PolicySearchService policySearchService,
                                 AfterSaleProposalAgent proposalAgent,
                                 RefundRiskGuard riskGuard,
                                 TicketStore ticketStore,
                                 RefundStore refundStore,
                                 AuditLogStore auditLogStore,
                                 IdempotentRefundExecutor refundExecutor) {
        this.bootstrapService = bootstrapService;
        this.orderStore = orderStore;
        this.riskRuleStore = riskRuleStore;
        this.policySearchService = policySearchService;
        this.proposalAgent = proposalAgent;
        this.riskGuard = riskGuard;
        this.ticketStore = ticketStore;
        this.refundStore = refundStore;
        this.auditLogStore = auditLogStore;
        this.refundExecutor = refundExecutor;
        this.intakeGraph = buildIntakeGraph();
        this.resumeGraph = buildResumeGraph();
    }

    /**
     * 处理顾客发来的售后申请消息：运行 StateGraph 完成查单、核政策、五道硬风控与自动退款/Checkpoint 挂起。
     */
    public AfterSaleProcessResult processCustomerRequest(String merchantId,
                                                         String buyerNick,
                                                         String explicitOrderNo,
                                                         String customerMessage) {
        bootstrapService.ensureInitialized(merchantId);

        String resolvedOrderNo = resolveOrderNo(explicitOrderNo, customerMessage);
        if (resolvedOrderNo == null || resolvedOrderNo.isBlank()) {
            return new AfterSaleProcessResult(
                    null,
                    null,
                    "您好！请发送您需要办理售后的订单编号（例如 ORD-1001 或 ORD-1002），并简单描述商品问题，我立即为您查询处理。",
                    AfterSaleTicket.STATUS_INQUIRING,
                    "LOW",
                    "等待顾客提供订单号",
                    null,
                    null
            );
        }

        String effectiveBuyer = (buyerNick == null || buyerNick.isBlank())
                ? DemoMerchantBootstrapService.DEFAULT_BUYER_NICK
                : buyerNick.trim();

        // 若该订单已有挂起待人工审批的工单，直接幂等告知进度，避免重复建单
        AfterSaleTicket activeTicket = ticketStore.findLatestBlockingTicketByOrder(merchantId, resolvedOrderNo);
        if (activeTicket != null && AfterSaleTicket.STATUS_WAITING_APPROVAL.equals(activeTicket.status())) {
            String waitingMsg = String.format("订单 %s 已有售后工单（%s）正在等待商家人工审批，请勿重复提交，审批完成后将第一时间通知您。",
                    resolvedOrderNo, activeTicket.ticketNo());
            return toResult(activeTicket, null, waitingMsg);
        }

        String ticketNo = "TK-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12).toUpperCase();
        AfterSaleTicket created = ticketStore.create(new AfterSaleTicket(
                ticketNo,
                merchantId,
                resolvedOrderNo,
                effectiveBuyer,
                AfterSaleTicket.STATUS_EVALUATING,
                "UNKNOWN",
                "",
                customerMessage == null ? "" : customerMessage,
                0,
                0,
                null,
                null,
                "LOW",
                null,
                null,
                null,
                null,
                null,
                false,
                0,
                LocalDateTime.now(),
                LocalDateTime.now(),
                null
        ));

        TicketGraphState initialState = TicketGraphState.builder()
                .ticketNo(created.ticketNo())
                .merchantId(merchantId)
                .orderNo(resolvedOrderNo)
                .buyerNick(effectiveBuyer)
                .customerMessage(customerMessage == null ? "" : customerMessage)
                .build();

        Map<String, Object> inputs = new HashMap<>();
        inputs.put(KEY_CHECKPOINT, serializeState(initialState));
        inputs.put(KEY_ROUTE, "");

        intakeGraph.invoke(inputs);

        AfterSaleTicket updatedTicket = ticketStore.findTicket(merchantId, ticketNo);
        RefundRecord refundRecord = null;
        if (updatedTicket != null && AfterSaleTicket.STATUS_REFUNDED.equals(updatedTicket.status())) {
            String idemKey = IdempotentRefundExecutor.buildIdempotencyKey(merchantId, resolvedOrderNo, ticketNo);
            refundRecord = refundStore.findByIdempotencyKey(idemKey);
        }
        String reply = updatedTicket != null && updatedTicket.aiReply() != null
                ? updatedTicket.aiReply()
                : "售后申请已处理。";
        return toResult(updatedTicket, refundRecord, reply);
    }

    /**
     * 商家一键同意或驳回人工审批单：从 MySQL 反序列化 Checkpoint 快照，从断点恢复完成退款或关闭工单。
     */
    public AfterSaleProcessResult resumeFromApproval(String merchantId,
                                                     String ticketNo,
                                                     boolean approved,
                                                     String reviewerId,
                                                     String reviewerNote) {
        AfterSaleTicket ticket = ticketStore.findTicket(merchantId, ticketNo);
        if (ticket == null) {
            throw new IllegalArgumentException("售后工单不存在: " + ticketNo);
        }

        // 幂等重入保护：审批台连点两次「同意退款」直接返回同一笔已退流水，绝不报错也不双退
        if (AfterSaleTicket.STATUS_REFUNDED.equals(ticket.status()) && approved) {
            String idemKey = IdempotentRefundExecutor.buildIdempotencyKey(merchantId, ticket.orderNo(), ticketNo);
            RefundRecord existingRefund = refundStore.findByIdempotencyKey(idemKey);
            return toResult(ticket, existingRefund, ticket.aiReply());
        }
        if (AfterSaleTicket.STATUS_REJECTED.equals(ticket.status()) && !approved) {
            return toResult(ticket, null, ticket.aiReply());
        }
        if (!AfterSaleTicket.STATUS_WAITING_APPROVAL.equals(ticket.status())) {
            throw new IllegalStateException("当前工单不在待人工审批状态，当前状态: " + ticket.status());
        }

        String checkpointJson = ticket.checkpointJson();
        if (checkpointJson == null || checkpointJson.isBlank()) {
            throw new IllegalStateException("工单缺少持久化 Checkpoint 快照，无法从断点恢复: " + ticketNo);
        }

        Map<String, Object> inputs = new HashMap<>();
        inputs.put(KEY_CHECKPOINT, checkpointJson);
        inputs.put(KEY_APPROVED, String.valueOf(approved));
        inputs.put(KEY_REVIEWER_ID, reviewerId == null ? merchantId : reviewerId);
        inputs.put(KEY_REVIEWER_NOTE, reviewerNote == null ? "" : reviewerNote);

        resumeGraph.invoke(inputs);

        AfterSaleTicket updated = ticketStore.findTicket(merchantId, ticketNo);
        RefundRecord refund = null;
        if (updated != null && AfterSaleTicket.STATUS_REFUNDED.equals(updated.status())) {
            String idemKey = IdempotentRefundExecutor.buildIdempotencyKey(merchantId, updated.orderNo(), ticketNo);
            refund = refundStore.findByIdempotencyKey(idemKey);
        }
        return toResult(updated, refund, updated == null ? "" : updated.aiReply());
    }

    private CompiledGraph buildIntakeGraph() {
        KeyStrategyFactory keyFactory = () -> {
            Map<String, KeyStrategy> keys = new HashMap<>();
            keys.put(KEY_CHECKPOINT, new ReplaceStrategy());
            keys.put(KEY_ROUTE, new ReplaceStrategy());
            keys.put(KEY_REFUND_NO, new ReplaceStrategy());
            return keys;
        };

        try {
            StateGraph graph = new StateGraph(keyFactory)
                    .addNode("load_facts_and_policy", node_async(this::nodeLoadFactsAndPolicy))
                    .addNode("ai_propose", node_async(this::nodeAiPropose))
                    .addNode("deterministic_risk_guard", node_async(this::nodeDeterministicRiskGuard))
                    .addNode("auto_execute_refund", node_async(this::nodeAutoExecuteRefund))
                    .addNode("persist_checkpoint_and_suspend", node_async(this::nodePersistCheckpointAndSuspend))
                    .addNode("finalize_non_refund", node_async(this::nodeFinalizeNonRefund))
                    .addEdge(START, "load_facts_and_policy")
                    .addEdge("load_facts_and_policy", "ai_propose")
                    .addEdge("ai_propose", "deterministic_risk_guard")
                    .addConditionalEdges("deterministic_risk_guard",
                            edge_async(s -> readString(s, KEY_ROUTE, "finalize_non_refund")),
                            Map.of(
                                    "auto_approve", "auto_execute_refund",
                                    "suspend_for_human", "persist_checkpoint_and_suspend",
                                    "finalize_non_refund", "finalize_non_refund"
                            ))
                    .addEdge("auto_execute_refund", END)
                    .addEdge("persist_checkpoint_and_suspend", END)
                    .addEdge("finalize_non_refund", END);
            return graph.compile();
        } catch (Exception e) {
            throw new IllegalStateException("编译售后主流程 StateGraph 失败", e);
        }
    }

    private CompiledGraph buildResumeGraph() {
        KeyStrategyFactory keyFactory = () -> {
            Map<String, KeyStrategy> keys = new HashMap<>();
            keys.put(KEY_CHECKPOINT, new ReplaceStrategy());
            keys.put(KEY_APPROVED, new ReplaceStrategy());
            keys.put(KEY_REVIEWER_ID, new ReplaceStrategy());
            keys.put(KEY_REVIEWER_NOTE, new ReplaceStrategy());
            return keys;
        };

        try {
            StateGraph graph = new StateGraph(keyFactory)
                    .addNode("validate_checkpoint", node_async(this::nodeValidateCheckpoint))
                    .addNode("apply_human_decision", node_async(this::nodeApplyHumanDecision))
                    .addEdge(START, "validate_checkpoint")
                    .addEdge("validate_checkpoint", "apply_human_decision")
                    .addEdge("apply_human_decision", END);
            return graph.compile();
        } catch (Exception e) {
            throw new IllegalStateException("编译人工审批断点恢复 StateGraph 失败", e);
        }
    }

    private Map<String, Object> nodeLoadFactsAndPolicy(OverAllState state) {
        TicketGraphState gs = deserializeState(readString(state, KEY_CHECKPOINT, ""));
        ShopOrder order = orderStore.findOrder(gs.getMerchantId(), gs.getOrderNo());
        MerchantRiskRule rule = riskRuleStore.getOrInit(gs.getMerchantId());

        String searchQuery = (order == null ? "" : order.itemTitle() + " ") + gs.getCustomerMessage();
        List<PolicyClause> clauses = policySearchService.searchRelevantClauses(gs.getMerchantId(), searchQuery, 5);

        gs.setOrderSnapshot(order);
        gs.setRiskRuleSnapshot(rule);
        gs.setRetrievedClauses(clauses);

        auditLogStore.append(
                gs.getTicketNo(),
                gs.getMerchantId(),
                "ORDER_QUERY",
                "{\"orderNo\":\"" + gs.getOrderNo() + "\"}",
                toJsonSafe(order),
                order == null ? "NOT_FOUND" : order.orderStatus()
        );
        auditLogStore.append(
                gs.getTicketNo(),
                gs.getMerchantId(),
                "POLICY_SEARCH",
                "{\"query\":" + toJsonSafe(searchQuery) + "}",
                toJsonSafe(clauses.stream().map(PolicyClause::clauseId).toList()),
                "HIT_" + clauses.size()
        );

        return Map.of(KEY_CHECKPOINT, serializeState(gs));
    }

    private Map<String, Object> nodeAiPropose(OverAllState state) {
        TicketGraphState gs = deserializeState(readString(state, KEY_CHECKPOINT, ""));
        RefundProposal proposal = UsageContext.callAs(gs.getMerchantId(),
                () -> proposalAgent.propose(gs.getOrderSnapshot(), gs.getRetrievedClauses(), gs.getCustomerMessage()));
        gs.setProposal(proposal);

        String quote = findClauseQuote(gs.getRetrievedClauses(), proposal.citedClauseId());
        gs.setHitClauseQuote(quote);

        auditLogStore.append(
                gs.getTicketNo(),
                gs.getMerchantId(),
                "AI_PROPOSAL",
                toJsonSafe(Map.of("message", gs.getCustomerMessage())),
                toJsonSafe(proposal),
                proposal.action()
        );
        return Map.of(KEY_CHECKPOINT, serializeState(gs));
    }

    private Map<String, Object> nodeDeterministicRiskGuard(OverAllState state) {
        TicketGraphState gs = deserializeState(readString(state, KEY_CHECKPOINT, ""));
        RiskDecision decision = riskGuard.evaluate(
                gs.getBuyerNick(),
                gs.getCustomerMessage(),
                gs.getOrderSnapshot(),
                gs.getRiskRuleSnapshot(),
                gs.getRetrievedClauses(),
                gs.getProposal()
        );
        gs.setRiskDecision(decision);

        // 若风控网关因超期或拆封覆盖了拒退条款，补齐对应条款原文便于前端展示出处
        if ("EXCEEDS_AFTER_SALE_DAYS".equals(decision.ruleCode())) {
            gs.setHitClauseQuote(findClauseQuote(gs.getRetrievedClauses(), "CLAUSE-04"));
        } else if ("UNPACKED_NON_QUALITY".equals(decision.ruleCode())) {
            gs.setHitClauseQuote(findClauseQuote(gs.getRetrievedClauses(), "CLAUSE-03"));
        }

        auditLogStore.append(
                gs.getTicketNo(),
                gs.getMerchantId(),
                "RISK_GUARD",
                toJsonSafe(gs.getProposal()),
                toJsonSafe(decision),
                decision.outcome() + ":" + decision.ruleCode()
        );

        String route = switch (decision.outcome()) {
            case RiskDecision.OUTCOME_AUTO_APPROVE -> "auto_approve";
            case RiskDecision.OUTCOME_NEED_HUMAN -> "suspend_for_human";
            default -> "finalize_non_refund";
        };
        return Map.of(
                KEY_CHECKPOINT, serializeState(gs),
                KEY_ROUTE, route
        );
    }

    private Map<String, Object> nodeAutoExecuteRefund(OverAllState state) {
        TicketGraphState gs = deserializeState(readString(state, KEY_CHECKPOINT, ""));
        AfterSaleTicket current = ticketStore.findTicket(gs.getMerchantId(), gs.getTicketNo());
        RefundProposal prop = gs.getProposal();
        RiskDecision dec = gs.getRiskDecision();
        String hitClauseId = resolveFinalClauseId(prop, dec);

        ticketStore.saveEvaluationOutcome(
                gs.getMerchantId(),
                gs.getTicketNo(),
                current.version(),
                AfterSaleTicket.STATUS_AUTO_APPROVED,
                prop == null ? "OTHER" : prop.reasonType(),
                prop == null ? "" : prop.issueSummary(),
                prop == null ? dec.approvedAmountFen() : prop.proposedAmountFen(),
                dec.approvedAmountFen(),
                hitClauseId,
                gs.getHitClauseQuote(),
                dec.riskLevel(),
                dec.reason(),
                dec.finalReplyToCustomer(),
                serializeState(gs),
                null
        );

        RefundRecord record = refundExecutor.executeRefund(
                gs.getMerchantId(),
                gs.getTicketNo(),
                dec.approvedAmountFen(),
                "AUTO",
                "SYSTEM_AUTO_GUARD",
                dec.reason(),
                dec.finalReplyToCustomer()
        );
        return Map.of(KEY_REFUND_NO, record.refundNo());
    }

    private Map<String, Object> nodePersistCheckpointAndSuspend(OverAllState state) {
        TicketGraphState gs = deserializeState(readString(state, KEY_CHECKPOINT, ""));
        gs.setSuspendedAt(LocalDateTime.now());
        String checkpointJson = serializeState(gs);

        AfterSaleTicket current = ticketStore.findTicket(gs.getMerchantId(), gs.getTicketNo());
        RefundProposal prop = gs.getProposal();
        RiskDecision dec = gs.getRiskDecision();
        int fallbackAmount = gs.getOrderSnapshot() == null ? 0 : gs.getOrderSnapshot().refundableAmountFen();
        int requestedFen = (prop != null && prop.proposedAmountFen() > 0) ? prop.proposedAmountFen() : fallbackAmount;
        int suggestedApproveFen = dec.approvedAmountFen() > 0 ? dec.approvedAmountFen() : fallbackAmount;

        ticketStore.saveEvaluationOutcome(
                gs.getMerchantId(),
                gs.getTicketNo(),
                current.version(),
                AfterSaleTicket.STATUS_WAITING_APPROVAL,
                prop == null ? "OTHER" : prop.reasonType(),
                prop == null || prop.issueSummary().isBlank() ? "高风险或超阈值售后单待人工复核" : prop.issueSummary(),
                requestedFen,
                suggestedApproveFen,
                resolveFinalClauseId(prop, dec),
                gs.getHitClauseQuote(),
                dec.riskLevel(),
                dec.reason(),
                dec.finalReplyToCustomer(),
                checkpointJson,
                null
        );

        auditLogStore.append(
                gs.getTicketNo(),
                gs.getMerchantId(),
                "CHECKPOINT_SUSPEND",
                "{\"ruleCode\":\"" + dec.ruleCode() + "\"}",
                "{\"status\":\"WAITING_APPROVAL\",\"threadReleased\":true}",
                "SUSPENDED"
        );
        return Map.of(KEY_CHECKPOINT, checkpointJson);
    }

    private Map<String, Object> nodeFinalizeNonRefund(OverAllState state) {
        TicketGraphState gs = deserializeState(readString(state, KEY_CHECKPOINT, ""));
        AfterSaleTicket current = ticketStore.findTicket(gs.getMerchantId(), gs.getTicketNo());
        RefundProposal prop = gs.getProposal();
        RiskDecision dec = gs.getRiskDecision();

        String finalStatus = RiskDecision.OUTCOME_INQUIRE.equals(dec.outcome())
                ? AfterSaleTicket.STATUS_INQUIRING
                : AfterSaleTicket.STATUS_REJECTED;
        LocalDateTime resolvedAt = AfterSaleTicket.STATUS_REJECTED.equals(finalStatus)
                ? LocalDateTime.now()
                : null;

        ticketStore.saveEvaluationOutcome(
                gs.getMerchantId(),
                gs.getTicketNo(),
                current.version(),
                finalStatus,
                prop == null ? "OTHER" : prop.reasonType(),
                prop == null ? "" : prop.issueSummary(),
                prop == null ? 0 : prop.proposedAmountFen(),
                0,
                resolveFinalClauseId(prop, dec),
                gs.getHitClauseQuote(),
                dec.riskLevel(),
                dec.reason(),
                dec.finalReplyToCustomer(),
                serializeState(gs),
                resolvedAt
        );
        return Map.of();
    }

    private Map<String, Object> nodeValidateCheckpoint(OverAllState state) {
        TicketGraphState gs = deserializeState(readString(state, KEY_CHECKPOINT, ""));
        if (gs.getTicketNo() == null || gs.getOrderNo() == null) {
            throw new IllegalStateException("Checkpoint 状态数据损坏，缺少工单号或订单号");
        }
        return Map.of(KEY_CHECKPOINT, serializeState(gs));
    }

    private Map<String, Object> nodeApplyHumanDecision(OverAllState state) {
        TicketGraphState gs = deserializeState(readString(state, KEY_CHECKPOINT, ""));
        boolean approved = Boolean.parseBoolean(readString(state, KEY_APPROVED, "false"));
        String reviewerId = readString(state, KEY_REVIEWER_ID, gs.getMerchantId());
        String reviewerNote = readString(state, KEY_REVIEWER_NOTE, "");

        AfterSaleTicket current = ticketStore.findTicket(gs.getMerchantId(), gs.getTicketNo());
        if (current == null) {
            throw new IllegalArgumentException("工单不存在: " + gs.getTicketNo());
        }

        if (approved) {
            int refundFen = current.approvedAmountFen() > 0
                    ? current.approvedAmountFen()
                    : (gs.getOrderSnapshot() == null ? 0 : gs.getOrderSnapshot().refundableAmountFen());
            String approvedReply = String.format("商家专员已审批通过您的售后申请（订单 %s），已为您完成退款 ¥%.2f%s。",
                    gs.getOrderNo(),
                    refundFen / 100.0,
                    reviewerNote.isBlank() ? "" : "（备注：" + reviewerNote + "）");

            auditLogStore.append(
                    gs.getTicketNo(),
                    gs.getMerchantId(),
                    "HUMAN_REVIEW",
                    toJsonSafe(Map.of("reviewerId", reviewerId, "note", reviewerNote)),
                    toJsonSafe(Map.of("approved", true, "refundAmountFen", refundFen)),
                    "HUMAN_APPROVED"
            );

            refundExecutor.executeRefund(
                    gs.getMerchantId(),
                    gs.getTicketNo(),
                    refundFen,
                    "HUMAN_APPROVED",
                    reviewerId,
                    reviewerNote.isBlank() ? "人工复核通过" : reviewerNote,
                    approvedReply
            );
        } else {
            String rejectedReply = String.format("抱歉，经商家人工专员复核，订单 %s 的退款申请未通过审批%s。",
                    gs.getOrderNo(),
                    reviewerNote.isBlank() ? "" : "（原因：" + reviewerNote + "）");

            boolean casOk = ticketStore.casTransitionStatus(
                    gs.getMerchantId(),
                    gs.getTicketNo(),
                    List.of(AfterSaleTicket.STATUS_WAITING_APPROVAL),
                    current.version(),
                    AfterSaleTicket.STATUS_REJECTED,
                    0,
                    reviewerId,
                    reviewerNote.isBlank() ? "人工复核驳回" : reviewerNote,
                    rejectedReply,
                    LocalDateTime.now()
            );
            if (casOk) {
                auditLogStore.append(
                        gs.getTicketNo(),
                        gs.getMerchantId(),
                        "HUMAN_REVIEW",
                        toJsonSafe(Map.of("reviewerId", reviewerId, "note", reviewerNote)),
                        toJsonSafe(Map.of("approved", false)),
                        "HUMAN_REJECTED"
                );
            }
        }
        return Map.of();
    }

    public static String resolveOrderNo(String explicitOrderNo, String customerMessage) {
        if (explicitOrderNo != null && !explicitOrderNo.isBlank()) {
            return explicitOrderNo.trim().toUpperCase(Locale.ROOT);
        }
        if (customerMessage == null || customerMessage.isBlank()) {
            return null;
        }
        Matcher matcher = ORDER_NO_PATTERN.matcher(customerMessage);
        if (matcher.find()) {
            return matcher.group(1).toUpperCase(Locale.ROOT);
        }
        return null;
    }

    private static String resolveFinalClauseId(RefundProposal prop, RiskDecision dec) {
        if ("EXCEEDS_AFTER_SALE_DAYS".equals(dec.ruleCode())) {
            return "CLAUSE-04";
        }
        if ("UNPACKED_NON_QUALITY".equals(dec.ruleCode())) {
            return "CLAUSE-03";
        }
        return prop == null ? null : prop.citedClauseId();
    }

    private static String findClauseQuote(List<PolicyClause> clauses, String clauseId) {
        if (clauses == null || clauseId == null || clauseId.isBlank()) {
            return null;
        }
        for (PolicyClause c : clauses) {
            if (clauseId.equalsIgnoreCase(c.clauseId())) {
                return "[" + c.clauseId() + "] " + c.clauseTitle() + "：" + c.content();
            }
        }
        return null;
    }

    private static AfterSaleProcessResult toResult(AfterSaleTicket ticket, RefundRecord refund, String reply) {
        if (ticket == null) {
            return new AfterSaleProcessResult(null, refund, reply, "UNKNOWN", "LOW", null, null, null);
        }
        return new AfterSaleProcessResult(
                ticket,
                refund,
                reply,
                ticket.status(),
                ticket.riskLevel(),
                ticket.riskReason(),
                ticket.hitClauseId(),
                ticket.hitClauseQuote()
        );
    }

    private static String readString(OverAllState state, String key, String fallback) {
        return state.value(key)
                .map(String::valueOf)
                .orElse(fallback);
    }

    private String serializeState(TicketGraphState gs) {
        try {
            return objectMapper.writeValueAsString(gs);
        } catch (Exception e) {
            throw new IllegalStateException("序列化 TicketGraphState 失败", e);
        }
    }

    private TicketGraphState deserializeState(String json) {
        try {
            return objectMapper.readValue(json, TicketGraphState.class);
        } catch (Exception e) {
            throw new IllegalStateException("反序列化 TicketGraphState 失败", e);
        }
    }

    private String toJsonSafe(Object obj) {
        try {
            return objectMapper.writeValueAsString(obj);
        } catch (Exception e) {
            return String.valueOf(obj);
        }
    }
}
