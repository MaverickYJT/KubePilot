# 架构说明

## 组件与边界

```text
浏览器（Vue 3 + Vite，:5173）
          │ 同源 /api/v1，开发期由 Vite 代理到 :8000
          ▼
Java Spring Boot 业务服务（server/，:8000，/api/v1）
          │ 内部 REST（/internal/v1，裸 JSON）
          ▼
Go 采集服务（collector/，:8001，client-go）
          │ kubeconfig / context 或 in-cluster config
          ▼
Kubernetes API Server

Java 业务服务 ── PostgreSQL（:5432，审计与幂等）
              ── Redis（:6379，就绪检查）
              ── Prometheus（监控指标查询）
```

- **前端**位于 `frontend/`，采用 Vue 3、TypeScript、Vite、Pinia、Element Plus。`frontend/src/api/http.ts` 将 API 基址设为 `/api/v1`，Vite 开发服务器通过 `frontend/vite.config.ts` 把 `/api` 代理到 `http://localhost:8000`。浏览器只请求 Java 服务，不读取、传递或暴露 kubeconfig，也不直接访问 Go 采集服务。
- **Java 业务服务**位于 `server/`，Spring Boot 3.3.5（JDK 21+），入口 `com.kubepilot.server.ServerApplication`。控制器集中在 `server/src/main/java/com/kubepilot/server/controller/`，统一以 `/api/v1` 为前缀；业务规则、参数校验、写入命名空间限制、审计与幂等、监控聚合与负载诊断位于 `service/` 与 `validation/`。访问 Go 采集服务封装在 `client/CollectorClient.java`，访问 Prometheus 封装在 `integration/PrometheusClient.java`。
- **Go 采集服务**位于 `collector/`，入口 `collector/cmd/collector/main.go`。`internal/k8s/` 通过 client-go 连接 Kubernetes，负责 Cluster/Node/Pod/Deployment 采集、DTO 转换、Deployment 乐观锁与 Strategic Merge Patch、负载跟踪快照；`internal/server/` 暴露内部路由 `/internal/v1/*` 与 `/healthz`。采集服务只供 Java 服务内部调用，不对浏览器暴露。
- **本地依赖**由 `deploy/docker-compose.yml` 提供 PostgreSQL 16 与 Redis 7。Compose 文件只启动这两个依赖，不包含 API 或前端服务。
- **集群演练**由 `deploy/kind/cluster.yaml` 和 `scripts/kind-create.sh`、`scripts/kind-delete.sh` 管理。配置定义一个 control-plane 和两个 worker，节点均为容器，不是真实物理机；kind 不提供真实 GPU。

## Kubernetes 凭据与访问

Go 采集服务根据配置选择访问方式：如果设置了 `KUBECONFIG` 或 `K8S_CONTEXT`，按 kubeconfig/context 加载；否则先尝试 in-cluster 配置，失败后回退到默认 kubeconfig（如 `~/.kube/config`）。`internal/k8s/service.go` 中的 `Provider` 在进程内缓存客户端，按 kubeconfig 路径、文件修改时间/大小与 context 组成的签名判断是否重建，并以互斥锁串行化初始化。`.env.example` 不存放 token、证书等 Kubernetes 凭据。

`scripts/configure-kubepilot-credentials.sh` 应用 `deploy/rbac/kubepilot-api.yaml`，创建独立 `kubepilot-system/kubepilot-api` ServiceAccount，并使用 TokenRequest 生成默认时长 8h 的短期令牌，输出专用 kubeconfig（默认 `$HOME/.kube/kubepilot-api.conf`，可用 `KUBEPILOT_KUBECONFIG` 改路径；管理 context 可用 `KUBEPILOT_ADMIN_CONTEXT` 指定，默认 `kind-kubepilot`）。脚本仅依赖 `kubectl`，设置 kubeconfig 文件 `600`、父目录 `700`，并以 `kubectl auth can-i` 校验权限矩阵。文件应留在用户私有目录，不提交到版本库。

RBAC 边界是有意不同的两层：ClusterRole 经 ClusterRoleBinding 授予 Nodes、Pods、Events、Deployments、ReplicaSets 的集群范围 `get/list/watch`；Deployment `create/patch/update/delete` 仅由 `kubepilot` namespace 中的 Role 经 RoleBinding 授予。Java 服务自身也要求 Deployment 写入路径匹配配置的 `WORKLOAD_NAMESPACE`（默认 `kubepilot`），不能据此扩大 Kubernetes RBAC 范围。若有意修改 `WORKLOAD_NAMESPACE`，必须另行调整 namespace Role/RoleBinding，不应扩大到集群级写权限。

