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

后端根据配置选择访问方式：如果设置了 `KUBECONFIG` 或 `K8S_CONTEXT`，加载 kubeconfig；否则先尝试 in-cluster 配置，失败后回退到默认 kubeconfig。相关环境配置为 `KUBECONFIG`（文件路径）、`K8S_CONTEXT`（context 名）、`WORKLOAD_NAMESPACE`（Deployment 写入命名空间，默认 `kubepilot`）和 `DEV_OPERATOR`（审计操作者标签，默认 `local-dev`）。`DEV_OPERATOR` 是开发标签而非认证身份；当前 API 没有用户认证或多租户边界。`.env.example` 不存放 token、证书等 Kubernetes 凭据。

针对 Linux 主机运行 FastAPI 且使用 kind v1.37 的本地路径，`scripts/configure-kubepilot-credentials.sh` 应用 `deploy/rbac/kubepilot-api.yaml`，创建独立 `kubepilot-system/kubepilot-api` ServiceAccount，并使用 TokenRequest 生成默认时长 8h 的短期令牌，输出专用 kubeconfig（默认 `$HOME/.kube/kubepilot-api.conf`，可用 `KUBEPILOT_KUBECONFIG` 改路径；管理 context 可用 `KUBEPILOT_ADMIN_CONTEXT` 指定，默认 `kind-kubepilot`）。脚本设置 kubeconfig 文件 `600`、父目录 `700`。文件应留在用户私有目录，不提交到版本库。脚本末尾的 `kubectl auth can-i` 断言检查 Deployment 写权限只在 `kubepilot`、其他 namespace 写拒绝，以及需要的跨 namespace 只读权限。当前 kind v1.37.0 集群的实际验证结果已记录于 [Phase 2.1 交付报告](phase-2.1-delivery-report.md)。

RBAC 边界是有意不同的两层：ClusterRole 经 ClusterRoleBinding 授予 Nodes、Pods、Events、Deployments、ReplicaSets 的集群范围 `get/list/watch`，因此跨 namespace 查询可读这些列明资源；这一只读权限并非仅限 `kubepilot`。Deployment `create/patch/update/delete` 仅由 `kubepilot` namespace 中的 Role 经 RoleBinding 授予。API 自身也要求 Deployment 写入路径匹配配置的 `WORKLOAD_NAMESPACE`，不能据此扩大 Kubernetes RBAC 范围。仓库提供的 RBAC YAML 固定只在 `kubepilot` namespace 授予 Deployment 写权限；使用该策略时 `WORKLOAD_NAMESPACE` 应保持为 `kubepilot`。若有意更改该配置，必须另行审慎调整 namespace Role/RoleBinding，不应扩大到集群级写权限。

TokenRequest token 默认有效期 8h。重跑脚本生成/写入新 kubeconfig 是凭据轮换步骤，但并不独立撤销旧 token；TokenRequest token 不能单独即时撤销。等待 token 到期，删除 ServiceAccount 可使该身份令牌失效；删除全部相关 RBAC 绑定可移除该身份的权限。部署使用时，凭据只交给后端进程。独立的 `KubernetesClientProvider` 按 kubeconfig 路径/文件修改时间与大小、Context 复用进程内客户端；配置签名变化会重新初始化。`refresh_kubernetes_client()` 支持主动刷新；只对传输层错误或无 HTTP 状态的 API 异常刷新并重试一次，权限拒绝等明确 HTTP 状态不会触发刷新。初始化使用锁串行化；刷新失败时返回清晰的不可用错误，不复用旧实例。日志只写错误类型、Context 名等非凭据信息，不写 kubeconfig 内容、Token 或证书。不提供 kubeconfig 下载或前端凭据访问。

## API 与真实返回要点

成功响应包含 `code`、`message` 和 `data`；错误响应包含相同顶层字段以及通用错误详情。具体字段定义见 `backend/app/schemas/`。

