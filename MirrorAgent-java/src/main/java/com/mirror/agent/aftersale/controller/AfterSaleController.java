package com.mirror.agent.aftersale.controller;

import com.mirror.agent.aftersale.graph.AfterSaleOrchestrator;
import com.mirror.agent.aftersale.model.*;
import com.mirror.agent.aftersale.service.DemoMerchantBootstrapService;
import com.mirror.agent.aftersale.store.*;
import com.mirror.agent.auth.JwtService;
import com.mirror.agent.config.AppConfig;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 可控型 AI 售后与退款处理平台核心 REST 接口（顾客对话入口 + 商家订单/风控/人工一键审批台）
 */
@RestController
@RequestMapping("/api/aftersale")
@RequiredArgsConstructor
public class AfterSaleController {

    private final JwtService jwtService;
    private final AppConfig appConfig;
    private final DemoMerchantBootstrapService bootstrapService;
    private final AfterSaleOrchestrator orchestrator;
    private final OrderStore orderStore;
    private final PolicyClauseStore policyClauseStore;
    private final RiskRuleStore riskRuleStore;
    private final TicketStore ticketStore;
    private final RefundStore refundStore;
    private final AuditLogStore auditLogStore;

    @GetMapping("/overview")
    public ResponseEntity<?> overview(@RequestHeader(value = "Authorization", required = false) String auth) {
        String merchant = resolveMerchant(auth);
        if (merchant == null) {
            return unauthorized();
        }
        MerchantRiskRule rule = bootstrapService.ensureInitialized(merchant);
        List<ShopOrder> orders = orderStore.listOrders(merchant);
        List<AfterSaleTicket> tickets = ticketStore.listTickets(merchant, null);
        List<RefundRecord> refunds = refundStore.listByMerchant(merchant);

        long waitingCount = tickets.stream()
                .filter(t -> AfterSaleTicket.STATUS_WAITING_APPROVAL.equals(t.status()))
                .count();
        long refundedCount = tickets.stream()
                .filter(t -> AfterSaleTicket.STATUS_REFUNDED.equals(t.status()))
                .count();
        long rejectedCount = tickets.stream()
                .filter(t -> AfterSaleTicket.STATUS_REJECTED.equals(t.status()))
                .count();
        long highRiskIntercepted = tickets.stream()
                .filter(t -> "HIGH".equals(t.riskLevel()) || "BLOCKED".equals(t.riskLevel()))
                .count();
        int totalRefundedFen = refunds.stream()
                .filter(r -> "SUCCESS".equals(r.status()))
                .mapToInt(RefundRecord::refundAmountFen)
                .sum();

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("merchantId", merchant);
        body.put("totalOrders", orders.size());
        body.put("totalTickets", tickets.size());
        body.put("waitingApprovalCount", waitingCount);
        body.put("refundedCount", refundedCount);
        body.put("rejectedCount", rejectedCount);
        body.put("highRiskInterceptedCount", highRiskIntercepted);
        body.put("totalRefundedAmountFen", totalRefundedFen);
        body.put("riskRule", rule);
        return ResponseEntity.ok(body);
    }

    @GetMapping("/orders")
    public ResponseEntity<?> orders(@RequestHeader(value = "Authorization", required = false) String auth) {
        String merchant = resolveMerchant(auth);
        if (merchant == null) {
            return unauthorized();
        }
        bootstrapService.ensureInitialized(merchant);
        return ResponseEntity.ok(Map.of("items", orderStore.listOrders(merchant)));
    }

    @GetMapping("/policies")
    public ResponseEntity<?> policies(@RequestHeader(value = "Authorization", required = false) String auth) {
        String merchant = resolveMerchant(auth);
        if (merchant == null) {
            return unauthorized();
        }
        bootstrapService.ensureInitialized(merchant);
        return ResponseEntity.ok(Map.of("items", policyClauseStore.listByMerchant(merchant)));
    }

    @GetMapping("/risk-rules")
    public ResponseEntity<?> getRiskRules(@RequestHeader(value = "Authorization", required = false) String auth) {
        String merchant = resolveMerchant(auth);
        if (merchant == null) {
            return unauthorized();
        }
        return ResponseEntity.ok(bootstrapService.ensureInitialized(merchant));
    }

    @PostMapping("/risk-rules")
    public ResponseEntity<?> updateRiskRules(@RequestHeader(value = "Authorization", required = false) String auth,
                                             @RequestBody Map<String, Object> body) {
        String merchant = resolveMerchant(auth);
        if (merchant == null) {
            return unauthorized();
        }
        MerchantRiskRule current = riskRuleStore.getOrInit(merchant);
        int limitFen = body.containsKey("autoRefundLimitFen")
                ? Integer.parseInt(String.valueOf(body.get("autoRefundLimitFen")))
                : current.autoRefundLimitFen();
        int maxDays = body.containsKey("maxAfterSaleDays")
                ? Integer.parseInt(String.valueOf(body.get("maxAfterSaleDays")))
                : current.maxAfterSaleDays();
        boolean reqClause = body.containsKey("requireClauseCitation")
                ? Boolean.parseBoolean(String.valueOf(body.get("requireClauseCitation")))
                : current.requireClauseCitation();
        boolean blockUnpacked = body.containsKey("blockUnpackedNonQuality")
                ? Boolean.parseBoolean(String.valueOf(body.get("blockUnpackedNonQuality")))
                : current.blockUnpackedNonQuality();

        MerchantRiskRule updated = riskRuleStore.upsert(new MerchantRiskRule(
                merchant, limitFen, maxDays, reqClause, blockUnpacked, LocalDateTime.now()));
        return ResponseEntity.ok(updated);
    }

