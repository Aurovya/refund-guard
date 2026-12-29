package com.mirror.agent.aftersale.store;

import com.mirror.agent.aftersale.model.PolicyClause;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

@Repository
@RequiredArgsConstructor
public class PolicyClauseStore {

    private final JdbcTemplate jdbcTemplate;

    public List<PolicyClause> listByMerchant(String merchantId) {
        return jdbcTemplate.query("""
                        SELECT clause_id, doc_name, clause_title, content, sha256
                        FROM policy_chunks
                        WHERE merchant_id = ?
                        ORDER BY id ASC
                        """,
                (rs, rowNum) -> new PolicyClause(
                        rs.getString("clause_id"),
                        rs.getString("doc_name"),
                        rs.getString("clause_title"),
                        rs.getString("content"),
                        rs.getString("sha256")
                ),
                merchantId);
    }

    @Transactional
    public void replaceAll(String merchantId, List<PolicyClause> clauses) {
        jdbcTemplate.update("DELETE FROM policy_chunks WHERE merchant_id = ?", merchantId);
        for (PolicyClause clause : clauses) {
            insertIgnore(merchantId, clause);
        }
    }

    public void insertIgnore(String merchantId, PolicyClause clause) {
        jdbcTemplate.update("""
                        INSERT IGNORE INTO policy_chunks
                        (merchant_id, doc_name, clause_id, clause_title, content, sha256)
                        VALUES (?, ?, ?, ?, ?, ?)
                        """,
                merchantId,
                clause.docName(),
                clause.clauseId(),
                clause.clauseTitle(),
                clause.content(),
                clause.sha256());
    }
}
