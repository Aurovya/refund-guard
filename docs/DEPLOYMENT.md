# RefundGuard 公网部署与上线指南

本文给出适用于单机（4C8G Linux 服务器）的 **RefundGuard** 部署路径：云服务器 + Docker Compose + 宿主机 Nginx + HTTPS。

---

## 1. 上线前建议

- 服务器仅对外开放 `22/80/443`，MySQL、Redis、Milvus、MinIO、后端与前端容器端口不直接暴露到公网。
- `docker-compose.prod.yml` 默认将前端绑定到 `127.0.0.1:8080`，由宿主机 Nginx 反向代理。
- 正式对外提供服务前，应准备隐私政策、用户协议，并按当地监管要求完成域名备案与合规评估。

---

## 2. 配置生产环境变量

```bash
cd /opt
sudo git clone https://github.com/Aurovya/refund-guard.git
cd refund-guard/RefundGuard-java
cp .env.production.example .env.production
chmod 600 .env.production
nano .env.production
```

至少替换以下凭据与域名白名单：

- `DASHSCOPE_API_KEY`
- `JWT_SECRET`（使用 `openssl rand -hex 32` 生成至少 32 字节随机密钥）
- `REDIS_PASSWORD`、`MYSQL_ROOT_PASSWORD`、`MYSQL_APP_PASSWORD`
- `MINIO_ACCESS_KEY`、`MINIO_SECRET_KEY`
- `CORS_ALLOWED_ORIGINS` 与 `WS_ALLOWED_ORIGINS`（如 `https://refund.example.com`）

---

## 3. 启动与健康检查

验证 Compose 配置并启动全栈服务：

```bash
docker compose --env-file .env.production -f docker-compose.prod.yml --profile app config --quiet
docker compose --env-file .env.production -f docker-compose.prod.yml --profile app up -d --build --wait
docker compose --env-file .env.production -f docker-compose.prod.yml --profile app ps
```

本机验收接口：

```bash
curl -I http://127.0.0.1:8080
curl -fsS http://127.0.0.1:8080/health
curl -fsS http://127.0.0.1:8080/actuator/health
```

查看运行日志：

```bash
docker compose --env-file .env.production -f docker-compose.prod.yml --profile app logs -f backend
docker compose --env-file .env.production -f docker-compose.prod.yml --profile app logs -f frontend
```

---

## 4. 模型用量监控与计费配置

在 `.env.production` 中按需配置模型单价与计费开关：

```dotenv
LLM_USAGE_TRACKING_ENABLED=true
LLM_INPUT_PRICE_PER_MILLION=按 DashScope 控制台当前输入单价填写
LLM_OUTPUT_PRICE_PER_MILLION=按 DashScope 控制台当前输出单价填写
BILLING_MOCK_PAYMENT_ENABLED=false
BILLING_ADMIN_TOKEN=至少32位随机管理令牌
TZ=Asia/Shanghai
```

- 生产环境必须保持 `BILLING_MOCK_PAYMENT_ENABLED=false`。
- 订单、退款流水及全链路审计日志均持久化于 MySQL，建议定期执行 `mysqldump` 备份。
