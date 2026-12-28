# Kubepilot

Kubepilot 是一个用于查看 Kubernetes 集群状态、监控与负载诊断，并管理指定命名空间 Deployment 的前后端项目。后端采用 **Go 采集服务 + Java 业务服务** 的分层架构，前端为 Vue 3 控制台；浏览器只请求同源 `/api/v1`，不直接访问 Kubernetes 或 Go 采集服务，也不接触 kubeconfig。

```text
浏览器 (Vue 3, :5173)
        │  同源 /api/v1（Vite 代理到 :8000）
        ▼
Java Spring Boot 服务 (server/, :8000, /api/v1)
  · 参数校验、统一响应封装 {code,message,data,error}、写命名空间限制
  · PostgreSQL 审计与幂等（operation_audits）、Redis/DB 健康检查
  · 工作负载跟踪诊断 (/tracking) 与 Prometheus 指标聚合 (/monitoring)
        │  内部 REST（/internal/v1，裸 JSON）
        ▼
Go 采集服务 (collector/, :8001)
  · 通过 client-go 连接 Kubernetes（读取 kubeconfig/K8S_CONTEXT）
  · Cluster/Node/Pod/Deployment 采集与 DTO 转换、Deployment 乐观锁 Strategic Merge Patch
```

职责边界：
- **Go 采集服务（`collector/`）**：只负责连接 Kubernetes、采集/转换集群数据、执行 K8s 写操作（`resource_version` 乐观锁与 Strategic Merge Patch 构造）。监听地址由 `COLLECTOR_HOST`/`COLLECTOR_PORT` 控制（默认 `0.0.0.0:8001`），供内部调用，不对浏览器暴露。
- **Java 业务服务（`server/`）**：Spring Boot 3（JDK 21+），对外提供全部 `/api/v1` 接口，负责业务规则、参数校验、`WORKLOAD_NAMESPACE` 写限制、PostgreSQL 审计与幂等、Redis/DB 就绪检查、Prometheus 查询聚合和 Deployment 调度诊断。监听地址由 `APP_HOST`/`APP_PORT` 控制（默认 `0.0.0.0:8000`）。
- **前端（`frontend/`）**：Vue 3 + Vite，不直接依赖后端语言；Vite dev server 监听 `0.0.0.0:5173` 并将 `/api` 代理到 `http://localhost:8000`，因此支持通过 `http://<宿主机IP>:5173` 远程访问。
- **遗留 Python 代码（`backend/`、`tests/`）**：旧版 FastAPI 实现与 Alembic 迁移保留作行为参考与审计表结构参考，不再作为主服务启动；`scripts/configure-kubepilot-credentials.sh` 已去除 Python 依赖（纯 `kubectl` 生成 kubeconfig）。

## 目录结构

```text
collector/                     # Go 采集服务
  cmd/collector/main.go        # 入口、优雅退出
  internal/config/             # 环境变量 / .env 配置读取
  internal/k8s/                # client-go 封装、DTO 转换、Deployment Patch、Tracking 快照
  internal/server/             # 内部 HTTP 路由 /internal/v1 与 /healthz
server/                        # Java Spring Boot 服务（Maven，groupId com.kubepilot）
  pom.xml
  src/main/java/com/kubepilot/server/
    controller/                # /api/v1 控制器
    service/                   # 业务编排、审计幂等、监控聚合、负载诊断
    validation/                # Deployment 参数与调度约束校验、Quantity 解析
    client/                    # Go 采集服务 HTTP 客户端
    integration/               # Prometheus HTTP 客户端
    config/                    # .env 加载、数据源、Jackson、CORS、配置项
  src/main/resources/          # application.yml
deploy/                        # PostgreSQL/Redis Compose、RBAC、Prometheus 配置
scripts/                       # kind 集群与受限 kubeconfig 脚本
backend/, tests/               # 旧 Python FastAPI 代码、Alembic 迁移与旧测试（保留参考）
```

## 对外 API（Java `/api/v1`）

所有常规响应统一为 `{"code":"success","message":"Success","data":...,"error":null}`；错误响应保留相同四个键并返回相应 HTTP 状态码。

