# RefundGuard Backend · 可控型 AI 售后与退款处理平台（Java 后端）

**RefundGuard** 的核心服务端，面向中小独立站与在线商城的**可控型 AI 售后与退款处理业务**：自动核查真实订单与商家售后政策，小额合规订单自动办结退款，大额、超期、拆封例外或疑似诱导越权的申请由确定性风控网关硬拦截，挂起并转交商家一键审批，审批通过后从断点恢复执行并防止重复退款。

> 本目录为 **RefundGuard** 服务端工程目录（详见根目录 [README.md](../README.md)）。

---

## 核心业务能力

- **真实订单与政策核查**：围绕店铺订单实付金额、签收时间、拆封状态与商家上传的《退换货与售后政策》开展核查，每条结论必须对应到真实政策条款原文。
- **确定性硬风控守门（防乱赔）**：大模型仅负责理解诉求与提出退款建议，资金放行由 Java 确定性风控网关独立把关（校验订单归属、剩余可退余额、签收天数红线、拆封例外规则、自动退款金额上限及越权诱导话术）。
- **人工一键审批与断点恢复**：超阈值或高风险售后单自动保存上下文快照并挂起释放线程，商家在审批台一键点击「同意」或「驳回」后，系统从断点恢复完成退款与顾客通知。
- **三重防重退款与全链路留痕**：通过分布式互斥锁、工单乐观锁状态机与退款流水全局唯一幂等键，确保并发重试或重复点击绝不产生双倍退款，并完整记录每一步查单、拦截与审批日志。
- **按办结单数计费与成本核算**：复用现有账号鉴权、额度钱包与 Token 用量统计底座，演进为按有效办结工单扣费与单笔工单成本透明统计。

---

## 技术栈

| 类别 | 选型 | 用途 |
| :--- | :--- | :--- |
| 语言与框架 | Java 21 + Spring Boot 3.4.1 | REST API / WebSocket / 事务与安全控制 |
| AI 编排 | Spring AI Alibaba 1.1.2.0（`StateGraph`） | 有状态售后工单编排与 Checkpoint 挂起恢复 |
| 大模型与检索 | 通义千问 DashScope + Milvus 2.4 + 持久化 BM25 | 政策条款向量 + 关键词混合检索与重排 |
| 存储与一致性 | MySQL 8.0（Flyway）+ Redis 7 | 订单/工单/退款/审计持久化 + 分布式防重锁 |
| 认证 | Spring Security + JWT | 商家与会话认证 |

---

## 业务模块结构（`com.mirror.agent`）

- `aftersale/`：**RefundGuard 核心业务模块**（订单/政策/风控规则/工单/退款/审计存储、五道硬风控网关 `RefundRiskGuard`、三重幂等退款执行器 `IdempotentRefundExecutor`、`StateGraph` 断点编排器 `AfterSaleOrchestrator`、商家与顾客接口 `AfterSaleController` 及开箱演示数据初始化）
- `auth/` / `config/`：JWT 登录鉴权与基础服务配置
- `loader/` / `rag/`：商家售后政策 PDF/DOCX 解析、Milvus + BM25 混合检索与重排底座
- `billing/` / `usage/`：商家额度钱包、按办结计费与 Token 用量采集底座
- `src/main/resources/db/migration/V3__after_sale_schema.sql`：售后核心表结构迁移脚本

---

## 快速开始

### 1. 环境准备
- **JDK 21**（需使用 JDK 21；更高版本如 JDK 25 可能触发旧版 Lombok 编译不兼容）
- **Maven 3.9+**、**Docker Desktop**
- 通义千问 DashScope API Key（离线单测可无需外部 Key）

### 2. 配置并启动

```bash
cp .env.example .env
# 在 .env 中填入 DASHSCOPE_API_KEY 与至少 32 字节的 JWT_SECRET

docker compose up -d --wait
mvn spring-boot:run
```

### 3. 运行测试

```bash
mvn test
```