    @PostMapping("/chat")
    public ResponseEntity<?> customerChat(@RequestHeader(value = "Authorization", required = false) String auth,
                                          @RequestBody Map<String, Object> body) {
        String merchant = resolveMerchant(auth);
        if (merchant == null) {
            return unauthorized();
        }
        String orderNo = body.get("orderNo") == null ? null : String.valueOf(body.get("orderNo")).trim();
        String buyerNick = body.get("buyerNick") == null ? null : String.valueOf(body.get("buyerNick")).trim();
        String message = body.get("message") == null ? "" : String.valueOf(body.get("message")).trim();
        if (message.isEmpty()) {
            return ResponseEntity.badRequest().body(Map.of("error", "售后消息内容不能为空"));
        }
        try {
            AfterSaleProcessResult result = orchestrator.processCustomerRequest(merchant, buyerNick, orderNo, message);
            return ResponseEntity.ok(result);
        } catch (IllegalArgumentException | IllegalStateException e) {
            return ResponseEntity.badRequest().body(Map.of("error", e.getMessage()));
        }
    }

    @GetMapping("/tickets")
    public ResponseEntity<?> tickets(@RequestHeader(value = "Authorization", required = false) String auth,
                                     @RequestParam(value = "status", required = false) String status) {
        String merchant = resolveMerchant(auth);
        if (merchant == null) {
            return unauthorized();
        }
        bootstrapService.ensureInitialized(merchant);
        return ResponseEntity.ok(Map.of("items", ticketStore.listTickets(merchant, status)));
    }

    @GetMapping("/tickets/{ticketNo}")
    public ResponseEntity<?> ticketDetail(@RequestHeader(value = "Authorization", required = false) String auth,
                                          @PathVariable String ticketNo) {
        String merchant = resolveMerchant(auth);
        if (merchant == null) {
            return unauthorized();
        }
        AfterSaleTicket ticket = ticketStore.findTicket(merchant, ticketNo);
        if (ticket == null) {
            return ResponseEntity.status(404).body(Map.of("error", "售后工单不存在"));
        }
        ShopOrder order = orderStore.findOrder(merchant, ticket.orderNo());
        List<ToolAuditLog> logs = auditLogStore.listByTicket(merchant, ticketNo);
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("ticket", ticket);
        resp.put("order", order);
        resp.put("auditLogs", logs);
        return ResponseEntity.ok(resp);
    }

    @PostMapping("/tickets/{ticketNo}/approve")
    public ResponseEntity<?> approveTicket(@RequestHeader(value = "Authorization", required = false) String auth,
                                           @PathVariable String ticketNo,
                                           @RequestBody(required = false) Map<String, Object> body) {
        String merchant = resolveMerchant(auth);
        if (merchant == null) {
            return unauthorized();
        }
        String note = (body == null || body.get("note") == null) ? "" : String.valueOf(body.get("note")).trim();
        try {
            AfterSaleProcessResult result = orchestrator.resumeFromApproval(merchant, ticketNo, true, merchant, note);
            return ResponseEntity.ok(result);
        } catch (IllegalArgumentException e) {
            return ResponseEntity.status(404).body(Map.of("error", e.getMessage()));
        } catch (IllegalStateException e) {
            return ResponseEntity.badRequest().body(Map.of("error", e.getMessage()));
        }
    }

    @PostMapping("/tickets/{ticketNo}/reject")
    public ResponseEntity<?> rejectTicket(@RequestHeader(value = "Authorization", required = false) String auth,
                                          @PathVariable String ticketNo,
                                          @RequestBody(required = false) Map<String, Object> body) {
        String merchant = resolveMerchant(auth);
        if (merchant == null) {
            return unauthorized();
        }
        String note = (body == null || body.get("note") == null) ? "" : String.valueOf(body.get("note")).trim();
        try {
            AfterSaleProcessResult result = orchestrator.resumeFromApproval(merchant, ticketNo, false, merchant, note);
            return ResponseEntity.ok(result);
        } catch (IllegalArgumentException e) {
            return ResponseEntity.status(404).body(Map.of("error", e.getMessage()));
        } catch (IllegalStateException e) {
            return ResponseEntity.badRequest().body(Map.of("error", e.getMessage()));
        }
    }

    @GetMapping("/refunds")
    public ResponseEntity<?> refunds(@RequestHeader(value = "Authorization", required = false) String auth) {
        String merchant = resolveMerchant(auth);
        if (merchant == null) {
            return unauthorized();
        }
        return ResponseEntity.ok(Map.of("items", refundStore.listByMerchant(merchant)));
    }

    private String resolveMerchant(String auth) {
        if (!appConfig.getAuth().isEnabled()) {
            return "anonymous";
        }
        if (auth == null || !auth.startsWith("Bearer ")) {
            return null;
        }
        try {
            return jwtService.validateToken(auth.substring(7));
        } catch (Exception e) {
            return null;
        }
    }

    private static ResponseEntity<?> unauthorized() {
        return ResponseEntity.status(401).body(Map.of("error", "未登录或登录已过期"));
    }
}
