package com.mirror.agent.aftersale;

import com.mirror.agent.aftersale.agent.AfterSaleProposalAgent;
import com.mirror.agent.aftersale.graph.AfterSaleOrchestrator;
import com.mirror.agent.aftersale.guard.RefundRiskGuard;
import com.mirror.agent.aftersale.model.*;
import com.mirror.agent.aftersale.service.DemoMerchantBootstrapService;
import com.mirror.agent.aftersale.service.IdempotentRefundExecutor;
import com.mirror.agent.aftersale.service.PolicySearchService;
import com.mirror.agent.aftersale.store.*;
import com.mirror.agent.rag.BM25Manager;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.SimpleTransactionStatus;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDateTime;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 线程安全的内存态测试基座：真实还原数据库行锁、乐观锁 version CAS 及唯一幂等键约束，
 * 用于在无外部 MySQL/Redis 容器环境下对 StateGraph 断点恢复与多线程并发防重退款进行严苛验证。
 */
public class InMemoryAfterSaleHarness {

    private final RiskRuleStore riskRuleStore;
    private final PolicyClauseStore policyClauseStore;
    private final OrderStore orderStore;
    private final TicketStore ticketStore;
    private final RefundStore refundStore;
    private final AuditLogStore auditLogStore;
    private final BM25Manager bm25Manager = new BM25Manager();
    private final DemoMerchantBootstrapService bootstrapService;
    private final PolicySearchService policySearchService;
    private final IdempotentRefundExecutor refundExecutor;
    private final AfterSaleOrchestrator orchestrator;

    public InMemoryAfterSaleHarness() {
        this.riskRuleStore = new InMemoryRiskRuleStore();
        this.policyClauseStore = new InMemoryPolicyClauseStore();
        this.orderStore = new InMemoryOrderStore();
        this.ticketStore = new InMemoryTicketStore();
        this.refundStore = new InMemoryRefundStore();
        this.auditLogStore = new InMemoryAuditLogStore();

        PlatformTransactionManager txManager = new PlatformTransactionManager() {
            @Override
            public TransactionStatus getTransaction(TransactionDefinition definition) {
                return new SimpleTransactionStatus();
            }

            @Override
            public void commit(TransactionStatus status) {
            }

            @Override
            public void rollback(TransactionStatus status) {
            }
        };
        TransactionTemplate txTemplate = new TransactionTemplate(txManager);

        this.bootstrapService = new DemoMerchantBootstrapService(riskRuleStore, policyClauseStore, orderStore);
        this.policySearchService = new PolicySearchService(policyClauseStore, bm25Manager, null, null);
        this.refundExecutor = new IdempotentRefundExecutor(
                null, txTemplate, ticketStore, orderStore, refundStore, auditLogStore
        );
        this.orchestrator = new AfterSaleOrchestrator(
                bootstrapService,
                orderStore,
                riskRuleStore,
                policySearchService,
                new AfterSaleProposalAgent(null),
                new RefundRiskGuard(),
                ticketStore,
                refundStore,
                auditLogStore,
                refundExecutor
        );
    }

    public RiskRuleStore riskRuleStore() { return riskRuleStore; }
    public PolicyClauseStore policyClauseStore() { return policyClauseStore; }
    public OrderStore orderStore() { return orderStore; }
    public TicketStore ticketStore() { return ticketStore; }
    public RefundStore refundStore() { return refundStore; }
    public AuditLogStore auditLogStore() { return auditLogStore; }
    public BM25Manager bm25Manager() { return bm25Manager; }
    public DemoMerchantBootstrapService bootstrapService() { return bootstrapService; }
    public PolicySearchService policySearchService() { return policySearchService; }
    public IdempotentRefundExecutor refundExecutor() { return refundExecutor; }
    public AfterSaleOrchestrator orchestrator() { return orchestrator; }

    private static class InMemoryRiskRuleStore extends RiskRuleStore {
        private final Map<String, MerchantRiskRule> rules = new ConcurrentHashMap<>();

        InMemoryRiskRuleStore() { super(null); }

        @Override
        public MerchantRiskRule getOrInit(String merchantId) {
            return rules.computeIfAbsent(merchantId, MerchantRiskRule::defaultFor);
        }

        @Override
        public MerchantRiskRule upsert(MerchantRiskRule rule) {
            rules.put(rule.merchantId(), rule);
            return rule;
        }
    }

