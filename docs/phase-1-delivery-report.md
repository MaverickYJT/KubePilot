# KubePilot AI 第一阶段交付审查报告

> 审查范围：当前工作区源码、配置、文档，以及本次检查时可访问的本机 Docker、kind、PostgreSQL、Redis、后端和前端开发服务。报告不修改现有业务代码。实测结果仅代表本次检查时的运行状态；kind 节点为 Docker 容器，不是真实物理服务器。

## 1. 项目目录结构

以下为当前真实项目文件树；省略 `.venv/`、`node_modules/`、`dist/`、`__pycache__/`、`.pytest_cache/`、`.egg-info/` 等依赖或生成目录。`.env` 文件当前存在但被 `.gitignore` 忽略，仅列出文件名，不读取或展示其内容。

```text
kubepilot/
├── .env                         # 本地忽略文件，不纳入版本控制
├── .env.example
├── .gitignore
├── README.md
├── target.md                    # 阶段需求源文件
├── pyproject.toml               # 位于仓库根，而非 backend/
├── backend/
│   ├── alembic.ini
│   ├── app/
│   │   ├── __init__.py
│   │   ├── main.py
│   │   ├── api/
│   │   │   ├── __init__.py
│   │   │   └── v1/
│   │   │       ├── __init__.py
│   │   │       ├── health.py
│   │   │       ├── cluster.py
│   │   │       ├── nodes.py
│   │   │       └── pods.py
│   │   ├── core/
│   │   │   ├── config.py
│   │   │   └── redis.py
│   │   ├── db/
│   │   │   └── session.py
│   │   ├── integrations/
│   │   │   ├── __init__.py
│   │   │   └── kubernetes/
│   │   │       ├── __init__.py
│   │   │       └── client.py
│   │   ├── schemas/
│   │   │   ├── cluster.py
│   │   │   ├── common.py
│   │   │   ├── node.py
│   │   │   └── pod.py
│   │   └── services/
│   │       └── kubernetes.py
│   └── migrations/               # 实际目录名；target.md 预期 backend/alembic/
│       ├── env.py
│       ├── script.py.mako
│       └── versions/
│           └── 0001_initial.py
├── deploy/
│   ├── docker-compose.yml
│   └── kind/
│       └── cluster.yaml
├── docs/
│   ├── architecture.md
│   ├── development.md
│   └── phase-1-delivery-report.md # 本报告
├── frontend/
│   ├── index.html
│   ├── package.json
│   ├── package-lock.json
│   ├── tsconfig.json
│   ├── tsconfig.app.json
│   ├── tsconfig.node.json
│   ├── vite.config.ts
│   └── src/
│       ├── App.vue
│       ├── main.ts
│       ├── style.css
│       ├── api/
│       │   ├── http.ts
│       │   └── kubernetes.ts
│       ├── components/
│       │   ├── ResourceChart.vue
│       │   └── StatusPill.vue
│       ├── layouts/
│       │   └── AppLayout.vue
│       ├── router/
│       │   └── index.ts
│       ├── stores/
│       │   └── cluster.ts
│       ├── types/
│       │   └── api.ts
│       ├── utils/
│       │   └── resources.ts
│       └── views/
│           ├── OverviewView.vue
│           ├── NodesView.vue
│           └── PodsView.vue
├── scripts/
│   ├── kind-create.sh
│   └── kind-delete.sh
└── tests/
    └── test_api.py
```

**核心目录职责**

- `frontend/src/`：Vue 管理控制台、路由、API 客户端、Pinia 状态及页面组件。
- `backend/app/api/v1/`：HTTP 参数、依赖注入、响应模型和路由注册。
- `backend/app/core/`：Pydantic Settings 与 Redis 客户端创建。
- `backend/app/db/`：SQLAlchemy Engine、Session 工厂和 Session 依赖。
- `backend/app/schemas/`：统一响应和 Kubernetes 读取结果结构。
- `backend/app/services/`：Node、Pod、Cluster 查询编排及 Kubernetes 对象转换。
- `backend/app/integrations/kubernetes/`：Kubernetes Python Client 初始化、Context/版本查询及外部错误转换。
- `backend/migrations/`：Alembic 迁移环境和当前空基线。
- `deploy/`：仅 PostgreSQL、Redis 的 Compose 配置及 kind 集群定义。
- `scripts/`：创建/删除 kind 集群的脚本。
- `tests/`：根目录下的后端 Mock API 测试。
- `docs/`：架构、开发流程及本阶段交付报告。

