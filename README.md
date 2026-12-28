# Kubepilot

Kubepilot 是一个用于查看 Kubernetes 集群状态并管理指定命名空间 Deployment 的前后端项目。当前实现包含 Vue 3 控制台、FastAPI 后端、PostgreSQL/Redis 本地 Compose 依赖，以及用于本地演练的 kind 集群配置。前端只通过同源 `/api/v1` 请求后端；集群访问由后端使用其运行环境中的 kubeconfig 或集群内身份完成，浏览器不读取或暴露 kubeconfig。

> 第一阶段曾在真实 `kind-kubepilot` 集群验证 Cluster、Node、Pod 查询。Phase 2.1 已在当前 kind v1.37.0 集群验证受限身份权限、Deployment CRUD 和操作审计；详情见 [Phase 2.1 交付报告](docs/phase-2.1-delivery-report.md)。自动化 Kubernetes 单元测试使用 Mock，真实集成测试单独执行。

## 已实现

- 健康检查：`GET /api/v1/health/live` 与 `GET /api/v1/health/ready`（数据库、Redis 连通状态）。
- Kubernetes 集群摘要：`GET /api/v1/kubernetes/cluster`，返回当前 context、服务端版本、节点数和 Ready 节点数。
- 节点列表：`GET /api/v1/kubernetes/nodes`，包含状态、角色、完整 Labels、kubelet 版本、capacity 与 allocatable 资源；新增只读 `GET /api/v1/nodes/{name}/taints` 查看指定节点污点，不改变既有节点列表/详情接口。
- Deployment 调度约束：创建与 PATCH 支持 `node_selector`、`node_affinity`（required/preferred）和 `tolerations`，读取详情时返回 Pod 模板当前调度配置。请求 DTO 会转换为 Kubernetes 原生对象；调度决策仍由集群 scheduler 完成。
- Pod 列表：`GET /api/v1/kubernetes/pods`，支持 namespace、node_name、phase、limit 和 continue_token 筛选/分页，并返回 Pod 与容器状态信息。
- Deployment API：列表/详情读取，以及在配置的 `WORKLOAD_NAMESPACE`（默认 `kubepilot`）内创建、更新、删除；写请求要求 `Idempotency-Key`，审计数据库持久化请求指纹、状态与成功响应；PATCH 以读取时的 `resource_version` 执行乐观并发控制。
- 审计 API：`GET /api/v1/audits` 分页/过滤查询，`GET /api/v1/audits/{audit_id}` 查询详情。
- Vue 控制台包含总览、节点、Pod、Deployment 和操作审计页面，数据经后端 API 获取。
- PostgreSQL、Redis 的本地 Docker Compose 配置；kind 三节点（控制面 + 两个 worker）创建/删除脚本；用于 Linux 主机 FastAPI 进程的 Kubernetes ServiceAccount、RBAC YAML 和 kubeconfig 配置脚本。
- Phase 3.0.1-B 在 `monitoring` Namespace 通过 Helm 部署 Prometheus、Prometheus Operator 和 kube-state-metrics；Grafana、Alertmanager、Node Exporter 及其他未用控制面 targets 关闭。Prometheus ClusterIP + 10 GiB PVC、7 天保留，cAdvisor 以每 Node 独立 CA/DNS SAN 和 TLS 校验采集。部署和查询细节见 [Prometheus 监控部署](docs/development.md#prometheus-监控基础设施)。

## 限制与非目标

- kind 节点是容器，不是真实物理节点；kind 不提供真实 GPU 硬件或 GPU 验证。
- 当前没有 Kubernetes 应用部署清单/Helm chart，也没有把 Kubepilot 后端或前端部署进 kind 的脚本。kind 脚本只管理集群本身。
- Deployment 写权限限制在 `WORKLOAD_NAMESPACE`（默认 `kubepilot`）；Deployment/Pod/ReplicaSet/Event 查询按 RBAC 可跨 namespace 只读。由于现有需求包含跨 namespace 查询，ClusterRoleBinding 授予所列资源的集群范围 `get/list/watch`；这不是仅限某个 namespace 的读取权限。写入权限单独由 `kubepilot` namespace 的 Role 限定。当前没有用户认证/多租户，也没有集群配置管理功能；`DEV_OPERATOR` 只是审计标识，默认 `local-dev`，不是身份认证。
- PostgreSQL/Redis 已接入连接与健康检查；Alembic `0001_initial` 是空基线，后续迁移创建审计表并增加错误元数据和写操作幂等字段（`0004_deployment_write_idempotency`）。
- 调度约束仅配置 Pod 的 nodeSelector、node affinity 和 tolerations，不提供调度预览、Pending/FailedScheduling 原因归因或自动修改 Node taints；实际可调度性还受资源、污点、节点状态及其他调度策略影响。kind 节点是容器，不能验证真实硬件或 GPU。
- Phase 2.2 真实 kind 调度测试使用独立 `kp-phase22-*` Deployment，验证 Node Selector、required/preferred affinity、tolerations、PATCH 保留和 Pod 调度，并在结束时清理资源。该测试不验证真实硬件或 GPU，也不代表 Kubepilot 应用部署在 kind 中。

## 本地快速开始

需要 Python 3.11 或更高版本、Node.js（建议使用当前受支持的 LTS 版本及其 npm）、Docker Compose；若需要 kind 演练，还需安装 kind 与 kubectl。详细步骤见 [本地开发](docs/development.md)。

```bash
cp .env.example .env
```

编辑 `.env`：将 `POSTGRES_PASSWORD` 设置为本地强密码，并把 `DATABASE_URL` 中的密码替换为同一密码。然后启动数据库和 Redis：

```bash
docker compose --env-file .env -f deploy/docker-compose.yml up -d
```

若后端需要访问 Kubernetes，Linux 主机开发可按“凭据与最小权限”一节先创建受限 kubeconfig；不要把凭据粘贴进 `.env` 或提交到仓库。然后在仓库根目录创建 Python 环境并安装后端及测试依赖：

```bash
python3.11 -m venv .venv
source .venv/bin/activate
python -m pip install -e ".[test]"
python -m alembic -c backend/alembic.ini upgrade head
uvicorn app.main:app --app-dir backend --reload
```

另开终端启动前端：

```bash
cd frontend
npm ci
npm run dev
```

打开 Vite 输出的本地地址（默认 `http://localhost:5173`）。Vite 将 `/api` 代理到 `http://localhost:8000`。

停止 Compose 服务：

```bash
docker compose --env-file .env -f deploy/docker-compose.yml down
```

此命令保留 PostgreSQL 和 Redis 数据卷；要一并删除本地数据，可在确认不再需要数据后运行 `docker compose --env-file .env -f deploy/docker-compose.yml down -v`。

## 凭据与最小权限（Linux 主机 FastAPI）

kind v1.37 演练可从仓库根目录运行 `bash scripts/configure-kubepilot-credentials.sh`。脚本默认用 `kind-kubepilot` 管理 context 应用 `deploy/rbac/kubepilot-api.yaml`，通过 TokenRequest 为独立的 `kubepilot-system/kubepilot-api` ServiceAccount 生成默认 8 小时短期令牌，并写入 `$HOME/.kube/kubepilot-api.conf`。输出目录权限为 `700`、kubeconfig 文件为 `600`；该文件不应提交或放入仓库。

RBAC 中 ClusterRole/ClusterRoleBinding 为 Nodes、Pods、Events、Deployments、ReplicaSets 授予集群范围只读权限（`get/list/watch`），以支持跨 namespace 查询；Deployment 的 `create/patch/update/delete` 则只通过 `kubepilot` namespace 的 Role/RoleBinding 授予。可用脚本生成的 kubeconfig 配置 FastAPI 环境变量：`KUBECONFIG=$HOME/.kube/kubepilot-api.conf`、`K8S_CONTEXT=kubepilot-api`、`WORKLOAD_NAMESPACE=kubepilot`、`DEV_OPERATOR=local-dev`。`.env.example` 不包含 kubeconfig/令牌等凭据；将本机敏感配置保存在受保护的用户目录，而不是项目文件。

重新运行凭据脚本会生成新 TokenRequest token 及 kubeconfig；默认 token 最长有效期为 8 小时。TokenRequest 令牌不能独立即时撤销：可等待过期；删除 ServiceAccount 可使该身份令牌失效，删除所有相关 RBAC 绑定可移除其权限；单纯重新生成 kubeconfig 不应被当作撤销旧令牌。脚本内 `kubectl auth can-i` 检查用于验证声明的允许/拒绝权限。脚本会执行这些检查，但本仓库文档不宣称它们或真实集群 RBAC 已经运行通过。

## 自动测试

在仓库根目录、激活 Python 虚拟环境并安装 `.[test]` 后运行：

```bash
python -m pytest
```

测试细节、手动 API 检查和 kind 验证流程见 [本地开发](docs/development.md)。

## 文档

- [架构说明](docs/architecture.md)：组件边界、请求路径、API 和当前实现范围。
- [本地开发](docs/development.md)：环境准备、配置、启动/停止、测试、kind 集成验证和 Prometheus 部署步骤。
