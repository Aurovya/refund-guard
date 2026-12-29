package com.mirror.agent.aftersale.service;

import com.mirror.agent.aftersale.model.PolicyClause;
import com.mirror.agent.aftersale.store.PolicyClauseStore;
import com.mirror.agent.rag.BM25Manager;
import com.mirror.agent.rag.MilvusStore;
import com.mirror.agent.rag.RRFusion;
import com.mirror.agent.rag.RagDocument;
import com.mirror.agent.rag.Reranker;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.util.*;
import java.util.stream.Collectors;

/**
 * 商家售后政策条款检索服务：
 * - 支持从 MySQL policy_chunks 表自动回源重建内存 BM25 索引（解决进程重启后关键词索引丢失问题）
 * - 在线环境融合 Milvus 向量检索 + BM25 + RRFusion + Reranker；离线或单测环境平滑降级至持久化 BM25 + 全量条款兜底
 */
@Slf4j
@Service
public class PolicySearchService {

    private static final String POLICY_NS_PREFIX = "policy:";

    private final PolicyClauseStore policyClauseStore;
    private final BM25Manager bm25Manager;
    private final MilvusStore milvusStore;
    private final Reranker reranker;
    private final RRFusion rrFusion = new RRFusion();

    @Autowired
    public PolicySearchService(PolicyClauseStore policyClauseStore,
                               BM25Manager bm25Manager,
                               @Autowired(required = false) MilvusStore milvusStore,
                               @Autowired(required = false) Reranker reranker) {
        this.policyClauseStore = policyClauseStore;
        this.bm25Manager = bm25Manager;
        this.milvusStore = milvusStore;
        this.reranker = reranker;
    }

    public List<PolicyClause> searchRelevantClauses(String merchantId, String query, int topK) {
        List<PolicyClause> allClauses = policyClauseStore.listByMerchant(merchantId);
        if (allClauses.isEmpty()) {
            return List.of();
        }
        int limit = topK <= 0 ? 4 : topK;
        Map<String, PolicyClause> byClauseId = allClauses.stream()
                .collect(Collectors.toMap(PolicyClause::clauseId, c -> c, (a, b) -> a, LinkedHashMap::new));

        String bm25Key = POLICY_NS_PREFIX + merchantId;
        List<RagDocument> bm25Hits = bm25Manager.retrieve(bm25Key, query == null ? "" : query);
        if (bm25Hits.isEmpty()) {
            // 进程刚启动或首次查询：从 MySQL policy_chunks 自动重建该商家的内存 BM25 索引
            rebuildBm25Index(merchantId, allClauses);
            bm25Hits = bm25Manager.retrieve(bm25Key, query == null ? "" : query);
        }

        List<RagDocument> vectorHits = List.of();
        if (milvusStore != null && query != null && !query.isBlank()) {
            try {
                vectorHits = milvusStore.retrieveByUser(bm25Key, query, limit * 2);
            } catch (Exception e) {
                log.debug("[PolicySearch] Milvus 未就绪，使用持久化 BM25 检索: {}", e.getMessage());
            }
        }

        List<RagDocument> fused = (!vectorHits.isEmpty() && !bm25Hits.isEmpty())
                ? rrFusion.fuse(List.of(vectorHits, bm25Hits), limit * 2)
                : (!bm25Hits.isEmpty() ? bm25Hits : vectorHits);

        if (reranker != null && fused.size() > 1 && query != null && !query.isBlank()) {
            try {
                fused = reranker.rerank(query, fused, limit);
            } catch (Exception e) {
                log.debug("[PolicySearch] Reranker 降级，保留融合排序: {}", e.getMessage());
            }
        }

        List<PolicyClause> resolved = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (RagDocument doc : fused) {
            String cid = extractClauseId(doc);
            if (cid != null && byClauseId.containsKey(cid) && seen.add(cid)) {
                resolved.add(byClauseId.get(cid));
                if (resolved.size() >= limit) {
                    break;
                }
            }
        }

        // 若政策总条款较少（如独立站 5~6 条核心条款），补齐剩余条款确保精确兜底不漏关键例外规则
        for (PolicyClause clause : allClauses) {
            if (resolved.size() >= limit) {
                break;
            }
            if (seen.add(clause.clauseId())) {
                resolved.add(clause);
            }
        }
        return resolved;
    }

    public void rebuildBm25Index(String merchantId, List<PolicyClause> clauses) {
        String bm25Key = POLICY_NS_PREFIX + merchantId;
        if (clauses == null || clauses.isEmpty()) {
            bm25Manager.deleteByUserID(bm25Key);
            return;
        }
        List<RagDocument> docs = clauses.stream().map(c -> toRagDocument(bm25Key, c)).toList();
        bm25Manager.replaceDocuments(bm25Key, docs);
    }

    public static RagDocument toRagDocument(String nsKey, PolicyClause clause) {
        Map<String, Object> meta = new HashMap<>();
        meta.put("clause_id", clause.clauseId());
        meta.put("clause_title", clause.clauseTitle());
        meta.put("doc_name", clause.docName());
        return RagDocument.builder()
                .id(nsKey + ":" + clause.clauseId())
                .userId(nsKey)
                .sourceFile(clause.docName())
                .content("[" + clause.clauseId() + "] " + clause.clauseTitle() + "：" + clause.content())
                .metadata(meta)
                .build();
    }

    private static String extractClauseId(RagDocument doc) {
        if (doc == null) {
            return null;
        }
        if (doc.getMetadata() != null && doc.getMetadata().get("clause_id") != null) {
            return String.valueOf(doc.getMetadata().get("clause_id"));
        }
        String id = doc.getId();
        if (id != null && id.contains(":CLAUSE-")) {
            return id.substring(id.lastIndexOf(':') + 1);
        }
        return null;
    }
}