**目录与目标结构差异**：`models/` 不存在；Alembic 实际为 `backend/migrations/`；`pyproject.toml` 在仓库根；测试位于根 `tests/` 而非 `backend/tests/`。这些是结构差异，不代表对应业务模型已实现。

## 2. 技术架构说明

### 2.1 整体架构

```text
浏览器 Vue (:5173)
   └─ HTTP /api/v1；Vite 开发代理 /api -> http://localhost:8000
        └─ FastAPI/Uvicorn Linux 主机 (:8000)
             ├─ Kubernetes Python Client -> 本机 kubeconfig/context -> kind API Server
             ├─ SQLAlchemy -> PostgreSQL Docker 容器 (:5432)
             └─ redis.asyncio -> Redis Docker 容器 (:6379)

kind: 3 个 Docker 容器节点（1 control-plane + 2 worker）
```

前端不调用 Kubernetes API，也不读取 kubeconfig。后端目前作为 Linux 主机进程运行，没有部署到 kind。PostgreSQL 和 Redis 在 Docker Compose 容器中；kind 每个 Node 本身也是 Docker 容器。Vite 当前启动参数为 `--host 0.0.0.0`，可经本机网卡访问。

### 2.2 后端架构

| 模块 | 实际职责 |
|---|---|
| API 层 | `api/v1/health.py`、`cluster.py`、`nodes.py`、`pods.py` 负责路由、查询参数、依赖和响应；查询转换在 Service。 |
| Core 配置层 | `core/config.py` 使用 Pydantic Settings 读取 `APP_*`、`DATABASE_URL`、`REDIS_URL`、`KUBECONFIG`、`K8S_CONTEXT`、`CORS_ORIGINS`。 |
| Schema 层 | `schemas/` 定义 API Envelope、Cluster、Node、Pod、容器状态和分页模型。 |
| Model 层 | 当前不存在 SQLAlchemy 业务 Model；无业务表，Alembic 是空基线。 |
| Service 层 | `services/kubernetes.py` 完成 Cluster/Node/Pod 查询、字段转换和过滤/分页参数交接。 |
| Kubernetes Integration 层 | `integrations/kubernetes/client.py` 加载 kubeconfig 或 in-cluster config、缓存 CoreV1Api、读取 Context/版本并映射连接异常。 |
| 数据库连接层 | `db/session.py` 创建 Engine 和 SessionLocal，提供 `get_db()` yield/finally 关闭 Session；当前业务 API 未使用 Session，只在 ready 中执行 `SELECT 1`。 |

**Node 查询调用链**：Vue `NodesView.vue` 挂载时调用 `store.loadNodes()` → `api/kubernetes.ts` 的 `fetchNodes()` → Axios 实例 `/api/v1/kubernetes/nodes` → Vite 将 `/api` 代理到 FastAPI → `api/v1/nodes.py` 通过依赖获取 Kubernetes API 并调用 `services.kubernetes.list_nodes()` → Integration 中的缓存 CoreV1Api 调用 `CoreV1Api.list_node()` → Service 将 Kubernetes Node 转为 NodeInfo → API Envelope 返回 → Pinia store 更新 → Element Plus 表格渲染资源 Capacity/Allocatable。

### 2.3 前端架构

- 路由：`/` 总览、`/nodes` 节点、`/pods` Pod，定义于 `frontend/src/router/index.ts`。
- API 请求封装：`frontend/src/api/http.ts` 统一 Axios baseURL、错误处理、Envelope 解包；`kubernetes.ts` 定义资源请求。
- 状态管理：`stores/cluster.ts` 使用 Pinia 保存 readiness、cluster、nodes、pods、loading 和 errors。
- 组件组织：`layouts/AppLayout.vue` 提供管理布局；`StatusPill.vue` 显示状态；`ResourceChart.vue` 用 ECharts 展示节点声明的 Capacity/Allocatable；`utils/resources.ts` 处理资源数量格式。
- Node 页面：`NodesView.vue` 通过 store 请求 Node API，显示状态、版本、CPU/内存 Capacity 与 Allocatable、Pod 数。
- Pod 页面：`PodsView.vue` 挂载和筛选变更时请求 Pod API；支持 Namespace 和 Phase 筛选，显示 Node、Phase、IP、容器镜像、就绪/重启摘要和创建时间。
- 静态检查未在 `frontend/src` 找到 Mock 数据字样、固定节点名或固定 Pod 数据；浏览器 DOM/Console 尚未由浏览器工具检查，故“页面实际视觉渲染”不据此宣称已验证。

### 2.4 Kubernetes 接入