TokenRequest token 默认有效期 8h。重跑脚本可轮换本地 kubeconfig，但不会独立即时撤销旧的 TokenRequest token；旧 token 到期前仍可能有效。删除 ServiceAccount 可使该身份令牌失效；删除全部相关 RBAC 绑定可移除权限。不提供 kubeconfig 下载或前端凭据访问。

## API 与真实返回要点

成功响应统一为 `{"code":"success","message":"Success","data":...,"error":null}`；错误响应保留相同顶层字段并返回相应 HTTP 状态码（`error.code`、`error.message`）。参数校验失败返回 422 `validation_error`，Kubernetes 请求失败按采集服务透传的状态码映射为 `kubernetes_error`（默认 502），采集服务不可用返回 503 `kubernetes_unavailable`，Prometheus 不可用返回 503 `prometheus_unavailable`。

| 方法与路径 | 行为与响应要点 |
| --- | --- |
| `GET /api/v1/health/live` | 进程存活检查，`data.status` 为 `ok`；不检查依赖。 |
| `GET /api/v1/health/ready` | 分别探测 PostgreSQL 和 Redis，`data` 包含 `status` 与 `dependencies.database.status`、`dependencies.redis.status`。依赖异常时 HTTP 503，返回 `readiness_check_failed` 和逐项状态。 |
| `GET /api/v1/kubernetes/cluster` | 经由采集服务查询节点与版本，`data` 包含 `connected`、`current_context`、`server_version`、`node_count`、`ready_node_count`。 |
| `GET /api/v1/kubernetes/nodes` | 返回节点数组；每项包含 `name`、`status`（`Ready`/`NotReady`）、`roles`、完整的 `labels` 键值映射、`kubelet_version` 以及 capacity/allocatable 的 CPU、内存、Pod 数和资源字典。没有 Labels 时返回空映射。 |
| `GET /api/v1/nodes/{name}/taints` | 只读单节点污点接口；`data` 包含 `name` 和 `taints` 数组，元素包含 `key`、`value`、`effect`、`time_added`（可空）；节点不存在时沿用 Kubernetes 404 映射。 |
| `GET /api/v1/kubernetes/pods` | 返回 `data.items`、`data.limit`、`data.continue_token`。支持可选参数 `namespace`、`node_name`、`phase`、`limit`（默认 100，范围 1–500）和 `continue_token`。 |
| `GET /api/v1/deployments` | 查询 Deployment 列表；可用 `namespace`、`name`、`label_selector` 筛选。按 Kubernetes RBAC 可读取获授权的命名空间。 |
| `GET /api/v1/deployments/{namespace}/{name}` | 查询指定 namespace/name 的 Deployment 详情。 |
| `GET /api/v1/deployments/{namespace}/{name}/tracking` | 负载跟踪与诊断：关联 ReplicaSet/Pod、节点调度信息，以及 Pending/失败原因诊断。 |
| `POST /api/v1/deployments` | 创建 Deployment，成功返回 HTTP 201。必须提供 `Idempotency-Key` 请求头。namespace 必须等于 `WORKLOAD_NAMESPACE`。 |
| `PATCH /api/v1/deployments/{namespace}/{name}` | 部分更新 replicas、image、requests、limits 或 `scheduling`；请求体必须携带详情读取到的 `resource_version`，且需要 `Idempotency-Key` 请求头；仅允许 `WORKLOAD_NAMESPACE`。 |
| `DELETE /api/v1/deployments/{namespace}/{name}` | 删除 Deployment；仅允许 `WORKLOAD_NAMESPACE`，并需要 `Idempotency-Key` 请求头。 |
| `GET /api/v1/audits` | 查询审计记录；支持 `namespace`、`resource_type`、`resource_name`、`operation`、`status`、`start_time`、`end_time`、`page`、`page_size`（默认 20，范围 1–500）；返回 items、total、page、page_size。 |
| `GET /api/v1/audits/{audit_id}` | 查询单条审计详情，不存在返回 HTTP 404。 |
| `GET /api/v1/audits/request-status?request_id=...` | 按幂等键查询执行状态。 |
| `GET /api/v1/monitoring/*` | 监控聚合接口：`/cluster/overview`、`/nodes/{node_name}`、`/pods/{namespace}/{pod_name}`、`/deployments/{namespace}/{deployment_name}`、`/query`。数据来自 Prometheus 与 Go 采集快照。 |

### Deployment 调度约束语义

