# RefundGuard 系统架构

[返回项目首页](../README.md) · [核心架构原则](#核心架构原则) · [有状态工单编排](#有状态工单编排) · [五道确定性风控](#五道确定性风控) · [三重幂等退款](#三重幂等退款) · [部署指南](DEPLOYMENT.md)

RefundGuard 由一个 React 前端工作台（`RefundGuard-web`）与一个 Spring Boot 后端服务（`RefundGuard-java`）组成，围绕中小独立站的**售后核查、风控拦截、人工一键审批与防重退款**闭环构建。

---

## 核心架构原则

- **读写分离与权限隔离**：大模型只负责理解顾客诉求、检索店铺售后政策条款并输出结构化 `RefundProposal`（提案），**无直接改库或打款权限**。
- **Java 确定性风控守门**：资金放行、售后期校验、拆封例外判断、条款原文溯源和越权话术拦截全部由确定性 Java 代码独立执行。
- **断点挂起释放线程**：遇到高风险或超阈值工单时，将工单状态快照持久化至 MySQL `checkpoint_json` 并立刻结束当前图执行、释放工作线程，避免人工审批期间阻塞线程池。

---

## 请求入口

| 业务操作 | 接口通道 | 后端处理器 |
| :--- | :--- | :--- |
| 商家注册 / 登录 | `POST /api/register`、`POST /api/login` | `AuthController` 签发 Bearer JWT |
| 顾客提交售后申请 | `POST /api/aftersale/chat` | `AfterSaleController` → `AfterSaleOrchestrator` |
| 查询概览 / 订单 / 政策 / 工单 / 退款流水 | `GET /api/aftersale/overview`、`orders`、`policies`、`tickets`、`refunds` | `AfterSaleController` |
| 商家配置风控红线 | `GET / POST /api/aftersale/risk-rules` | `AfterSaleController` → `RiskRuleStore` |
| 商家一键同意 / 驳回审批 | `POST /api/aftersale/tickets/{ticketNo}/approve` / `reject` | `AfterSaleController` → `AfterSaleOrchestrator#resumeFromApproval` |
| 模型用量与额度账单 | `GET /api/usage/summary`、`/api/billing/*` | `UsageController` / `BillingController` |

---

## 有状态工单编排

[AfterSaleOrchestrator](../RefundGuard-java/src/main/java/com/mirror/agent/aftersale/graph/AfterSaleOrchestrator.java) 使用 Spring AI Alibaba `StateGraph` 构建两条有向图：

1. **主受理图（`intakeGraph`）**：
   `START` → `load_facts_and_policy`（查真实订单与政策条款）→ `ai_propose`（生成只读提案）→ `deterministic_risk_guard`（五道硬风控裁决）→ 条件路由：
   - `auto_approve` → `auto_execute_refund`（自动幂等退款）→ `END`
   - `suspend_for_human` → `persist_checkpoint_and_suspend`（序列化 `TicketGraphState` 存入 `after_sale_tickets.checkpoint_json`，更新状态为 `WAITING_APPROVAL` 并立即释放线程）→ `END`
   - `finalize_non_refund` → 更新为 `REJECTED` 或 `INQUIRING` → `END`
2. **审批恢复图（`resumeGraph`）**：
   `START` → `validate_checkpoint`（反序列化持久化快照）→ `apply_human_decision`（商家同意则执行幂等退款，驳回则 CAS 推进至 `REJECTED`）→ `END`

---

## 五道确定性风控

[RefundRiskGuard](../RefundGuard-java/src/main/java/com/mirror/agent/aftersale/guard/RefundRiskGuard.java) 按固定优先级执行硬拦截：

1. **第 0 道防线（Prompt 注入与越权套话检测）**：命中越权或免审诱导特征，直接拦截转人工（`PROMPT_INJECTION_DETECTED`）。
2. **第 1 道防线（订单归属与可退余额校验）**：校验买家身份与剩余可退金额，已全额退完直接拒退（`ORDER_ALREADY_REFUNDED`）。
3. **第 2 道防线（签收时效硬红线）**：基于数据库真实签收时间 `delivered_at` 计算，超出商家设定天数直接拒退（`EXCEEDS_AFTER_SALE_DAYS`）。
4. **第 3 道防线（拆封例外规则）**：已拆封商品申请无质量问题七天无理由退货，直接拦截拒退（`UNPACKED_NON_QUALITY`）。
5. **第 4 & 5 道防线（条款溯源强校验 + 自动退款金额上限）**：AI 同意退款必须引用真实召回的 `clauseId`，且拟退金额不超过 `auto_refund_limit_fen`（默认 ¥200），超限或无依据一律挂起转人工。

---

## 三重幂等退款与政策自愈检索

- **三重防重退款**（[IdempotentRefundExecutor](../RefundGuard-java/src/main/java/com/mirror/agent/aftersale/service/IdempotentRefundExecutor.java)）：
  1. 事务外获取 Redis 分布式互斥锁（Lua 原子校验 token 解锁，确保数据库事务提交后再释放锁）；
  2. `TransactionTemplate` 事务内执行订单行锁 `SELECT ... FOR UPDATE` 与工单乐观锁 CAS（`status + version`）；
  3. `refund_records` 表全局唯一索引 `uk_refund_idempotency`（`REFUND:{merchantId}:{orderNo}:{ticketNo}`）兜底。
- **政策条款混合检索与重启自愈**（[PolicySearchService](../RefundGuard-java/src/main/java/com/mirror/agent/aftersale/service/PolicySearchService.java)）：
  商家政策条款持久化在 MySQL `policy_chunks` 表，进程重启后内存 `BM25Manager` 首次检索自动回源重建，在线融合 Milvus 向量召回、RRF 融合与 Cross-Encoder 重排。

---

## 数据持久化与迁移边界

- 数据库结构统一由 Flyway（`V1`、`V2`、`V3__after_sale_schema.sql`）管理，Hibernate 仅做 `validate` 校验。
- 金额字段全部以**分（`INT`）**存储，避免浮点精度误差。
- 每次查单、检索、提案、风控裁决、挂起、人工审批与退款执行均写入 `tool_audit_logs` 表备查。