- Integration 中的 `get_kubernetes_api()` 使用 `@lru_cache(maxsize=1)`，一个后端进程内复用 CoreV1Api。
- 若设置 `KUBECONFIG` 或 `K8S_CONTEXT`，通过 `load_kube_config(config_file=..., context=...)` 读取 kubeconfig；未设置时先尝试 `load_incluster_config()`，失败回退默认 kubeconfig。
- Context 来自指定 `K8S_CONTEXT` 或 kubeconfig 当前 Context；集群版本由 `client.VersionApi().get_code()` 获取。
- Node 通过 `CoreV1Api.list_node()` 查询；Pod 使用 `list_namespaced_pod()` 或 `list_pod_for_all_namespaces()`，node_name 和 phase 作为 field selector，limit 默认 100、最大 500，继续令牌为 `continue_token`。
- API/传输错误转换为通用 Kubernetes 错误响应，HTTP 状态为 API 提供状态或 502；初始化/context 配置错误映射 503。响应不包含原始异常细节、Token 或堆栈。
- **已知连接管理问题**：`lru_cache` 缓存客户端及加载时的配置；删除后重建 kind 集群时 API Server host port 会变化，旧客户端继续访问原地址。此前实测需要重启 Uvicorn 才恢复；该项已记入 TODO，当前未修复。无主动 refresh/失败时清缓存机制。
- API 实现是单集群入口；未实现多集群管理。

### 2.5 PostgreSQL 与 Redis

- PostgreSQL：Compose 为 `postgres:16-alpine`，绑定宿主机 `5432`，持久卷 `postgres_data`，密码要求通过 `POSTGRES_PASSWORD` 设置；后端以 `DATABASE_URL` 创建 SQLAlchemy Engine（`pool_pre_ping=True`）。SessionLocal 使用 `autoflush=False`、`autocommit=False`，`get_db()` finally close。
- Alembic：配置文件 `backend/alembic.ini`，脚本在 `backend/migrations/`，从 Settings 取得 DB URL；当前 `0001_initial` upgrade/downgrade 均 pass，没有业务表。
- Redis：Compose 为 `redis:7-alpine`，映射 6379，挂载 `redis_data`；后端 lifespan 创建 `redis.asyncio.Redis.from_url()`，退出时 `aclose()`。
- ready 检查分别运行 SQL `SELECT 1` 和 Redis `PING`，响应依赖状态；本次均为 ready。

## 3. API 接口清单

### 3.1 已实现接口

| HTTP Method | API Path | 功能 | 实现状态 |
|---|---|---|---|
| GET | `/api/v1/health/live` | 存活检查，不触发外部依赖查询 | 已实现 |
| GET | `/api/v1/health/ready` | PostgreSQL、Redis 依赖就绪检查 | 已实现 |
| GET | `/api/v1/kubernetes/cluster` | 当前集群连接、Context、版本及节点计数 | 已实现 |
| GET | `/api/v1/kubernetes/nodes` | Kubernetes Node 资源声明信息 | 已实现 |
| GET | `/api/v1/kubernetes/pods` | Pod 列表，支持过滤和继续令牌分页 | 已实现 |
| GET | `/openapi.json` | FastAPI 自动生成 OpenAPI 文档 | 框架自动提供 |
| GET | `/docs` | Swagger UI | 框架自动提供 |
| GET | `/redoc` | ReDoc 文档 UI | 框架自动提供 |

应用自有 API 都使用统一 Envelope；方法不支持/参数无效等以非 2xx 状态返回。Kubernetes 错误响应中 `data` 为 null。

### 3.2 请求参数

| 接口 | 参数 | 说明 |
|---|---|---|
| `/api/v1/kubernetes/pods` | `namespace` | 可选 Namespace 精确筛选。 |
| | `node_name` | 可选调度 Node 筛选。 |
| | `phase` | 可选 Pod Phase 筛选，例如 `Running`、`Pending`。 |
| | `limit` | 可选，每页 1–500，默认 100。 |
| | `continue_token` | Kubernetes API continuation token；响应的 `data.continue_token` 可用于下一页。 |
| 其余接口 | 无业务参数 | 依赖配置中的 kubeconfig/context。 |

### 3.3 真实请求与响应样本

以下为本次运行中实际 `curl` 返回的 JSON。为避免在报告中重复整份节点/Pod列表，Node/Pod 样本是从同一真实响应中摘录的有效字段子集，明确不是完整数组；非真实集群数据未用于示例。

**存活** — `curl -sS http://localhost:8000/api/v1/health/live`

