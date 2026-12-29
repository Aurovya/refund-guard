package com.mirror.agent.aftersale.graph;

import com.mirror.agent.aftersale.InMemoryAfterSaleHarness;
import com.mirror.agent.aftersale.model.*;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class AfterSaleOrchestratorCheckpointTest {

    @Test
    void smallCompliantOrderAutoRefundsEndToEndThroughStateGraph() {
        InMemoryAfterSaleHarness harness = new InMemoryAfterSaleHarness();
        AfterSaleOrchestrator orchestrator = harness.orchestrator();
        String merchant = "merchant_alpha";

        AfterSaleProcessResult result = orchestrator.processCustomerRequest(
                merchant,
                "buyer_lin",
                null,
                "上周买的蓝牙耳机右耳没声音坏了，单号 ORD-1001，帮我退一下"
        );

        assertThat(result.status()).isEqualTo(AfterSaleTicket.STATUS_REFUNDED);
        assertThat(result.hitClauseId()).isEqualTo("CLAUSE-01");
        assertThat(result.refundRecord()).isNotNull();
        assertThat(result.refundRecord().refundAmountFen()).isEqualTo(8900);
        assertThat(result.refundRecord().triggerMode()).isEqualTo("AUTO");

        ShopOrder order = harness.orderStore().findOrder(merchant, "ORD-1001");
        assertThat(order.refundedAmountFen()).isEqualTo(8900);
        assertThat(order.orderStatus()).isEqualTo("REFUNDED");

        List<ToolAuditLog> logs = harness.auditLogStore().listByTicket(merchant, result.ticket().ticketNo());
        assertThat(logs).extracting(ToolAuditLog::stepType)
                .contains("ORDER_QUERY", "POLICY_SEARCH", "AI_PROPOSAL", "RISK_GUARD", "REFUND_EXEC");
    }

    @Test
    void highAmountOrderSuspendsWithPersistedCheckpointAndResumesIdempotentlyOnHumanApproval() {
        InMemoryAfterSaleHarness harness = new InMemoryAfterSaleHarness();
        AfterSaleOrchestrator orchestrator = harness.orchestrator();
        String merchant = "merchant_beta";

        // 第一阶段：¥399 大额故障单触发风控阈值 -> 持久化 Checkpoint 快照并挂起为 WAITING_APPROVAL，释放线程且暂不扣款
        AfterSaleProcessResult suspended = orchestrator.processCustomerRequest(
                merchant,
                "buyer_lin",
                "ORD-1002",
                "140W 充电器插上有很响的滋滋电流声故障，申请退货退款"
        );

        assertThat(suspended.status()).isEqualTo(AfterSaleTicket.STATUS_WAITING_APPROVAL);
        assertThat(suspended.refundRecord()).isNull();
        assertThat(suspended.ticket().checkpointJson()).contains("ORD-1002", "EXCEEDS_AUTO_REFUND_LIMIT");
        assertThat(harness.orderStore().findOrder(merchant, "ORD-1002").refundedAmountFen()).isZero();

        String ticketNo = suspended.ticket().ticketNo();

        // 第二阶段：商家在后台点击「同意退款」-> 从持久化 Checkpoint 恢复并完成退款
        AfterSaleProcessResult resumed = orchestrator.resumeFromApproval(
                merchant, ticketNo, true, "merchant_beta", "核实充电器批次异响，同意全额退"
        );

        assertThat(resumed.status()).isEqualTo(AfterSaleTicket.STATUS_REFUNDED);
        assertThat(resumed.refundRecord()).isNotNull();
        assertThat(resumed.refundRecord().refundAmountFen()).isEqualTo(39900);
        assertThat(resumed.refundRecord().triggerMode()).isEqualTo("HUMAN_APPROVED");
        assertThat(harness.orderStore().findOrder(merchant, "ORD-1002").refundedAmountFen()).isEqualTo(39900);

        // 第三阶段：商家手抖二次重复点击「同意退款」-> 100% 幂等返回同一笔退款单，不报错不双退
        AfterSaleProcessResult duplicateClick = orchestrator.resumeFromApproval(
                merchant, ticketNo, true, "merchant_beta", "重复点击"
        );
        assertThat(duplicateClick.refundRecord().refundNo()).isEqualTo(resumed.refundRecord().refundNo());
        assertThat(harness.refundStore().listByMerchant(merchant)).hasSize(1);
    }

    @Test
    void policySearchSelfHealsBm25IndexFromPersistentStoreAfterMemoryClear() {
        InMemoryAfterSaleHarness harness = new InMemoryAfterSaleHarness();
        String merchant = "merchant_gamma";
        harness.bootstrapService().ensureInitialized(merchant);

        // 模拟 JVM 进程重启后 BM25 内存索引为空
        harness.bm25Manager().deleteByUserID("policy:" + merchant);
        assertThat(harness.bm25Manager().retrieve("policy:" + merchant, "质量故障耳机无声")).isEmpty();

        // 调用检索时自动从持久化 PolicyClauseStore 回源重建 BM25 索引
        List<PolicyClause> hits = harness.policySearchService().searchRelevantClauses(merchant, "CLAUSE-01 蓝牙耳机无声", 3);
        assertThat(hits).isNotEmpty();
        assertThat(hits).extracting(PolicyClause::clauseId).contains("CLAUSE-01");
        assertThat(harness.bm25Manager().retrieve("policy:" + merchant, "CLAUSE-01")).isNotEmpty();
    }
}