| 方法与路径 | 行为与响应要点 |
| --- | --- |
| `GET /api/v1/health/live` | 进程存活检查，`data.status` 为 `ok`；不检查依赖。 |
| `GET /api/v1/health/ready` | 分别探测 PostgreSQL 和 Redis，`data` 包含 `status` 与 `dependencies.database.status`、`dependencies.redis.status`。依赖异常时 HTTP 503，返回 `readiness_check_failed` 和逐项状态。 |
| `GET /api/v1/kubernetes/cluster` | 从 Kubernetes API 查询节点与版本，`data` 包含 `connected`、`current_context`、`server_version`、`node_count`、`ready_node_count`。 |
| `GET /api/v1/kubernetes/nodes` | 返回节点数组；每项包含 `name`、`status`（`Ready`/`NotReady`）、`roles`、完整的 `labels` 键值映射、`kubelet_version` 以及 capacity/allocatable 的 CPU、内存、Pod 数和资源字典。没有 Labels 时返回空映射。该既有接口保持不变。 |
| `GET /api/v1/nodes/{name}/taints` | 新增的只读单节点污点接口；`data` 包含 `name` 和 `taints` 数组，元素包含 `key`、`value`、`effect`、`time_added`（可空）；节点不存在时沿用 Kubernetes 404 错误映射。 |
| `GET /api/v1/kubernetes/pods` | 返回 `data.items`、`data.limit`、`data.continue_token`。支持可选参数 `namespace`、`node_name`、`phase`、`limit`（默认 100，范围 1–500）和 `continue_token`；每项包含 namespace、节点、阶段、IP、创建时间及容器镜像/状态/重启数/就绪标记。 |
| `GET /api/v1/deployments` | 查询 Deployment 列表；可用 `namespace`、`name`、`label_selector` 筛选。按 Kubernetes RBAC 可读取集群范围中获授权的命名空间。 |
| `GET /api/v1/deployments/{namespace}/{name}` | 查询指定 namespace/name 的 Deployment 详情。 |
| `POST /api/v1/deployments` | 创建 Deployment，成功返回 HTTP 201。必须提供 `Idempotency-Key` 请求头。请求包含名称、namespace、replicas、container_name、image，可选 port、labels、CPU/内存 requests/limits，以及 `scheduling`（可选 `node_selector`、`node_affinity`、`tolerations`）。namespace 必须等于 `WORKLOAD_NAMESPACE`（默认 `kubepilot`）。 |
| `PATCH /api/v1/deployments/{namespace}/{name}` | 部分更新 replicas、image、requests、limits 或 `scheduling`；请求体必须携带详情读取到的 `resource_version`，且需要 `Idempotency-Key` 请求头；仅允许 `WORKLOAD_NAMESPACE`。未提交的业务字段保持不变，调度显式空值清除语义见下文。 |
| `DELETE /api/v1/deployments/{namespace}/{name}` | 删除 Deployment；仅允许 `WORKLOAD_NAMESPACE`，并需要 `Idempotency-Key` 请求头。 |
| `GET /api/v1/audits` | 查询审计记录；支持 `resource_type`、`resource_name`、`operation`、`status`、`start_time`、`end_time`、`page`、`page_size`（默认 20，范围 1–500）；返回 items、total、page、page_size。 |
| `GET /api/v1/audits/{audit_id}` | 查询单条审计详情，不存在返回 HTTP 404。 |

### Deployment 调度约束语义

`scheduling` DTO 表达 Pod 模板的 Kubernetes 调度字段：`node_selector` 是标签键值映射；`node_affinity` 支持 `required` 与 `preferred`，每个 selector term 至少包含一个 `match_expressions` 或 `match_fields` requirement，preferred 权重为 1–100；`tolerations` 支持 `key`、`operator`、`value`、`effect` 和 `toleration_seconds`。服务层负责 DTO 与 Kubernetes Python 客户端原生 `V1PodSpec`、`V1Affinity`、`V1NodeAffinity`、`V1NodeSelector*`、`V1Toleration` 对象之间的转换；读取 Deployment 时也从原生 PodSpec 还原 DTO。

Node affinity 的 operator 仅允许 `In`、`NotIn`、`Exists`、`DoesNotExist`、`Gt`、`Lt`：`In`/`NotIn` 至少一个值；`Exists`/`DoesNotExist` 不得带值；`Gt`/`Lt` 必须且只能带一个整数值。Label key/value 需符合 Kubernetes 标签格式。preferred 每项权重为 1–100。Toleration operator 仅允许 `Equal`、`Exists`；`Exists` 不接受 value，空 key 只能与 `Exists` 搭配；effect 为空或 `NoSchedule`、`PreferNoSchedule`、`NoExecute`；`toleration_seconds` 非负且只适用于 `NoExecute`。这些字段受请求 Schema 校验，不替代 API Server 或 scheduler 的完整策略校验。

PATCH 遵守字段级部分更新：`replicas`、`image`、`requests`、`limits` 和 `scheduling` 仅在显式提交时更新；`replicas`、`image`、`requests`、`limits` 显式 `null` 均返回 422，资源清除请提交合法空映射。必须携带 GET 详情中的 `resource_version`；服务端先比较当前资源版本并将同一版本写入 Kubernetes patch。资源版本过期时返回 HTTP 409，不执行自动覆盖或重试；冲突后应重新读取详情。