```json
{"code":"success","message":"Success","data":{"status":"ok"},"error":null}
```

**依赖就绪** — `curl -sS http://localhost:8000/api/v1/health/ready`

```json
{"code":"success","message":"Success","data":{"status":"ready","dependencies":{"database":{"status":"ready"},"redis":{"status":"ready"}}},"error":null}
```

**集群状态** — `curl -sS http://localhost:8000/api/v1/kubernetes/cluster`

```json
{"code":"success","message":"Success","data":{"connected":true,"current_context":"kind-kubepilot","server_version":"v1.37.0","node_count":3,"ready_node_count":3},"error":null}
```

**Node 查询字段摘录** — 实际 `GET /api/v1/kubernetes/nodes` 响应中 `data` 是 3 个 Node 的数组：

```json
{"code":"success","message":"Success","data":[{"name":"kubepilot-control-plane","status":"Ready","roles":["control-plane"],"kubelet_version":"v1.37.0","cpu_capacity":"8","cpu_allocatable":"8","memory_capacity":"16336696Ki","memory_allocatable":"16336696Ki","pod_capacity":"110","pod_allocatable":"110","capacity":{"cpu":"8","ephemeral-storage":"82244976640","hugepages-1Gi":"0","hugepages-2Mi":"0","memory":"16336696Ki","pods":"110"},"allocatable":{"cpu":"8","ephemeral-storage":"82244976640","hugepages-1Gi":"0","hugepages-2Mi":"0","memory":"16336696Ki","pods":"110"}}],"error":null}
```

该示例展示了真实响应中的一个条目；完整 API 此次另返回 `kubepilot-worker` 和 `kubepilot-worker2` 两项，三者都为 Ready。注意：目前 API Schema/转换没有返回 Node Labels（详见质量问题）。

**Pod 查询字段摘录** — 请求 `curl -sS 'http://localhost:8000/api/v1/kubernetes/pods?limit=3'`，实际返回 3 项并含 continuation token：

```json
{"code":"success","message":"Success","data":{"items":[{"name":"coredns-559f6c778d-4g64b","namespace":"kube-system","node_name":"kubepilot-control-plane","phase":"Running","pod_ip":"10.244.0.2","created_at":"2026-12-12T05:11:44Z","containers":[{"name":"coredns","image":"registry.k8s.io/coredns/coredns:v1.14.6","state":"running","restart_count":0,"ready":true}]}],"limit":3,"continue_token":"eyJ2IjoibWV0YS5rOHMuaW8vdjEiLCJydiI6MTE1Miwic3RhcnQiOiIva3ViZS1zeXN0ZW0vY29yZWRucy01NTlmNmM3NzhkLTRnNjRiXHUwMDAwIn0"},"error":null}
```

上例中的 continuation token 精确值来自运行时响应，仅对该 ResourceVersion/分页状态有效；新请求应使用新响应中的 token。

**集群不可用错误示例** — 此前实际删除 `kubepilot` 集群时，对 cluster/nodes/pods 请求均返回 HTTP 502，下例是实际 cluster 接口结果：

```json
{"code":"kubernetes_error","message":"Kubernetes API request failed","data":null,"error":{"code":"kubernetes_error","message":"Kubernetes API request failed"}}
```

客户端初始化/配置缺失在 Mock 测试中验证为 503 `kubernetes_unavailable`；该 503 样本来自自动测试，不是当前真实集群状态。

## 4. 真实测试结果

### 4.1 基础环境检查

本次命令实测：

- Docker Server：`29.9.2`。
- `kind get clusters`：`kubepilot`、`lab-calico`、`lab-cilium` 均存在（其他集群未修改）。
- PostgreSQL 容器：`deploy-postgres-1`，`Up ... (healthy)`；`pg_isready` 返回 `/run/postgresql:5432 - accepting connections`；SQL `select version()` 返回 PostgreSQL `16.16`。
- Redis 容器：`deploy-redis-1`，`Up ... (healthy)`；`redis-cli ping` 返回 `PONG`。
- 两个容器分别 `docker inspect` 健康状态均为 `healthy`。

### 4.2 Kubernetes 实际验证

本次实际执行 `kubectl get nodes -o wide`、`kubectl get pods -A`、`kubectl cluster-info`。结果：

