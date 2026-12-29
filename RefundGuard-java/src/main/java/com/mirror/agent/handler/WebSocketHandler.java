package com.mirror.agent.handler;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.mirror.agent.aftersale.graph.AfterSaleOrchestrator;
import com.mirror.agent.aftersale.model.AfterSaleProcessResult;
import com.mirror.agent.aftersale.model.AfterSaleTicket;
import com.mirror.agent.auth.JwtService;
import com.mirror.agent.config.AppConfig;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.*;
import org.springframework.web.socket.handler.TextWebSocketHandler;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.*;

/**
 * RefundGuard 实时售后 WebSocket 处理器：
 * - 保留首帧 JWT 认证与有界线程池保护
 * - 支持顾客实时发送售后诉求（customer_message），并将高风险挂起单实时推送给同商家审批工作台
 */
@Slf4j
@Component
public class WebSocketHandler extends TextWebSocketHandler {

    private final ObjectMapper objectMapper = new ObjectMapper().registerModule(new JavaTimeModule());
    private final AfterSaleOrchestrator orchestrator;
    private final JwtService jwtService;
    private final boolean authEnabled;
    private final long authTimeoutMs;

    private final Map<String, WsClient> sessions = new ConcurrentHashMap<>();
    private final ExecutorService asyncExecutor;
    private final ScheduledExecutorService authTimeoutExecutor;

    public WebSocketHandler(AfterSaleOrchestrator orchestrator,
                            JwtService jwtService,
                            AppConfig appConfig) {
        this.orchestrator = orchestrator;
        this.jwtService = jwtService;
        this.authEnabled = appConfig.getAuth().isEnabled();
        this.authTimeoutMs = appConfig.getSecurity().getWebSocketAuthTimeoutMs();

        int maxTasks = Math.max(1, appConfig.getSecurity().getMaxConcurrentTasks());
        int queueCap = Math.max(1, appConfig.getSecurity().getTaskQueueCapacity());
        this.asyncExecutor = new ThreadPoolExecutor(
                maxTasks, maxTasks, 60L, TimeUnit.SECONDS,
                new ArrayBlockingQueue<>(queueCap),
                r -> {
                    Thread t = new Thread(r, "refundguard-ws-worker");
                    t.setDaemon(true);
                    return t;
                },
                new ThreadPoolExecutor.AbortPolicy()
        );
        this.authTimeoutExecutor = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "refundguard-ws-auth-timeout");
            t.setDaemon(true);
            return t;
        });
    }

    @PreDestroy
    public void shutdown() {
        authTimeoutExecutor.shutdownNow();
        asyncExecutor.shutdownNow();
    }

    private static class WsClient {
        WebSocketSession conn;
        String merchantId;
        volatile boolean authenticated;
        ScheduledFuture<?> authTimeout;
    }

    @Override
    public void afterConnectionEstablished(WebSocketSession session) {
        WsClient client = new WsClient();
        client.conn = session;
        client.authenticated = !authEnabled;
        client.merchantId = authEnabled ? null : "anonymous";
        sessions.put(session.getId(), client);

        if (authEnabled && authTimeoutMs > 0) {
            client.authTimeout = authTimeoutExecutor.schedule(() -> {
                sendJson(session, Map.of("type", "error", "message", "连接认证超时，请重新登录"));
                closeQuietly(session, CloseStatus.POLICY_VIOLATION);
            }, authTimeoutMs, TimeUnit.MILLISECONDS);
        } else if (!authEnabled) {
            sendJson(session, Map.of("type", "connected", "merchantId", "anonymous"));
        }
    }

    @Override
    protected void handleTextMessage(WebSocketSession session, TextMessage message) {
        WsClient client = sessions.get(session.getId());
        if (client == null) {
            return;
        }
        try {
            JsonNode root = objectMapper.readTree(message.getPayload());
            String type = root.path("type").asText("");
            if ("ping".equals(type)) {
                sendJson(session, Map.of("type", "pong"));
                return;
            }
            if ("auth".equals(type)) {
                handleAuth(client, root.path("token").asText(""));
                return;
            }
            if (!client.authenticated) {
                sendJson(session, Map.of("type", "error", "message", "请先完成身份认证"));
                return;
            }
            if ("customer_message".equals(type)) {
                String orderNo = root.path("orderNo").asText(null);
                String buyerNick = root.path("buyerNick").asText(null);
                String content = root.path("content").asText("");
                submitAfterSaleTask(client, orderNo, buyerNick, content);
            }
        } catch (Exception e) {
            log.warn("[WS] 解析客户端消息失败: {}", e.getMessage());
            sendJson(session, Map.of("type", "error", "message", "消息格式不正确"));
        }
    }

    @Override
    public void afterConnectionClosed(WebSocketSession session, CloseStatus status) {
        WsClient removed = sessions.remove(session.getId());
        if (removed != null && removed.authTimeout != null) {
            removed.authTimeout.cancel(false);
        }
    }

    private void handleAuth(WsClient client, String token) {
        try {
            String merchantId = jwtService.validateToken(token);
            client.merchantId = merchantId;
            client.authenticated = true;
            if (client.authTimeout != null) {
                client.authTimeout.cancel(false);
            }
            sendJson(client.conn, Map.of("type", "connected", "merchantId", merchantId));
        } catch (Exception e) {
            sendJson(client.conn, Map.of("type", "error", "message", "JWT 认证失败"));
            closeQuietly(client.conn, CloseStatus.POLICY_VIOLATION);
        }
    }

    private void submitAfterSaleTask(WsClient client, String orderNo, String buyerNick, String content) {
        try {
            asyncExecutor.submit(() -> {
                try {
                    AfterSaleProcessResult result = orchestrator.processCustomerRequest(
                            client.merchantId, buyerNick, orderNo, content);
                    Map<String, Object> payload = new LinkedHashMap<>();
                    payload.put("type", "aftersale_result");
                    payload.put("result", result);
                    sendJson(client.conn, payload);

                    if (AfterSaleTicket.STATUS_WAITING_APPROVAL.equals(result.status())) {
                        broadcastToMerchant(client.merchantId, Map.of(
                                "type", "approval_todo_push",
                                "ticketNo", result.ticket().ticketNo(),
                                "orderNo", result.ticket().orderNo(),
                                "riskReason", result.riskReason() == null ? "" : result.riskReason()
                        ));
                    }
                } catch (Exception ex) {
                    log.warn("[WS] 售后编排执行异常: {}", ex.getMessage());
                    sendJson(client.conn, Map.of("type", "error", "message", "售后处理异常: " + ex.getMessage()));
                }
            });
        } catch (RejectedExecutionException full) {
            sendJson(client.conn, Map.of("type", "error", "message", "当前售后请求较多，请稍后重试"));
        }
    }

    public void broadcastToMerchant(String merchantId, Map<String, Object> payload) {
        for (WsClient client : sessions.values()) {
            if (client.authenticated && merchantId.equals(client.merchantId)) {
                sendJson(client.conn, payload);
            }
        }
    }

    private void sendJson(WebSocketSession session, Object payload) {
        if (session == null || !session.isOpen()) {
            return;
        }
        try {
            synchronized (session) {
                session.sendMessage(new TextMessage(objectMapper.writeValueAsString(payload)));
            }
        } catch (Exception e) {
            log.debug("[WS] 推送消息失败: {}", e.getMessage());
        }
    }

    private static void closeQuietly(WebSocketSession session, CloseStatus status) {
        try {
            if (session != null && session.isOpen()) {
                session.close(status);
            }
        } catch (Exception ignored) {
        }
    }
}