`scheduling` DTO 表达 Pod 模板的 Kubernetes 调度字段：`node_selector` 是标签键值映射；`node_affinity` 支持 `required` 与 `preferred`，每个 selector term 至少包含一个 `match_expressions` 或 `match_fields` requirement，preferred 权重为 1–100；`tolerations` 支持 `key`、`operator`、`value`、`effect` 和 `toleration_seconds`。Java 侧 `DeploymentValidator` 负责请求校验；Go 采集服务负责将调度字段转换为 PodSpec 并构造 Strategic Merge Patch，读取 Deployment 时从真实 PodSpec 还原 DTO。

Node affinity 的 operator 仅允许 `In`、`NotIn`、`Exists`、`DoesNotExist`、`Gt`、`Lt`：`In`/`NotIn` 至少一个值；`Exists`/`DoesNotExist` 不得带值；`Gt`/`Lt` 必须且只能带一个整数值。Label key/value 需符合 Kubernetes 标签格式。preferred 每项权重为 1–100。Toleration operator 仅允许 `Equal`、`Exists`；`Exists` 不接受 value，空 key 只能与 `Exists` 搭配；effect 为空或 `NoSchedule`、`PreferNoSchedule`、`NoExecute`；`toleration_seconds` 非负且只适用于 `NoExecute`。这些字段受请求校验约束，不替代 API Server 或 scheduler 的完整策略校验。

PATCH 遵守字段级部分更新：`replicas`、`image`、`requests`、`limits` 和 `scheduling` 仅在显式提交时更新；`replicas`、`image`、`requests`、`limits` 显式 `null` 均返回 422，资源清除请提交合法空映射。必须携带 GET 详情中的 `resource_version`；采集服务先将当前资源版本与请求版本比较，再以该版本执行 Patch。资源版本过期时返回 HTTP 409，不执行自动覆盖或重试；冲突后应重新读取详情。

省略顶层 `scheduling` 不改变任何调度字段；提交 `scheduling: {}` 也不触碰其内部字段。只显式出现的内部字段才会进入补丁，例如 `node_selector: {}` 清除 nodeSelector，`tolerations: []` 替换为空列表，`node_affinity: null` 清除 nodeAffinity；`required: []` 清除 required 亲和约束，`preferred: []` 清除软亲和条目。顶层 `scheduling: null` 用于清除 nodeSelector、nodeAffinity 和 tolerations。清理未提交字段时保留其现值，显式空值则表示清除；tolerations 使用 strategic merge 的 replace 标记避免与旧列表合并。创建时未提供调度配置对应 Kubernetes 默认值。

Deployment 创建/更新/删除必须提供唯一 `Idempotency-Key`（1..128 字符）。审计记录通过数据库唯一约束竞争获得执行权，并将操作者、操作、资源和请求内容的 SHA-256 指纹绑定到该 key。首个请求提交 PENDING 后才调用 Go 采集服务；同 key/同内容 SUCCESS 重复请求返回持久化结果，不再次写集群；同 key/不同内容返回 409；PENDING、FAILED、UNKNOWN 均拒绝重放。Kubernetes 传输异常及最终审计提交失败可能意味着写操作已经生效，记录为 UNKNOWN 或保留 PENDING，需人工核验集群并在确认后另用新 key；不会自动重放。数据库唯一约束保障多进程并发只获得一个执行者，但 Kubernetes 与数据库不具备跨系统事务，因此这不是严格 exactly-once。

约束配置由 Kubernetes scheduler 实际执行：nodeSelector 与 required affinity 是硬约束，preferred affinity 是软偏好，tolerations 只容忍匹配污点而不会为 Node 去除 taint。接口不提供调度预览/保证、资源可用性预测、GPU 验证或自动修复。Deployment API 返回期望配置和状态；Pod 是否能运行取决于真实集群节点、资源、taints/tolerations 及其他调度策略。

错误全部由 `GlobalExceptionHandler` 统一映射，不把底层异常详情返回给客户端；日志只记录错误类别/状态码等非敏感信息。前端状态来自 API 响应；界面不代表服务端主动推送或连续采样的实时流。

PostgreSQL Compose 的 `POSTGRES_DB`、`POSTGRES_USER`、`POSTGRES_PASSWORD`、宿主机 `POSTGRES_PORT` 均来自环境变量；未显式提供时数据库名/用户名/宿主端口默认是 `kubepilot`、`kubepilot`、`5432`，密码必须设置。

## 持久化、审计与健康检查

Java 服务通过 `AppConfig` 创建 HikariCP 数据源，`DATABASE_URL` 同时兼容 `postgresql+psycopg://`、`postgresql://` 与 `jdbc:postgresql://` 前缀，并可从 URL 中解析用户名与密码；也可用 `SPRING_DATASOURCE_URL` 覆盖。Redis 由 Spring Data Redis 按 `REDIS_URL` 连接。健康检查使用 `SELECT 1` 和 Redis `PING`。审计表 `operation_audits` 的建表语句在 `server/src/main/resources/schema.sql`；`application.yml` 默认 `spring.sql.init.mode: never`，新环境需在首次启动前手动执行该 SQL。