- API Server 可访问：`https://127.0.0.1:38723`。
- 节点：`kubepilot-control-plane`、`kubepilot-worker`、`kubepilot-worker2` 均 `Ready`，Kubernetes `v1.37.0`。
- 所有当前列出的 `kube-system` 和 `local-path-storage` Pods 均为 `1/1 Running`，重启数为 0。
- 后端实际查询 cluster 返回 3/3 Ready；Node API 返回 3 个节点；Pod API 返回来自 `kube-system`、`local-path-storage` 的真实资源。
- 真实 `kubectl get nodes` 中 Worker 的 `ROLES` 为 `<none>`，这是 kind/Kubernetes role 标签显示，不等于缺少自定义用途标签；Kind 配置提供 `kubepilot.io/workload` 用途标签。

### 4.3 后端测试

实际命令：`source .venv/bin/activate && pytest -v`

结果：**10 passed, 1 warning in 0.89s**。覆盖健康检查、依赖失败、Cluster/Node/Pod API、过滤分页、参数限制、连接异常/Context/版本异常及错误脱敏。测试文件 `tests/test_api.py` 使用 Mock Kubernetes API；真实 kind 连通验证是另外执行的真实请求，不应把 Mock 测试描述成真实集群测试。唯一警告：Starlette 提示其 `TestClient` 对 httpx 的使用将弃用，建议未来关注依赖兼容。

### 4.4 API 请求

本次逐项请求：

```bash
curl -sS http://localhost:8000/api/v1/health/live
curl -sS http://localhost:8000/api/v1/health/ready
curl -sS http://localhost:8000/api/v1/kubernetes/cluster
curl -sS http://localhost:8000/api/v1/kubernetes/nodes
curl -sS http://localhost:8000/api/v1/kubernetes/pods
```

五个接口均返回 HTTP 200；health/live 为 `ok`，ready 中 PostgreSQL/Redis 均 `ready`，cluster 为 3 节点/3 Ready，nodes 返回真实三个节点，pods 默认 limit=100 返回当前 13 个系统 Pod、`continue_token=null`。字段样本见 3.3。

### 4.5 前端检查

- `npm run build`：成功，Vite `6.4.6` 构建完成；有 **JavaScript chunk 1,633.32 kB > 500 kB** 的警告。
- Vite 页面 `http://localhost:5173/` HTTP 200；本机局域网地址 `http://192.168.100.100:5173/` HTTP 200。
- `/api/v1/kubernetes/nodes`、`/pods` 经 `http://localhost:5173` 的 Vite 代理均 HTTP 200；cluster 代理返回真实 `kind-kubepilot` 数据。
- **未执行**浏览器自动化/DOM 检查，因此浏览器 Console 是否无错误、Node/Pod 表格视觉渲染状态不能作已通过声明。页面源代码调用后端 API，网络代理数据已验证；浏览器视图人工验收仍需在用户浏览器确认。当前执行环境未提供可用浏览器控制工具。
- `frontend/package.json` 未定义单独的前端自动化测试脚本。

## 5. 代码质量检查

### 5.1 检查结论

| 严重度 | 发现 | 证据与影响 |
|---|---|---|
| Critical | 未发现本次可证实的 Critical 问题 | 当前未做安全扫描；此结论不是完整安全审计。 |
| Major | Node API 未返回目标明确要求的 Node Labels | `backend/app/schemas/node.py` 没有 `labels` 字段；`services/kubernetes.py:list_nodes()` 读取 labels 只用于角色推导，`NodeInfo` 丢弃 labels。UI 暂无展示列。Node API 基本字段真实可用，但该目标字段缺失。 |
| Major | Compose 未按需求把数据库用户名和宿主机端口参数化 | `deploy/docker-compose.yml` 将 `POSTGRES_DB=kubepilot`、`POSTGRES_USER=kubepilot`、端口 `5432:5432` 写死；只有 `POSTGRES_PASSWORD` 使用环境变量。与 target.md 7.4 要求不完全一致。 |
| Major | Kubernetes 客户端缓存不支持集群重建后自动刷新 | `backend/app/integrations/kubernetes/client.py` 的 `@lru_cache(maxsize=1)` 持有旧客户端；删除/重建 kind 后地址变化，曾实测需重启后端恢复。已登记 TODO，当前未修。 |
| Minor | 目标目录与实际目录不一致 | 无 `backend/app/models/`；迁移使用 `backend/migrations/`，依赖定义在根 `pyproject.toml`，测试在根 `tests/`。职责可识别，但路径与 target.md 预期不同，工具/团队若假设预期路径会受影响。 |
| Minor | 缺少后端应用日志 | 静态检索 `backend/app` 未发现 `logging` / logger 使用；FastAPI/Uvicorn 有访问输出，但关键服务/外部依赖异常没有项目级结构化日志。当前前端响应有脱敏，排障记录能力不足。 |
| Minor | Pod 管理页/总览最多读取 500 项 | UI 固定 `limit:500`，虽然 API 支持 continuation token，但页面没有继续加载/分页交互。大集群 Pod 总数和 Running 统计可能被截断。 |
| Minor | 真实集群运行状态的 README/开发文档仍写“尚未验证” | `README.md` 5、22 行及 `docs/development.md` 139 行与本次及之前已完成的真实 kind 创建、资源读取、异常停集群验证记录不一致，应更新文档事实。 |
| Suggestion | 前端构建 chunk 较大 | 本次 Vite 报告 JS chunk 1,633.32 kB，超过 500 kB 警告；不阻断构建，可在后续通过页面级拆包评估。 |
| Suggestion | Redis 在 Compose 中未配置认证，端口映射到所有宿主机接口 | `deploy/docker-compose.yml` 使用 `6379:6379` 且无 Redis 密码。适合隔离可信的本地开发环境；如果主机网络不可信或服务需局域网暴露，应限制端口绑定或补充访问控制。当前是开发环境风险提示，不代表本次已发生泄露。 |
| Suggestion | Pod 容器状态只返回 waiting/running/terminated 分类 | 不返回 `waiting.reason`（例如 CrashLoopBackOff）；能区分 Pod Phase 与容器状态，但后续 Pending/失败诊断需增加 reason/message/events 查询。 |