省略顶层 `scheduling` 不改变任何调度字段；提交 `scheduling: {}` 也不触碰其内部字段。只显式出现的内部字段才会进入补丁，例如 `node_selector: {}` 清除 nodeSelector，`tolerations: []` 替换为空列表，`node_affinity: null` 清除 nodeAffinity；`required: []` 清除 required 亲和约束，`preferred: []` 清除软亲和条目。顶层 `scheduling: null` 用于清除 nodeSelector、nodeAffinity 和 tolerations。清理未提交字段时保留其现值，显式空值则表示清除；tolerations 使用 strategic merge 的 replace 标记避免与旧列表合并。创建时未提供调度配置对应 Kubernetes 默认值。

Deployment 创建/更新/删除必须提供唯一 `Idempotency-Key`。审计记录通过数据库唯一约束竞争获得执行权，并将操作者、操作、资源和请求内容的 SHA-256 指纹绑定到该 key。首个请求提交 PENDING 后才调用 Kubernetes；同 key/同内容 SUCCESS 重复请求返回持久化结果，不再次写集群；同 key/不同内容返回 409；PENDING、FAILED、UNKNOWN 均拒绝重放。Kubernetes 传输异常及最终审计提交失败可能意味着写操作已经生效，记录为 UNKNOWN 或保留 PENDING，需人工核验集群并在确认后另用新 key；不会自动重放。数据库唯一约束保障多进程并发只获得一个执行者，但 Kubernetes 与数据库不具备跨系统事务，因此这不是严格 exactly-once。读取 Node taints 使用现有 Nodes `get` 权限；Deployment 调度变更仍使用原有 namespace 限定的 Deployment patch 权限。

约束配置由 Kubernetes scheduler 实际执行：nodeSelector 与 required affinity 是硬约束，preferred affinity 是软偏好，tolerations 只容忍匹配污点而不会为 Node 去除 taint。接口不提供调度预览/保证、Pending 或 FailedScheduling 诊断、事件归因、资源可用性预测、GPU 验证或自动修复。Deployment API 返回期望配置和状态；Pod 是否能运行取决于真实集群节点、资源、taints/tolerations 及其他调度策略，需观察 Pod 状态和集群 Events。

集群 API 请求失败时，后端使用通用 Kubernetes 错误响应，不把底层异常详情返回给客户端。Deployment 写失败映射 Kubernetes 状态（例如 403/404/409），响应不暴露底层异常内容。前端状态来自 API 响应；界面不代表服务端主动推送或持续采样的实时流。

PostgreSQL Compose 的 `POSTGRES_DB`、`POSTGRES_USER`、`POSTGRES_PASSWORD`、宿主机 `POSTGRES_PORT` 均来自环境变量；未显式提供时数据库名/用户名/宿主端口默认是 `kubepilot`、`kubepilot`、`5432`，密码必须设置。

## 持久化、审计和迁移

SQLAlchemy engine 与 Redis 客户端按环境配置连接依赖。健康检查使用数据库 `SELECT 1` 和 Redis `PING`。Alembic 位于 `backend/migrations/`：`0001_initial` 是空基线，`0002_operation_audits` 创建 Deployment 操作审计表，`0003_audit_error_metadata` 增加错误类型和结束时间字段，`0004_deployment_write_idempotency` 增加 nullable request_id、请求指纹、成功结果 JSON 及 request_id 唯一约束；既有审计行保留空 request_id。启动有业务审计表的数据库前需执行 `python -m alembic -c backend/alembic.ini upgrade head`。

写操作状态为 `PENDING` → `SUCCESS`、`FAILED` 或 `UNKNOWN`。`UNKNOWN` 表示传输异常时 Kubernetes 可能已提交但响应未确认；数据库最终提交失败则保留 PENDING。重复 key 的数据库唯一约束在提交 PENDING 阶段阻止并发第二次执行。对 PENDING/FAILED/UNKNOWN 的请求不自动重放；根据审计和当前 Deployment 状态人工核验。若完成态数据库提交失败，服务返回 503 并提示核验；客户端应使用原 key 查询审计/人工核实，而不能换 key 盲重试。API 不提供自动协调/恢复机制，且数据库与 Kubernetes 无分布式事务，所以只能做到持久化去重与明确的不确定结果处理，不能保证严格 exactly-once。操作者字段来自 `DEV_OPERATOR`，默认 `local-dev`，只是配置标签，不证明请求者身份。

## Phase 2.2 调度约束验证状态

当前 kind v1.37.0 已真实验证节点 Labels/Taints 查询、带 Node Selector/Required Affinity/Preferred Affinity/Toleration 的 Deployment 创建、调度 PATCH 的字段保留、Pod Template 状态回读和 Pod 实际 Node 分配。验证由 `tests/test_scheduling_kind_integration.py` 触发，使用 `kp-phase22-*` 测试资源并清理。详细运行命令和实际 pytest 输出摘要应记录在 `docs/phase-2.2-delivery-report.md`。这只证明本地 kind 场景，不代表真实硬件或 GPU 验证。

