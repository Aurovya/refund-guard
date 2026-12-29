package com.mirror.agent.aftersale.model;

/**
 * 结构化售后政策条款分块
 */
public record PolicyClause(
        String clauseId,
        String docName,
        String clauseTitle,
        String content,
        String sha256
) {
}