### 5.2 指定检查项

1. **重复代码**：前端组件页面行密度偏高；Pod/Node store 请求结构分别实现，当前规模下没有证据表明存在影响正确性的重复实现。
2. **main.py 过大**：80 行，负责 lifespan、路由装配、CORS、异常映射和可选直接运行入口。相较“全部业务塞 main”没有发生，但异常处理可后续拆分；本次不做重构。
3. **API 路由中的业务逻辑**：Node/Pod 转换主要在 Service；API 文件负责参数、依赖和响应，基本符合边界。
4. **前端 Mock**：`frontend/src` 搜索未发现固定 Kubernetes Node/Pod Mock；实际 API 返回来自 kind。
5. **未使用依赖**：从 manifest 静态查看，Vue Router、Pinia、Element Plus、ECharts、Axios、FastAPI、Pydantic Settings、SQLAlchemy、Alembic、Redis、Kubernetes Client、pytest 均有相应导入/使用。未做专用依赖扫描，因此不宣称全面判定所有传递依赖。
6. **硬编码凭据**：真实 `.env` 不读取、不展示，`.gitignore` 包含 `.env`；`.env.example` 密码是替换占位符，没有实密码。Compose 用户名/数据库名和宿主机端口硬编码，属于配置灵活性缺口，不是密码泄露证据。此工作区没有 `.git` 元数据，不能验证文件是否曾在历史提交中被跟踪。
7. **敏感信息**：Integration/异常处理向客户端返回通用错误，Mock 测试验证不回传 secret；未发现写日志打印 kubeconfig 内容的代码。不能据此替代完整秘密扫描。
8. **异常处理**：Kubernetes API 错误与初始化错误有 502/503 映射；依赖失败 ready 返回逐项状态和 503。需补项目级日志和缓存刷新行为。
9. **空实现 API**：本次五个应用 API均有实际逻辑且真实/Mock 证据可核；未发现“空实现但成功返回”的应用路由。Alembic migration 是空基线，非 API。
10. **架构目录**：列出于上表，迁移/pyproject/tests/models 与目标目录存在偏差。

## 6. 与第一阶段目标对照

