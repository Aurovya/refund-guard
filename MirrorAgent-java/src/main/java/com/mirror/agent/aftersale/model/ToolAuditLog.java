package com.mirror.agent.aftersale.model;

import java.time.LocalDateTime;

/**
 * 工具调用与确定性风控裁决全链路审计日志
 */
public record ToolAuditLog(
        long id,
        String ticketNo,
        String merchantId,
        String stepType,
        String inputJson,
        String outputJson,
        String decision,
        LocalDateTime createdAt
) {
}
