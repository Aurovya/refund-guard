-- Phase 1: 可控型 AI 售后与退款处理平台核心表结构

CREATE TABLE IF NOT EXISTS merchant_risk_rules (
    merchant_id VARCHAR(128) NOT NULL,
    auto_refund_limit_fen INT NOT NULL DEFAULT 20000,
    max_after_sale_days INT NOT NULL DEFAULT 7,
    require_clause_citation TINYINT(1) NOT NULL DEFAULT 1,
    block_unpacked_non_quality TINYINT(1) NOT NULL DEFAULT 1,
    updated_at DATETIME DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    PRIMARY KEY (merchant_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE IF NOT EXISTS policy_chunks (
    id BIGINT NOT NULL AUTO_INCREMENT,
    merchant_id VARCHAR(128) NOT NULL,
    doc_name VARCHAR(256) NOT NULL,
    clause_id VARCHAR(64) NOT NULL,
    clause_title VARCHAR(256) NOT NULL,
    content TEXT NOT NULL,
    sha256 VARCHAR(64) NOT NULL,
    created_at DATETIME DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (id),
    UNIQUE KEY uk_policy_merchant_clause (merchant_id, clause_id),
    KEY idx_policy_merchant (merchant_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE IF NOT EXISTS shop_orders (
    id BIGINT NOT NULL AUTO_INCREMENT,
    order_no VARCHAR(64) NOT NULL,
    merchant_id VARCHAR(128) NOT NULL,
    buyer_nick VARCHAR(128) NOT NULL,
    item_title VARCHAR(256) NOT NULL,
    item_category VARCHAR(64) NOT NULL DEFAULT '数码配件',
    paid_amount_fen INT NOT NULL,
    refunded_amount_fen INT NOT NULL DEFAULT 0,
    order_status VARCHAR(32) NOT NULL,
    logistics_status VARCHAR(128) NOT NULL DEFAULT '',
    is_unpacked TINYINT(1) NOT NULL DEFAULT 0,
    paid_at DATETIME NOT NULL,
    delivered_at DATETIME NULL,
    created_at DATETIME DEFAULT CURRENT_TIMESTAMP,
    updated_at DATETIME DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    PRIMARY KEY (id),
    UNIQUE KEY uk_merchant_order_no (merchant_id, order_no),
    KEY idx_shop_orders_merchant_created (merchant_id, created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE IF NOT EXISTS after_sale_tickets (
    id BIGINT NOT NULL AUTO_INCREMENT,
    ticket_no VARCHAR(64) NOT NULL,
    merchant_id VARCHAR(128) NOT NULL,
    order_no VARCHAR(64) NOT NULL,
    buyer_nick VARCHAR(128) NOT NULL,
    status VARCHAR(32) NOT NULL,
    reason_type VARCHAR(32) NOT NULL DEFAULT 'UNKNOWN',
    issue_summary VARCHAR(512) NOT NULL DEFAULT '',
    customer_message TEXT NULL,
    requested_amount_fen INT NOT NULL DEFAULT 0,
    approved_amount_fen INT NOT NULL DEFAULT 0,
    hit_clause_id VARCHAR(64) NULL,
    hit_clause_quote TEXT NULL,
    risk_level VARCHAR(20) NOT NULL DEFAULT 'LOW',
    risk_reason VARCHAR(512) NULL,
    ai_reply TEXT NULL,
    checkpoint_json MEDIUMTEXT NULL,
    reviewer_id VARCHAR(128) NULL,
    reviewer_note VARCHAR(512) NULL,
    billed TINYINT(1) NOT NULL DEFAULT 0,
    version INT NOT NULL DEFAULT 0,
    created_at DATETIME DEFAULT CURRENT_TIMESTAMP,
    updated_at DATETIME DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    resolved_at DATETIME NULL,
    PRIMARY KEY (id),
    UNIQUE KEY uk_ticket_no (ticket_no),
    KEY idx_tickets_merchant_status (merchant_id, status, updated_at),
    KEY idx_tickets_merchant_order (merchant_id, order_no)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE IF NOT EXISTS refund_records (
    id BIGINT NOT NULL AUTO_INCREMENT,
    refund_no VARCHAR(64) NOT NULL,
    ticket_no VARCHAR(64) NOT NULL,
    order_no VARCHAR(64) NOT NULL,
    merchant_id VARCHAR(128) NOT NULL,
    refund_amount_fen INT NOT NULL,
    status VARCHAR(20) NOT NULL,
    trigger_mode VARCHAR(32) NOT NULL,
    idempotency_key VARCHAR(160) NOT NULL,
    created_at DATETIME DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (id),
    UNIQUE KEY uk_refund_no (refund_no),
    UNIQUE KEY uk_refund_idempotency (idempotency_key),
    KEY idx_refund_merchant_created (merchant_id, created_at),
    KEY idx_refund_ticket (ticket_no)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE IF NOT EXISTS tool_audit_logs (
    id BIGINT NOT NULL AUTO_INCREMENT,
    ticket_no VARCHAR(64) NOT NULL,
    merchant_id VARCHAR(128) NOT NULL,
    step_type VARCHAR(32) NOT NULL,
    input_json MEDIUMTEXT NULL,
    output_json MEDIUMTEXT NULL,
    decision VARCHAR(64) NOT NULL DEFAULT '',
    created_at DATETIME(3) DEFAULT CURRENT_TIMESTAMP(3),
    PRIMARY KEY (id),
    KEY idx_audit_ticket (ticket_no, id),
    KEY idx_audit_merchant_created (merchant_id, created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- 扩展现有用量与计费账本表以支撑工单级成本归因与按结果幂等计费
ALTER TABLE llm_usage_records
    ADD COLUMN ticket_no VARCHAR(64) NULL AFTER user_id,
    ADD KEY idx_llm_usage_ticket (ticket_no);

ALTER TABLE billing_credit_ledger
    ADD UNIQUE KEY uk_credit_user_reason_ref (user_id, reason, reference_id);