| 验收目标 | 实现状态 | 测试状态 | 证据 |
|---|---|---|---|
| Monorepo 初始化 | 已实现 | 已通过 | 当前真实目录树；前后端和 deploy 分离。路径有数项偏差，见第 1、5 节。 |
| kind 集群配置 | 已实现 | 已通过 | `deploy/kind/cluster.yaml`；本次 `kubectl get nodes -o wide` 3/3 Ready。 |
| PostgreSQL 接入 | 已实现 | 已通过 | Compose 容器 healthy；`pg_isready` accepting connections；ready API database=ready；Alembic 执行成功记录。用户名/宿主端口未参数化是缺口。 |
| Redis 接入 | 已实现 | 已通过 | 容器 healthy；`redis-cli ping` 得到 PONG；ready API redis=ready。 |
| FastAPI 初始化 | 已实现 | 已通过 | Uvicorn 实际运行；health/live HTTP 200；pytest 10 passed。 |
| Vue 初始化 | 已实现 | 已通过 | `npm run build` 成功，Vite 页面和代理 HTTP 200。视觉/Console 未经浏览器验证。 |
| Kubernetes 客户端接入 | 已实现 | 已通过 | 实际 cluster API 返回 Context/version/3 节点；`client.py` 集成封装。缓存刷新问题未解决。 |
| Node 查询 | 部分实现 | 已通过 | 3 个真实 Node 返回状态、CPU/内存/Pod Capacity/Allocatable、版本；Labels 字段缺失。 |
| Pod 查询 | 已实现 | 已通过 | `GET /pods` 返回真实 Namespace、Phase、Node、容器信息；API 支持过滤及 continuation token。UI 最多载入 500 项。 |
| 集群状态查询 | 已实现 | 已通过 | cluster API 实返 connected=true、`kind-kubepilot`、v1.37.0、3/3 Ready。 |
| 前端总览页面 | 已实现 | 已通过 | 页面代码与 API 代理存在；ready、cluster、nodes、pods 代理实际 HTTP 200。浏览器视觉确认未执行。 |
| Node 管理页面 | 已实现 | 已通过 | 页面调用真实 Node API，Vite API 代理 HTTP 200；浏览器表格渲染未确认。 |
| Pod 管理页面 | 已实现 | 已通过 | 页面调用真实 Pod API，支持 Namespace/Phase 筛选；代理 HTTP 200；浏览器表格渲染未确认。 |
| 后端自动化测试 | 已实现 | 已通过 | `pytest -v`：10 passed，1 条 Starlette/httpx 弃用警告。Kubernetes 单元测试使用 Mock。 |
| 前后端集成验证 | 部分实现 | 已通过 | Vite 页面可访问，代理 API 返回真实 kind 数据；浏览器实际 UI/Console 未执行。停止 kind 后端返回 502 的实测发生于此前运行记录，重建后重启后端恢复。 |

> 表格的“测试状态”针对可执行接口/构建/代理验证，不等同浏览器视觉验收。严格的网页渲染仍需人工打开或具备浏览器工具后检查。

## 7. 遗留问题

### 当前尚未解决

- Node API 没有返回 labels，未满足明确字段清单。
- Compose 数据库用户名/宿主机端口仍写死，未完全满足环境变量化要求。
- Kubernetes Client 连接失败后不清除缓存；kind 重建后需要重启后端（TODO 中已有登记）。
- 没有项目级后端日志。
- 浏览器 Console 和 UI 真实渲染没有自动化证据。
- `README.md`、`docs/development.md` 对真实 kind 验证状态陈旧。
- Pod 列表 UI 未使用 API continuation token，最多展示 500 条。

### 影响后续开发的问题/需关注重构

- 若第二阶段加 Deployment 创建、变更、删除，应该先补请求/响应 schemas、Service 边界、权限/错误映射与审计；当前只有只读 CoreV1 查询。
- 当前没有 `models/`、`backend/tests/` 和 `backend/alembic/` 目标路径；第二阶段可决定是否对齐目录，不应在报告审查任务中迁移文件。
- Backend 的 DB Session 已提供但还未被任何业务 API 使用；目标阶段没有业务表是合理的，但新增持久化时需补模型和迁移。
- Redis 当前只有连接与健康检查，无缓存/业务用法。

### 技术限制

- kind Node 是 Docker 容器，资源值来自 Docker/宿主机，不能证明真实物理节点性能或 GPU 能力。
- Capacity/Allocatable 是 Kubernetes 声明资源，不是实时使用率；目前没有 metrics-server/Prometheus 使用指标。
- Kubernetes 连接对单集群/当前进程缓存建模；没有多集群、鉴权用户、RBAC 管理或客户端 refresh。
- Pod 容器状态未返回等待原因与 Events；Pending 原因分析尚未具备数据源。
- 当前没有生产构建部署、TLS、认证、访问控制、资源限额或 CI pipeline。

### 进入第二阶段前必须处理的建议门槛

1. 修复 Node Labels API 返回缺失，并补测试/接口证据。
2. 确认并修复 Compose 用户名与宿主机端口环境变量要求。
3. 明确 Kubernetes 客户端缓存失效/重建策略，至少避免换 API Server endpoint 后仍持续失败。
4. 更新真实验收状态文档；完成浏览器端人工/自动化页面确认。
5. 在开发网络边界可控的前提下继续使用当前 Compose；若转为共享/生产网络，先补 Redis 网络暴露和访问控制基线。

## 8. 第二阶段开发建议：Kubernetes 工作负载管理与调度

### 当前架构支持度