写操作状态为 `PENDING` → `SUCCESS`、`FAILED` 或 `UNKNOWN`。`UNKNOWN` 表示传输异常时 Kubernetes 可能已提交但响应未确认；数据库最终提交失败则保留 PENDING。重复 key 的数据库唯一约束在提交 PENDING 阶段阻止并发第二次执行。对 PENDING/FAILED/UNKNOWN 的请求不自动重放；根据审计和当前 Deployment 状态人工核验。若完成态数据库提交失败，服务返回 503 并提示核验。API 不提供自动协调/恢复机制，且数据库与 Kubernetes 无分布式事务，所以只能做到持久化去重与明确的不确定结果处理，不能保证严格 exactly-once。操作者字段来自 `DEV_OPERATOR`，默认 `local-dev`，只是配置标签，不证明请求者身份。

## 监控数据流

监控聚合由 Java `MonitoringService` 编排：通过 `PrometheusClient` 查询 Prometheus 指标（容器 CPU/内存、Node 容量、Pod 状态等），并通过 `CollectorClient` 获取 Go 采集服务的集群/节点/Pod/Deployment 快照与元数据（如 Node 容量/可分配量、资源请求量），合并后返回统一 DTO。Prometheus 不可达时返回 503 `prometheus_unavailable`。

### Prometheus 监控基础设施

Phase 3.0.1-B 在独立 `monitoring` Namespace 通过 Helm release `kube-prometheus-stack` 部署 Prometheus Operator、Prometheus 和 kube-state-metrics。架构为：

```text
kube-state-metrics ── ServiceMonitor ──┐
                                       ├── Prometheus Operator 管理的 Prometheus ── 10 GiB PVC (7d retention)
kubelet/cAdvisor × 3 ── HTTPS + per-node CA/DNS SAN ──┘
```

Prometheus 暴露为 ClusterIP，不使用 NodePort；Grafana、Alertmanager、Node Exporter、CoreDNS、API Server、Controller Manager、Scheduler、kube-proxy、etcd 抓取和默认规则关闭。保留 Operator 是为了通过 Prometheus CRD 管理 Prometheus 与 ServiceMonitor，保留 kube-state-metrics 用于 Node、Pod 和 Deployment 状态指标。容器 CPU/Memory 来自 kubelet/cAdvisor，而非主机级 exporter。

固定版本：kube-prometheus-stack Chart `75.15.1`（Operator `v0.83.0`）、Prometheus `v3.5.0`、kube-state-metrics `2.16.0`。Chart values 位于 `deploy/monitoring/kube-prometheus-stack-values.yaml`；采集配置位于 `deploy/monitoring/cadvisor-scrape.yaml`。由于该集群访问 `registry.k8s.io` 后端超时，kube-state-metrics 镜像用 Bitnami legacy 镜像 `docker.io/bitnamilegacy/kube-state-metrics:2.16.0`，仍为上游版本 2.16.0；kind 集群安装时需预加载该镜像。CA 文件由运维通过安全途径提供，作为 `monitoring/kubelet-cadvisor-tls` Secret，不提交到 Git；短期 Kubernetes ServiceAccount token 由 API Server 投射，Prometheus 定期轮换读取 token 文件，不在 Helm values 或仓库存放 Token。

正式 RBAC 收敛在 `deploy/monitoring/rbac.yaml`：Prometheus 仅 `get nodes/metrics` 和在 `monitoring` 内发现 Pods/Services/Endpoints/EndpointSlices；kube-state-metrics 只对 Nodes、Pods、Deployments 执行集群范围 `list/watch`；Operator 集群级权限只读 Namespaces、Nodes 和 StorageClasses，其余工作负载/监控 CRD 权限限制在 `monitoring` Namespace。此部署不改现有 Kubepilot RBAC。

## 部署现状与边界

仓库包含 PostgreSQL/Redis Compose、本地运行的 Java 与 Go 服务、前端、kind 集群配置及创建/删除脚本，以及生成受限 kubeconfig 的凭据脚本和 RBAC YAML。当前没有应用容器构建、Kubepilot 自身 Kubernetes Deployment/Service/Ingress 清单或 Helm chart；`deploy/rbac/kubepilot-api.yaml` 是采集服务访问目标集群的身份/权限配置，不是 Kubepilot 应用部署清单。自动化测试中的 Kubernetes 交互通过 fake/Mock 替代；历史阶段报告（`docs/phase-*.md`）记录当时的真实 kind 验证结果，仅作为历史记录。
