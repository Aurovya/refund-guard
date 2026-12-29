package com.mirror.agent.aftersale.service;

import com.mirror.agent.aftersale.InMemoryAfterSaleHarness;
import com.mirror.agent.aftersale.model.AfterSaleTicket;
import com.mirror.agent.aftersale.model.RefundRecord;
import com.mirror.agent.aftersale.model.ShopOrder;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.*;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

class IdempotentRefundConcurrencyTest {

    @Test
    void twentyConcurrentRefundRequestsProduceExactlyOneRefundAndZeroOverDeduction() throws Exception {
        InMemoryAfterSaleHarness harness = new InMemoryAfterSaleHarness();
        String merchantId = "shop_concurrency";
        LocalDateTime now = LocalDateTime.now();

        harness.orderStore().insertIgnore(new ShopOrder(
                "ORD-2001", merchantId, "buyer_lin", "氮化镓 140W 桌面充", "充电设备",
                39900, 0, "DELIVERED", "顺丰已签收", true, now.minusDays(4), now.minusDays(2)
        ));
        harness.ticketStore().create(new AfterSaleTicket(
                "TK-CONC-01", merchantId, "ORD-2001", "buyer_lin",
                AfterSaleTicket.STATUS_WAITING_APPROVAL, "QUALITY_ISSUE",
                "大额质量故障待审批", "电流声很大", 39900, 39900,
                "CLAUSE-01", "7天质量问题免费退全款", "HIGH", "超自动上限",
                "已转人工", "{}", null, null, false, 0, now, now, null
        ));

        IdempotentRefundExecutor executor = harness.refundExecutor();

        int threadCount = 20;
        ExecutorService pool = Executors.newFixedThreadPool(threadCount);
        CountDownLatch ready = new CountDownLatch(threadCount);
        CountDownLatch startGun = new CountDownLatch(1);
        List<Future<RefundRecord>> futures = new ArrayList<>();

        for (int i = 0; i < threadCount; i++) {
            futures.add(pool.submit(() -> {
                ready.countDown();
                startGun.await(5, TimeUnit.SECONDS);
                return executor.executeRefund(
                        merchantId,
                        "TK-CONC-01",
                        39900,
                        "HUMAN_APPROVED",
                        "boss_zhang",
                        "同意退款",
                        "已为您办理退款 ¥399.00"
                );
            }));
        }

        assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
        startGun.countDown();

        List<RefundRecord> results = new ArrayList<>();
        for (Future<RefundRecord> f : futures) {
            results.add(f.get(10, TimeUnit.SECONDS));
        }
        pool.shutdownNow();

        // 断言 1：20 个并发线程全部幂等拿到同一笔退款流水号，没有任何双退或异常脏数据
        Set<String> distinctRefundNos = results.stream().map(RefundRecord::refundNo).collect(Collectors.toSet());
        assertThat(distinctRefundNos).hasSize(1);

        // 断言 2：退款账本表严格只有 1 条记录
        List<RefundRecord> storedRefunds = harness.refundStore().listByMerchant(merchantId);
        assertThat(storedRefunds).hasSize(1);
        assertThat(storedRefunds.getFirst().refundAmountFen()).isEqualTo(39900);

        // 断言 3：订单已退金额严格为 39900 分（绝未扣成 39900 * N），状态跃迁为 REFUNDED
        ShopOrder finalOrder = harness.orderStore().findOrder(merchantId, "ORD-2001");
        assertThat(finalOrder.refundedAmountFen()).isEqualTo(39900);
        assertThat(finalOrder.refundableAmountFen()).isZero();
        assertThat(finalOrder.orderStatus()).isEqualTo("REFUNDED");

        // 断言 4：工单 CAS 版本号严格只递增 1 次，终态为 REFUNDED
        AfterSaleTicket finalTicket = harness.ticketStore().findTicket(merchantId, "TK-CONC-01");
        assertThat(finalTicket.status()).isEqualTo(AfterSaleTicket.STATUS_REFUNDED);
        assertThat(finalTicket.version()).isEqualTo(1);
    }
}