现有模块边界可以承载第二阶段：API 用于请求校验，Schemas 表达 Deployment/容器资源/调度配置，Services 编排业务，Integration 扩充 Kubernetes Apps/Core API 操作，错误通过 FastAPI handler 映射。模块化单体和当前 HTTP 边界不需要改为微服务。

### 建议的实现顺序（本报告不实现这些功能）

1. **设计 Deployment API 契约**：创建、读取、更新、删除；用户输入先由 Pydantic v2 schema 校验，明确 namespace、名称、镜像、replicas、容器端口和资源约束。创建/更新/删除必须使用非成功 HTTP 状态表达 Kubernetes API 错误。
2. **资源 Requests/Limits**：提供 CPU、Memory 的 requests/limits 字段；定义合理默认和上下限，确保 `requests <= limits` 或明确允许省略 limit 的策略；由 Service 映射到 Kubernetes `V1ResourceRequirements`。不把节点 Capacity 误当实时 usage。
3. **Node Selector**：允许 key/value 选择器，提示只允许项目用途标签（如 `kubepilot.io/workload=general|batch`）。不要把保留的 `node-role.kubernetes.io/*` 标签通过 kind 启动配置注入 kubelet；角色由 Kubernetes 管理。
4. **Node Affinity**：分别建模 required/preferred 规则与权重，校验 operator/values 组合；在 API 响应/详情中保留规范化后的调度意图。
5. **Taints/Tolerations**：Node 只读接口先暴露 taints；Deployment schema 单独建 tolerations。调度预览/错误说明应明确 effect、key/value/operator，不自动覆盖集群污点。
6. **状态和 Events**：利用 Apps/Core API 获取 Deployment/ReplicaSet/Pod 和 Events；区分期望副本、可用副本、Pod Phase 与容器 Waiting/Terminated reason。为列表设置分页与筛选，避免前端只加载 500 条。
7. **Pending 诊断**：结合 Pod Events 的 `FailedScheduling` 信息识别资源不足、selector/affinity 不匹配、taints 未容忍等常见原因；原始 Kubernetes message 应在日志中谨慎处理，面向前端返回清晰脱敏的归因及事实来源。
8. **安全与验证**：写操作默认拒绝未授权来源；对名称/Namespace 做边界校验；为 Service 增 Mock 单元测试、真实 kind 创建/更新/删除集成测试；测试 selector/affinity/toleration 及资源不满足时的 Pending 行为；需提供清理测试资源步骤。
9. **客户端生命周期**：第二阶段大量读写前先解决缓存 endpoint 变化和客户端刷新。可设计可测试的单集群客户端提供器；不要在每次 API 请求中无条件重复加载 kubeconfig。

不建议在第二阶段引入自研 Scheduler。优先使用 Kubernetes 原生 Deployment/Scheduler API 及其 Node Selector、Affinity、Taints/Tolerations 机制。

## 9. 总结

1. **第一阶段完成度**：核心骨架和基础连接已真实运行；kind、PostgreSQL、Redis、FastAPI、Vite、真实 Node/Pod API 和 10 个后端测试均通过。Node Labels 目标、Compose env 参数化、浏览器视觉验收、日志等仍有缺口，故不能称“所有明细完全符合 target.md”。
2. **是否具备进入第二阶段条件**：具备开始第二阶段设计/接口草案的条件；建议先完成第 7 节的 4 项主要工程门槛，再扩展写接口。
3. **进入第二阶段前必须修复**：Node Labels 缺字段；Compose 数据库用户/端口配置不符合目标；Kubernetes client cache 在 kind 重建时失效策略；更新真实验收文档并完成浏览器视图确认。
4. **最值得关注的三个技术风险**：
   - Kubernetes 客户端缓存旧 API endpoint，集群重建后后端需重启。
   - API 缺 Node Labels 且 UI Pod 页最多展示 500 条，后续调度/大集群定位能力不完整。
   - Compose Redis 无认证并发布到宿主所有接口；只能用于可信本地开发网络，不能直接当生产暴露方式。

### 本次证据来源与限制

- 本次直接执行 Docker/kind/kubectl/Compose 检查、PostgreSQL/Redis 健康查询、五个 API 请求、`pytest -v` 和 `npm run build`；命令输出保存在当前执行记录中，报告摘录实测结果。
- 浏览器 Console/DOM 未执行（当前没有可用浏览器工具）。
- 当前工作目录没有 Git 元数据，无法判断文件是否已提交、检查历史提交或证明 `.env` 从未进入历史版本。
- 本报告不修改现有业务代码；只新增本报告文件。
