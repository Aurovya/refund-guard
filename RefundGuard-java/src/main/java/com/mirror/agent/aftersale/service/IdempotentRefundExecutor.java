package com.mirror.agent.aftersale.service;

import com.mirror.agent.aftersale.model.AfterSaleTicket;
import com.mirror.agent.aftersale.model.RefundRecord;
import com.mirror.agent.aftersale.model.ShopOrder;
import com.mirror.agent.aftersale.store.AuditLogStore;
import com.mirror.agent.aftersale.store.OrderStore;
import com.mirror.agent.aftersale.store.RefundStore;
import com.mirror.agent.aftersale.store.TicketStore;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.Collections;
import java.util.List;
import java.util.UUID;

/**
 * 三重防重幂等退款执行器：
 * 1. 事务外获取 Redis 分布式互斥锁（Lua 原子校验 value 解锁，确保数据库事务先提交、后释放锁）
 * 2. 工单状态机乐观锁 CAS（status + version）+ 订单行级悲观锁（SELECT ... FOR UPDATE）
 * 3. refund_records 全局唯一幂等键（uk_refund_idempotency）数据库兜底
 */
@Slf4j
@Service
public class IdempotentRefundExecutor {

    private static final String LOCK_PREFIX = "mirror:lock:refund:";
    private static final Duration LOCK_TTL = Duration.ofSeconds(10);
    private static final DefaultRedisScript<Long> UNLOCK_SCRIPT = new DefaultRedisScript<>(
            "if redis.call('get', KEYS[1]) == ARGV[1] then return redis.call('del', KEYS[1]) else return 0 end",
            Long.class
    );

    private final StringRedisTemplate redisTemplate;
    private final TransactionTemplate transactionTemplate;
    private final TicketStore ticketStore;
    private final OrderStore orderStore;
    private final RefundStore refundStore;
    private final AuditLogStore auditLogStore;

    @Autowired
    public IdempotentRefundExecutor(@Autowired(required = false) StringRedisTemplate redisTemplate,
                                    TransactionTemplate transactionTemplate,
                                    TicketStore ticketStore,
                                    OrderStore orderStore,
                                    RefundStore refundStore,
                                    AuditLogStore auditLogStore) {
        this.redisTemplate = redisTemplate;
        this.transactionTemplate = transactionTemplate;
        this.ticketStore = ticketStore;
        this.orderStore = orderStore;
        this.refundStore = refundStore;
        this.auditLogStore = auditLogStore;
    }

    public static String buildIdempotencyKey(String merchantId, String orderNo, String ticketNo) {
        return "REFUND:" + merchantId + ":" + orderNo + ":" + ticketNo;
    }

    public RefundRecord executeRefund(String merchantId,
                                      String ticketNo,
                                      int refundAmountFen,
                                      String triggerMode,
                                      String reviewerId,
                                      String reviewerNote,
                                      String finalReply) {
        AfterSaleTicket snapshot = ticketStore.findTicket(merchantId, ticketNo);
        if (snapshot == null) {
            throw new IllegalArgumentException("售后工单不存在: " + ticketNo);
        }
        String orderNo = snapshot.orderNo();
        String idempotencyKey = buildIdempotencyKey(merchantId, orderNo, ticketNo);

        // 快速幂等短路：若已存在成功流水，直接原样返回
        RefundRecord existing = refundStore.findByIdempotencyKey(idempotencyKey);
        if (existing != null) {
            return existing;
        }

        String lockKey = LOCK_PREFIX + merchantId + ":" + orderNo;
        String lockToken = UUID.randomUUID().toString();
        boolean locked = tryAcquireRedisLock(lockKey, lockToken);
        if (!locked) {
            // 并发线程正在执行同一订单退款：短暂自旋等待其提交后读取幂等结果，不抛脏错也不双退
            RefundRecord waited = waitForConcurrentResult(idempotencyKey);
            if (waited != null) {
                return waited;
            }
            throw new IllegalStateException("订单正在处理退款中，请勿重复提交: " + orderNo);
        }

        try {
            return transactionTemplate.execute(status ->
                    doExecuteInTransaction(merchantId, ticketNo, orderNo, refundAmountFen,
                            triggerMode, reviewerId, reviewerNote, finalReply, idempotencyKey));
        } finally {
            releaseRedisLock(lockKey, lockToken);
        }
    }

