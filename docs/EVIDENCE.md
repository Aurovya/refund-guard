# RefundGuard 工程证据映射

> 本文把 **RefundGuard · 可控型 AI 售后与退款处理平台** 的核心设计映射到仓库中的真实代码、表结构与自动化测试文件。

## 1. 核心业务模块与公开入口

| 业务模块 | 代码路径 | 已实现能力 |
| :--- | :--- | :--- |
| 账号与鉴权 | `RefundGuard-java/src/main/java/com/mirror/agent/auth/AuthController.java` | 商家注册、登录与 Bearer JWT 鉴权 |
| 售后与审批接口 | `RefundGuard-java/src/main/java/com/mirror/agent/aftersale/controller/AfterSaleController.java` | 顾客售后对话入口、订单/政策/工单/退款查询、风控红线配置、人工一键同意与驳回 |
| 五道确定性风控 | `RefundGuard-java/src/main/java/com/mirror/agent/aftersale/guard/RefundRiskGuard.java` | Prompt 注入硬拦截、归属/余额校验、数据库签收天数红线、拆封例外、条款溯源与自动退款限额 |
| 三重幂等退款 | `RefundGuard-java/src/main/java/com/mirror/agent/aftersale/service/IdempotentRefundExecutor.java` | 事务外 Redis 分布式锁（Lua 原子解锁）+ 订单行锁/工单 CAS + 退款全局唯一幂等键 |
| Checkpoint 编排 | `RefundGuard-java/src/main/java/com/mirror/agent/aftersale/graph/AfterSaleOrchestrator.java` | Spring AI Alibaba `StateGraph` 编排、序列化快照挂起释放线程与审批断点恢复 |
| 政策自愈检索 | `RefundGuard-java/src/main/java/com/mirror/agent/aftersale/service/PolicySearchService.java` | 持久化 `policy_chunks` 支撑内存 BM25 重启自愈 + Milvus 混合召回与重排 |
| 开箱演示初始化 | `RefundGuard-java/src/main/java/com/mirror/agent/aftersale/service/DemoMerchantBootstrapService.java` | 预置 5 条数码配件售后政策与 6 笔覆盖全部分支的典型订单 |
| 用量与计费底座 | `RefundGuard-java/src/main/java/com/mirror/agent/usage/` 与 `billing/` | ChatModel Observation 真实 Token 采集、额度钱包与幂等账本 |

## 2. 数据库迁移与一致性保障

- `RefundGuard-java/src/main/resources/db/migration/V3__after_sale_schema.sql`：新增 `merchant_risk_rules`、`policy_chunks`、`shop_orders`、`after_sale_tickets`、`refund_records`（`UNIQUE KEY uk_refund_idempotency`）、`tool_audit_logs`，并扩展 `llm_usage_records.ticket_no` 与 `billing_credit_ledger` 唯一键。
- 所有金额字段统一采用**分（`INT`）**存储；Hibernate 保持 `ddl-auto: validate`。

## 3. 核心自动化测试用例与 CI

- **风控红线与对抗单测**：`RefundGuard-java/src/test/java/com/mirror/agent/aftersale/guard/RefundRiskGuardTest.java`（覆盖小额自动退、大额拦截、超期拒退、拆封不退、Prompt 注入硬拦截、伪造条款号与跨账号拦截）。
- **并发防重压测**：`RefundGuard-java/src/test/java/com/mirror/agent/aftersale/service/IdempotentRefundConcurrencyTest.java`（20 线程 `CountDownLatch` 并发执行同一笔退款，断言仅生成 1 条流水、订单余额仅扣 1 次）。
- **StateGraph 断点挂起恢复测试**：`RefundGuard-java/src/test/java/com/mirror/agent/aftersale/graph/AfterSaleOrchestratorCheckpointTest.java`（验证小额自动闭环、大额 Checkpoint 持久化挂起 + 审批恢复 + 二次点击幂等、以及 BM25 内存清空自愈）。
- **CI 流水线**：`.github/workflows/ci.yml`（JDK 21 后端测试、Node 20 前端测试/Lint/构建、Docker Compose 校验与双镜像构建）。