    private static class InMemoryPolicyClauseStore extends PolicyClauseStore {
        private final Map<String, List<PolicyClause>> byMerchant = new ConcurrentHashMap<>();

        InMemoryPolicyClauseStore() { super(null); }

        @Override
        public List<PolicyClause> listByMerchant(String merchantId) {
            return List.copyOf(byMerchant.getOrDefault(merchantId, List.of()));
        }

        @Override
        public void replaceAll(String merchantId, List<PolicyClause> clauses) {
            byMerchant.put(merchantId, new CopyOnWriteArrayList<>(clauses));
        }

        @Override
        public void insertIgnore(String merchantId, PolicyClause clause) {
            List<PolicyClause> list = byMerchant.computeIfAbsent(merchantId, k -> new CopyOnWriteArrayList<>());
            boolean exists = list.stream().anyMatch(c -> c.clauseId().equals(clause.clauseId()));
            if (!exists) {
                list.add(clause);
            }
        }
    }

    private static class InMemoryOrderStore extends OrderStore {
        private final Map<String, ShopOrder> orders = new ConcurrentHashMap<>();

        InMemoryOrderStore() { super(null); }

        private static String key(String m, String o) { return m + ":" + o; }

        @Override
        public int countByMerchant(String merchantId) {
            return (int) orders.values().stream().filter(o -> o.merchantId().equals(merchantId)).count();
        }

        @Override
        public List<ShopOrder> listOrders(String merchantId) {
            return orders.values().stream()
                    .filter(o -> o.merchantId().equals(merchantId))
                    .sorted(Comparator.comparing(ShopOrder::orderNo))
                    .toList();
        }

        @Override
        public ShopOrder findOrder(String merchantId, String orderNo) {
            return orders.get(key(merchantId, orderNo));
        }

        @Override
        public synchronized ShopOrder findOrderForUpdate(String merchantId, String orderNo) {
            return orders.get(key(merchantId, orderNo));
        }

        @Override
        public synchronized void insertIgnore(ShopOrder order) {
            orders.putIfAbsent(key(order.merchantId(), order.orderNo()), order);
        }

        @Override
        public synchronized boolean applyRefund(String merchantId, String orderNo, int refundAmountFen) {
            String k = key(merchantId, orderNo);
            ShopOrder current = orders.get(k);
            if (current == null || refundAmountFen <= 0 || current.refundedAmountFen() + refundAmountFen > current.paidAmountFen()) {
                return false;
            }
            int nextRefunded = current.refundedAmountFen() + refundAmountFen;
            String nextStatus = nextRefunded >= current.paidAmountFen() ? "REFUNDED" : "PARTIAL_REFUNDED";
            orders.put(k, new ShopOrder(
                    current.orderNo(), current.merchantId(), current.buyerNick(),
                    current.itemTitle(), current.itemCategory(), current.paidAmountFen(),
                    nextRefunded, nextStatus, current.logisticsStatus(), current.unpacked(),
                    current.paidAt(), current.deliveredAt()
            ));
            return true;
        }
    }

    private static class InMemoryTicketStore extends TicketStore {
        private final Map<String, AfterSaleTicket> tickets = new ConcurrentHashMap<>();

        InMemoryTicketStore() { super(null); }

        private static String key(String m, String t) { return m + ":" + t; }

        @Override
        public synchronized AfterSaleTicket create(AfterSaleTicket ticket) {
            tickets.put(key(ticket.merchantId(), ticket.ticketNo()), ticket);
            return ticket;
        }

        @Override
        public AfterSaleTicket findTicket(String merchantId, String ticketNo) {
            return tickets.get(key(merchantId, ticketNo));
        }

        @Override
        public AfterSaleTicket findLatestBlockingTicketByOrder(String merchantId, String orderNo) {
            Set<String> blocking = Set.of("EVALUATING", "AUTO_APPROVED", "WAITING_APPROVAL", "HUMAN_APPROVED", "REFUNDED");
            return tickets.values().stream()
                    .filter(t -> t.merchantId().equals(merchantId) && t.orderNo().equals(orderNo) && blocking.contains(t.status()))
                    .reduce((first, second) -> second)
                    .orElse(null);
        }

        @Override
        public List<AfterSaleTicket> listTickets(String merchantId, String statusFilter) {
            return tickets.values().stream()
                    .filter(t -> t.merchantId().equals(merchantId))
                    .filter(t -> statusFilter == null || statusFilter.isBlank() || t.status().equals(statusFilter))
                    .toList();
        }