    private RefundRecord doExecuteInTransaction(String merchantId,
                                                String ticketNo,
                                                String orderNo,
                                                int refundAmountFen,
                                                String triggerMode,
                                                String reviewerId,
                                                String reviewerNote,
                                                String finalReply,
                                                String idempotencyKey) {
        RefundRecord existing = refundStore.findByIdempotencyKey(idempotencyKey);
        if (existing != null) {
            return existing;
        }

        AfterSaleTicket currentTicket = ticketStore.findTicket(merchantId, ticketNo);
        if (currentTicket == null) {
            throw new IllegalArgumentException("售后工单不存在: " + ticketNo);
        }
        if (AfterSaleTicket.STATUS_REFUNDED.equals(currentTicket.status())) {
            RefundRecord record = refundStore.findByIdempotencyKey(idempotencyKey);
            if (record != null) {
                return record;
            }
        }

        ShopOrder lockedOrder = orderStore.findOrderForUpdate(merchantId, orderNo);
        if (lockedOrder == null) {
            throw new IllegalArgumentException("关联订单不存在: " + orderNo);
        }

        int effectiveAmount = refundAmountFen > 0 ? refundAmountFen : currentTicket.approvedAmountFen();
        if (effectiveAmount <= 0 || effectiveAmount > lockedOrder.refundableAmountFen()) {
            // 若另一并发事务刚刚完成了同一工单退款，等待其流水落库后幂等返回
            RefundRecord raceWinner = refundStore.findByIdempotencyKey(idempotencyKey);
            if (raceWinner == null) {
                raceWinner = waitForConcurrentResult(idempotencyKey);
            }
            if (raceWinner != null) {
                return raceWinner;
            }
            throw new IllegalStateException(String.format(
                    "退款金额非法或超出订单剩余可退余额（申请=%d分, 剩余可退=%d分）",
                    effectiveAmount, lockedOrder.refundableAmountFen()));
        }

        List<String> allowedFrom = List.of(
                AfterSaleTicket.STATUS_EVALUATING,
                AfterSaleTicket.STATUS_AUTO_APPROVED,
                AfterSaleTicket.STATUS_WAITING_APPROVAL,
                AfterSaleTicket.STATUS_HUMAN_APPROVED
        );
        boolean casWon = ticketStore.casTransitionStatus(
                merchantId,
                ticketNo,
                allowedFrom,
                currentTicket.version(),
                AfterSaleTicket.STATUS_REFUNDED,
                effectiveAmount,
                reviewerId,
                reviewerNote,
                finalReply,
                LocalDateTime.now()
        );
        if (!casWon) {
            RefundRecord raceWinner = refundStore.findByIdempotencyKey(idempotencyKey);
            if (raceWinner == null) {
                raceWinner = waitForConcurrentResult(idempotencyKey);
            }
            if (raceWinner != null) {
                return raceWinner;
            }
            throw new IllegalStateException("工单状态已变更，无法执行退款: " + currentTicket.status());
        }

        boolean orderUpdated = orderStore.applyRefund(merchantId, orderNo, effectiveAmount);
        if (!orderUpdated) {
            throw new IllegalStateException("订单余额扣减失败，存在超额或并发冲突: " + orderNo);
        }

        RefundRecord newRecord = new RefundRecord(
                "RF-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12).toUpperCase(),
                ticketNo,
                orderNo,
                merchantId,
                effectiveAmount,
                "SUCCESS",
                triggerMode,
                idempotencyKey,
                LocalDateTime.now()
        );

        try {
            refundStore.insert(newRecord);
        } catch (DuplicateKeyException dup) {
            RefundRecord winner = refundStore.findByIdempotencyKey(idempotencyKey);
            if (winner != null) {
                return winner;
            }
            throw dup;
        }

        auditLogStore.append(
                ticketNo,
                merchantId,
                "REFUND_EXEC",
                String.format("{\"orderNo\":\"%s\",\"amountFen\":%d,\"triggerMode\":\"%s\"}",
                        orderNo, effectiveAmount, triggerMode),
                String.format("{\"refundNo\":\"%s\",\"idempotencyKey\":\"%s\"}",
                        newRecord.refundNo(), idempotencyKey),
                "SUCCESS"
        );
        return newRecord;
    }

    private boolean tryAcquireRedisLock(String lockKey, String lockToken) {
        if (redisTemplate == null) {
            return true;
        }
        try {
            Boolean ok = redisTemplate.opsForValue().setIfAbsent(lockKey, lockToken, LOCK_TTL);
            return Boolean.TRUE.equals(ok);
        } catch (Exception e) {
            log.warn("[RefundExecutor] Redis 锁服务暂不可用，降级依赖数据库行锁 + CAS + 唯一幂等键兜底: {}", e.getMessage());
            return true;
        }
    }

    private void releaseRedisLock(String lockKey, String lockToken) {
        if (redisTemplate == null) {
            return;
        }
        try {
            redisTemplate.execute(UNLOCK_SCRIPT, Collections.singletonList(lockKey), lockToken);
        } catch (Exception e) {
            log.warn("[RefundExecutor] 释放 Redis 锁异常（等待 TTL 自动过期）: {}", e.getMessage());
        }
    }

    private RefundRecord waitForConcurrentResult(String idempotencyKey) {
        for (int i = 0; i < 15; i++) {
            try {
                Thread.sleep(20L);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                return null;
            }
            RefundRecord existing = refundStore.findByIdempotencyKey(idempotencyKey);
            if (existing != null) {
                return existing;
            }
        }
        return null;
    }
}