- 健康检查：`GET /health/live`、`GET /health/ready`（检查 PostgreSQL 与 Redis）。
- 集群与节点：`GET /kubernetes/cluster`、`GET /kubernetes/nodes`、`GET /nodes/{name}/taints`。
- Pod：`GET /kubernetes/pods`（支持 `namespace`、`node_name`、`phase`、`limit`（默认 100，1..500）、`continue_token`）。
- Deployment：
  - `GET /deployments`、`GET /deployments/{namespace}/{name}`
  - `GET /deployments/{namespace}/{name}/tracking`（ReplicaSet/Pod 跟踪、节点调度信息与 Pending/失败原因诊断）
  - `POST /deployments`（201）、`PATCH /deployments/{namespace}/{name}`、`DELETE /deployments/{namespace}/{name}`
  - 写接口要求请求头 `Idempotency-Key`（1..128 字符），只允许写入 `WORKLOAD_NAMESPACE`（默认 `kubepilot`），并携带 `resource_version` 执行乐观并发控制；过期 RV 返回 409 并在审计中记录 `FAILED / Conflict`。
- 审计：`GET /audits`（分页与过滤）、`GET /audits/{audit_id}`、`GET /audits/request-status?request_id=...`（按幂等键查询执行状态）。
- 监控（数据来自 Prometheus + Go 采集）：`GET /monitoring/cluster/overview`、`GET /monitoring/nodes/{node_name}`、`GET /monitoring/pods/{namespace}/{pod_name}`、`GET /monitoring/deployments/{namespace}/{deployment_name}`、`GET /monitoring/query`。

## 本地快速开始

环境依赖：
- JDK 21+、Maven 3.6+（当前使用 JDK 21 + Spring Boot 3.3.5）
- Go 1.23+（拉取依赖如遇网络受限可设 `GOPROXY=https://goproxy.cn,direct`）
- Node.js LTS 与 npm
- Docker Compose（PostgreSQL、Redis）；如需本地 kind 演练还需 `kind` 与 `kubectl`
- 已有 kind 集群 `kind-kubepilot` 时，Prometheus 监控需要在 `monitoring` namespace 已部署 Prometheus（可参考 `deploy/monitoring`）

1. 准备配置与基础依赖：

```bash
cp .env.example .env
# 编辑 .env：设置 POSTGRES_PASSWORD 与 DATABASE_URL（Java 兼容 postgresql+psycopg:// 与 postgresql:// 前缀）
docker compose --env-file .env -f deploy/docker-compose.yml up -d
```

审计表 `operation_audits` 与原 Alembic 迁移结构一致（`request_id` 唯一、`request_data`/`result_data` 为 `jsonb`）；新环境可从 `backend/migrations` 的迁移脚本建表，确保库中已有该表。

2.（宿主机开发可选）配置 Kubernetes 凭据与 Prometheus 转发：
- 凭据：Go 采集服务读取 `KUBECONFIG` 与 `K8S_CONTEXT`（留空则使用默认 kubeconfig/context，如 `~/.kube/config` 的 `kind-kubepilot`）。也可按下一节生成受限 kubeconfig。
- Prometheus：Java 服务在宿主机运行时无法解析集群内 DNS `prometheus-operated.monitoring.svc`，先执行端口转发并在 `.env` 配置 `PROMETHEUS_BASE_URL=http://127.0.0.1:19090`：

```bash
kubectl --context kind-kubepilot -n monitoring port-forward svc/prometheus-operated 19090:9090
```

3. 启动 Go 采集服务（终端 1）：

```bash
cd collector
GOPROXY=https://goproxy.cn,direct go mod download
go run ./cmd/collector
# 默认监听 0.0.0.0:8001，可通过 curl http://127.0.0.1:8001/healthz 验证
```

4. 启动 Java 业务服务（终端 2）：

```bash
cd server
mvn spring-boot:run
# 或打包后运行：
# mvn clean package
# java -jar target/kubepilot-server-0.1.0.jar
# 默认监听 0.0.0.0:8000，可通过 curl http://127.0.0.1:8000/api/v1/health/ready 验证
```

Java 与 Go 服务都会自动读取当前目录或上级目录的 `.env`（系统环境变量优先级高于 `.env`）。

5. 启动前端（终端 3）：

```bash
cd frontend
npm ci
npm run dev
```

浏览器打开 `http://localhost:5173`；从其他机器访问时使用 `http://<宿主机IP>:5173`（例如 `http://192.168.100.100:5173`）。

停止 Compose 服务（保留数据卷）：

```bash
docker compose --env-file .env -f deploy/docker-compose.yml down
```

## 配置项

主要环境变量（均可写入 `.env` 或作为进程环境变量传入）：