        @Override
        public synchronized boolean saveEvaluationOutcome(String merchantId, String ticketNo, int expectedVersion,
                                                          String nextStatus, String reasonType, String issueSummary,
                                                          int requestedAmountFen, int approvedAmountFen,
                                                          String hitClauseId, String hitClauseQuote,
                                                          String riskLevel, String riskReason, String aiReply,
                                                          String checkpointJson, LocalDateTime resolvedAt) {
            String k = key(merchantId, ticketNo);
            AfterSaleTicket cur = tickets.get(k);
            if (cur == null || cur.version() != expectedVersion) {
                return false;
            }
            tickets.put(k, new AfterSaleTicket(
                    cur.ticketNo(), cur.merchantId(), cur.orderNo(), cur.buyerNick(),
                    nextStatus, reasonType, issueSummary, cur.customerMessage(),
                    requestedAmountFen, approvedAmountFen, hitClauseId, hitClauseQuote,
                    riskLevel, riskReason, aiReply, checkpointJson,
                    cur.reviewerId(), cur.reviewerNote(), cur.billed(),
                    cur.version() + 1, cur.createdAt(), LocalDateTime.now(), resolvedAt
            ));
            return true;
        }

        @Override
        public synchronized boolean casTransitionStatus(String merchantId, String ticketNo,
                                                        List<String> allowedFromStatuses, int expectedVersion,
                                                        String targetStatus, int approvedAmountFen,
                                                        String reviewerId, String reviewerNote,
                                                        String aiReply, LocalDateTime resolvedAt) {
            String k = key(merchantId, ticketNo);
            AfterSaleTicket cur = tickets.get(k);
            if (cur == null || cur.version() != expectedVersion || !allowedFromStatuses.contains(cur.status())) {
                return false;
            }
            tickets.put(k, new AfterSaleTicket(
                    cur.ticketNo(), cur.merchantId(), cur.orderNo(), cur.buyerNick(),
                    targetStatus, cur.reasonType(), cur.issueSummary(), cur.customerMessage(),
                    cur.requestedAmountFen(), approvedAmountFen, cur.hitClauseId(), cur.hitClauseQuote(),
                    cur.riskLevel(), cur.riskReason(),
                    aiReply == null ? cur.aiReply() : aiReply,
                    cur.checkpointJson(),
                    reviewerId == null ? cur.reviewerId() : reviewerId,
                    reviewerNote == null ? cur.reviewerNote() : reviewerNote,
                    cur.billed(), cur.version() + 1, cur.createdAt(), LocalDateTime.now(),
                    resolvedAt == null ? cur.resolvedAt() : resolvedAt
            ));
            return true;
        }
    }

    private static class InMemoryRefundStore extends RefundStore {
        private final Map<String, RefundRecord> byIdempotencyKey = new ConcurrentHashMap<>();

        InMemoryRefundStore() { super(null); }

        @Override
        public RefundRecord findByIdempotencyKey(String idempotencyKey) {
            return byIdempotencyKey.get(idempotencyKey);
        }

        @Override
        public List<RefundRecord> listByMerchant(String merchantId) {
            return byIdempotencyKey.values().stream()
                    .filter(r -> r.merchantId().equals(merchantId))
                    .toList();
        }

        @Override
        public void insert(RefundRecord record) {
            RefundRecord prev = byIdempotencyKey.putIfAbsent(record.idempotencyKey(), record);
            if (prev != null) {
                throw new DuplicateKeyException("uk_refund_idempotency duplicate: " + record.idempotencyKey());
            }
        }
    }

    private static class InMemoryAuditLogStore extends AuditLogStore {
        private final AtomicLong seq = new AtomicLong(1);
        private final List<ToolAuditLog> logs = new CopyOnWriteArrayList<>();

        InMemoryAuditLogStore() { super(null); }

        @Override
        public void append(String ticketNo, String merchantId, String stepType,
                           String inputJson, String outputJson, String decision) {
            logs.add(new ToolAuditLog(
                    seq.getAndIncrement(), ticketNo, merchantId, stepType,
                    inputJson, outputJson, decision, LocalDateTime.now()
            ));
        }

        @Override
        public List<ToolAuditLog> listByTicket(String merchantId, String ticketNo) {
            return logs.stream()
                    .filter(l -> l.merchantId().equals(merchantId) && l.ticketNo().equals(ticketNo))
                    .toList();
        }
    }
}