## Prometheus 监控基础设施

Phase 3.0.1-B 在独立 `monitoring` Namespace 通过 Helm release `kube-prometheus-stack` 部署 Prometheus Operator、Prometheus 和 kube-state-metrics。架构为：

```text
kube-state-metrics ── ServiceMonitor ──┐
                                       ├── Prometheus Operator 管理的 Prometheus ── 10 GiB PVC (7d retention)
kubelet/cAdvisor × 3 ── HTTPS + per-node CA/DNS SAN ──┘
```

Prometheus 暴露为 ClusterIP，不使用 NodePort；Grafana、Alertmanager、Node Exporter、CoreDNS、API Server、Controller Manager、Scheduler、kube-proxy、etcd 抓取和默认规则关闭。保留 Operator 是为了通过 Prometheus CRD 管理 Prometheus 与 ServiceMonitor，保留 kube-state-metrics 用于 Node、Pod 和 Deployment 状态指标。Node Exporter 暂不部署：本阶段要求的容器 CPU/Memory 来自 kubelet/cAdvisor，而非主机级 exporter。

固定版本：kube-prometheus-stack Chart `75.15.1`（Operator `v0.83.0`）、Prometheus `v3.5.0`、kube-state-metrics `2.16.0`。Chart values 位于 `deploy/monitoring/kube-prometheus-stack-values.yaml`；采集配置位于 `deploy/monitoring/cadvisor-scrape.yaml`。由于该集群访问 `registry.k8s.io` 后端超时，kube-state-metrics 镜像用 Bitnami legacy 镜像 `docker.io/bitnamilegacy/kube-state-metrics:2.16.0`，仍为上游版本 2.16.0；kind 集群安装时需预加载该镜像。CA 文件由运维通过安全途径提供，作为 `monitoring/kubelet-cadvisor-tls` Secret，不提交到 Git；短期 Kubernetes ServiceAccount token 由 API Server 投射，Prometheus 定期轮换读取 token 文件，不在 Helm values 或仓库存放 Token。

默认 kubelet ServiceMonitor 已关闭，Operator kubelet endpoint/service discovery 也关闭；唯一 cAdvisor 抓取配置是三条显式 HTTPS job。每个 job 绑定一节点地址、DNS SAN、独立 CA 和 `server_name`，`insecure_skip_verify: false`。如此避免默认 kubelet ServiceMonitor 与自定义配置重复采集。正式 RBAC 收敛在 `deploy/monitoring/rbac.yaml`：Prometheus 仅 `get nodes/metrics` 和在 `monitoring` 内发现 Pods/Services/Endpoints/EndpointSlices；kube-state-metrics 只对 Nodes、Pods、Deployments 执行集群范围 `list/watch`；Operator 集群级权限只读 Namespaces、Nodes 和 StorageClasses，其余工作负载/监控 CRD 权限限制在 `monitoring` Namespace。此部署不改现有 Kubepilot RBAC。

验证通过：Prometheus、Operator、kube-state-metrics Pod 均 Ready；Prometheus PVC 为 `Bound`，StorageClass `standard`（local-path）；Targets 中 3 个 kubelet/cAdvisor 和 kube-state-metrics 均 `UP`；CPU/Memory 容器指标和 Node/Pod/Deployment 指标可查询，Node 通过 `node` label 区分。删除并重建 Prometheus Pod 后，Prometheus 从 PVC WAL 重放，既有容器 Memory 查询仍返回历史 series。数据保留 7 天，PVC 容量 10 GiB；local-path 是 kind 单节点本地持久化，不提供跨节点高可用或备份。

## 部署现状与边界

仓库包含 PostgreSQL/Redis Compose、本地运行的后端与前端、kind 集群配置及创建/删除脚本，以及本地 Linux FastAPI 用的凭据脚本和 RBAC YAML。第一阶段已验证后端进程连接真实 kind 集群并读取 Cluster、Node、Pod；该历史验证不是 Phase 2.1 的 Deployment/RBAC 验证，也不是将应用部署到 kind。当前没有应用容器构建、Kubepilot 自身 Kubernetes Deployment/Service/Ingress 清单或 Helm chart；`deploy/rbac/kubepilot-api.yaml` 是后端访问目标集群的身份/权限配置，不是 Kubepilot 应用部署清单。单元测试中的 Kubernetes 交互通过 Mock；`tests/test_scheduling_kind_integration.py` 另提供受限身份下真实 kind 调度验证，使用本次专用资源前缀并清理。
