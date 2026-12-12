# 架构说明

## 组件与边界

```text
浏览器（Vue 3 + Vite，:5173）
          │ 同源 /api/v1，开发期由 Vite 代理
          ▼
FastAPI 后端（默认 :8000） ───── Kubernetes API（由后端凭据访问）
          │                         kubeconfig/context 或 in-cluster config
          ├── PostgreSQL（:5432）
          └── Redis（:6379）
```

- **前端**位于 `frontend/`，采用 Vue 3、TypeScript、Vite、Pinia、Element Plus。`frontend/src/api/http.ts` 将 API 基址设为 `/api/v1`，Vite 开发服务器通过 `frontend/vite.config.ts` 把 `/api` 代理到 `http://localhost:8000`。浏览器只请求后端 API，不读取、传递或暴露 kubeconfig。
- **后端**位于 `backend/app/`，入口为 `app.main:app`。FastAPI 路由集中在 `backend/app/api/v1/`，统一以 `/api/v1` 为前缀；Kubernetes 客户端初始化封装在 `backend/app/integrations/kubernetes/client.py`，只读查询和 Kubernetes 对象转换由 `backend/app/services/kubernetes.py` 负责。
- **本地依赖**由 `deploy/docker-compose.yml` 提供 PostgreSQL 16 与 Redis 7。Compose 文件只启动这两个依赖，不包含 API 或前端服务。
- **集群演练**由 `deploy/kind/cluster.yaml` 和 `scripts/kind-create.sh`、`scripts/kind-delete.sh` 管理。配置定义一个 control-plane 和两个 worker，节点均为容器，不是真实物理机；kind 不提供真实 GPU。

## Kubernetes 凭据与访问

后端根据配置选择访问方式：如果设置了 `KUBECONFIG` 或 `K8S_CONTEXT`，加载 kubeconfig；否则先尝试 in-cluster 配置，失败后回退到默认 kubeconfig。开发环境可在仓库根目录 `.env` 中设置 `KUBECONFIG` 文件路径和可选的 `K8S_CONTEXT`。部署环境应把访问凭据只交给后端进程，并遵循最小权限原则。当前实现调用 CoreV1 API 查询节点和 Pod，并查询服务端版本；不提供 kubeconfig 下载或前端凭据访问。

## API 与真实返回要点

成功响应包含 `code`、`message` 和 `data`；错误响应包含相同顶层字段以及通用错误详情。具体字段定义见 `backend/app/schemas/`。

| 方法与路径 | 行为与响应要点 |
| --- | --- |
| `GET /api/v1/health/live` | 进程存活检查，`data.status` 为 `ok`；不检查依赖。 |
| `GET /api/v1/health/ready` | 分别探测 PostgreSQL 和 Redis，`data` 包含 `status` 与 `dependencies.database.status`、`dependencies.redis.status`。依赖异常时 HTTP 503，返回 `readiness_check_failed` 和逐项状态。 |
| `GET /api/v1/kubernetes/cluster` | 从 Kubernetes API 查询节点与版本，`data` 包含 `connected`、`current_context`、`server_version`、`node_count`、`ready_node_count`。 |
| `GET /api/v1/kubernetes/nodes` | 返回节点数组；每项包含 `name`、`status`（`Ready`/`NotReady`）、`roles`、`kubelet_version` 以及 capacity/allocatable 的 CPU、内存、Pod 数和资源字典。 |
| `GET /api/v1/kubernetes/pods` | 返回 `data.items`、`data.limit`、`data.continue_token`。支持可选参数 `namespace`、`node_name`、`phase`、`limit`（默认 100，范围 1–500）和 `continue_token`；每项包含 namespace、节点、阶段、IP、创建时间及容器镜像/状态/重启数/就绪标记。 |

集群 API 请求失败时，后端使用通用 Kubernetes 错误响应，不把底层异常详情返回给客户端。前端状态来自 API 响应；界面不代表服务端主动推送或持续采样的实时流。

## 持久化和迁移现状

SQLAlchemy engine 与 Redis 客户端按 `.env` 配置连接依赖。健康检查使用数据库 `SELECT 1` 和 Redis `PING`。Alembic 位于 `backend/migrations/`；当前 `0001_initial` 是空基线迁移（upgrade/downgrade 均无操作），没有业务表或业务数据持久化模型。

## 部署现状与边界

仓库目前包含数据库/Redis Compose、本地运行的后端与前端、kind 集群配置及其创建/删除脚本。当前没有应用容器构建、Kubernetes Deployment/Service/Ingress 清单或 Helm chart，因此创建 kind 集群不等于部署了 Kubepilot。当前尚未真实部署验证；自动测试中的 Kubernetes 交互使用 mock，不能视为真实集群集成测试通过。