| 变量 | 默认值 | 说明 |
| --- | --- | --- |
| `APP_HOST` / `APP_PORT` | `0.0.0.0` / `8000` | Java 服务监听地址与端口 |
| `COLLECTOR_HOST` / `COLLECTOR_PORT` | `0.0.0.0` / `8001` | Go 采集服务监听地址与端口 |
| `COLLECTOR_BASE_URL` | `http://127.0.0.1:8001` | Java 调用 Go 采集服务的基础地址 |
| `COLLECTOR_CONNECT_TIMEOUT` / `COLLECTOR_READ_TIMEOUT` | `5.0` / `30.0`（秒） | Java 调用 Go 的超时时间 |
| `DATABASE_URL` | 见 `.env.example` | PostgreSQL 连接串（Java 亦支持 `SPRING_DATASOURCE_URL`） |
| `REDIS_URL` | `redis://localhost:6379/0` | Redis 连接串 |
| `KUBECONFIG` / `K8S_CONTEXT` | 空（默认 kubeconfig/context） | Go 采集服务使用的 kubeconfig 与 context |
| `WORKLOAD_NAMESPACE` | `kubepilot` | 允许写 Deployment 的命名空间 |
| `DEV_OPERATOR` | `local-dev` | 审计记录中的操作人标识（非身份认证） |
| `PROMETHEUS_BASE_URL` | `http://prometheus-operated.monitoring.svc:9090` | Java 查询 Prometheus 的地址 |
| `PROMETHEUS_CONNECT_TIMEOUT` / `PROMETHEUS_READ_TIMEOUT` | `2.0` / `8.0`（秒） | Prometheus 请求超时 |
| `CORS_ORIGINS` | `http://localhost:5173` | 允许的跨域来源（逗号分隔；Vite 同源代理模式下不触发跨域） |

## 凭据与最小权限（Linux 主机）

在 kind `kind-kubepilot` 演练环境中可运行：

```bash
bash scripts/configure-kubepilot-credentials.sh
```

脚本默认使用 `KUBEPILOT_ADMIN_CONTEXT`（默认 `kind-kubepilot`）应用 `deploy/rbac/kubepilot-api.yaml`，通过 TokenRequest 为 `kubepilot-system/kubepilot-api` ServiceAccount 签发默认 8 小时的短期令牌，并用纯 `kubectl config` 命令写出 kubeconfig（内嵌 CA 证书，context 为 `kubepilot-api`）。文件只写入仓库外的 `$HOME/.kube/kubepilot-api.conf`（目录权限 `700`，文件权限 `600`）。脚本同时执行 `kubectl auth can-i` 校验允许/拒绝权限矩阵。

RBAC 中 ClusterRole/ClusterRoleBinding 对 Nodes、Pods、Events、Deployments、ReplicaSets 授予集群范围只读权限（`get/list/watch`），Deployment 的 `create/patch/update/delete` 只通过 `kubepilot` namespace 的 Role/RoleBinding 授予。

生成后在 `.env`（或 Go 采集服务环境）中设置：

```text
KUBECONFIG=/home/your-user/.kube/kubepilot-api.conf
K8S_CONTEXT=kubepilot-api
WORKLOAD_NAMESPACE=kubepilot
```

`KUBECONFIG` 请填写实际用户目录的绝对路径（`.env` 不会展开 `$HOME`）。修改 `.env` 中的 `KUBECONFIG` 或 `K8S_CONTEXT` 后重启 Go 采集服务即可生效（client-go 也会按 kubeconfig 变更自动重载客户端）。Token 默认 8 小时过期，重新运行脚本会轮换令牌；TokenRequest 令牌不能单独即时撤销，可等待过期或删除 ServiceAccount / RBAC 绑定使其失效。

## 测试与构建

- Go 采集服务单元/HTTP 测试：

```bash
cd collector
GOPROXY=https://goproxy.cn,direct go test ./...
```

- Java 服务测试与打包（覆盖参数校验、乐观锁/幂等审计、指纹兼容、控制器契约、Prometheus 聚合、负载诊断等）：

```bash
cd server
mvn test
mvn package
```

- 遗留 Python 测试（对应旧 `backend/` 代码，非新架构回归项）：在 Python 虚拟环境中执行 `python -m pytest`。

## 限制与非目标

- kind 节点是容器而非真实物理机，不提供 GPU 验证；调度约束只配置 `nodeSelector`、node affinity 与 tolerations，实际调度仍由 Kubernetes scheduler 与节点资源/污点决定。
- 当前没有用户认证与多租户体系，`DEV_OPERATOR` 仅作为审计标识。
- 当前没有将 Kubepilot 自身以 Deployment/Helm 形式部署进 kind 的清单。
