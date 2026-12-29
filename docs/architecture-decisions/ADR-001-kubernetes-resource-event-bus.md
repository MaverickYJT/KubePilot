# ADR-001：Kubernetes 资源事件总线边界（Go Collector + Kafka + Java Backend）

- 状态：Accepted（用户已确认架构选择 A；仅确认架构边界，不代表已进入实现）
- 日期：2026-12-29
- 阶段：Phase 3.0.3.3 安全基线与架构边界审查
- 相关文档：`docs/phase-3.0.3.2-architecture-audit-report.md`、`docs/phase-3.0.3.3-security-architecture-review.md`、`docs/architecture-decisions/ADR-002-authentication-and-service-security.md`
- 当前分支/提交：`refactor/go-collector-java-server` / `8bdc928`

## 1. 背景

用户已正式确认 Kafka 架构选择 A：

1. Go Informer 监听 Kubernetes 资源变化。
2. Go Collector 将标准化资源事件发送到 Kafka。
3. Java Backend 消费 Kafka 资源事件并处理业务状态。
4. Prometheus 继续负责 CPU、Memory 等时序指标。
5. 不将高频 CPU/Memory 样本默认写入 Kafka。

当前工作区实际代码仍是：

```text
Vue → Java REST (/api/v1) → 同步 HTTP (/internal/v1) → Go Collector → Kubernetes API
Java → Prometheus HTTP API（CPU/Memory 等指标）
Go → Kubernetes（同步 LIST/GET，以及 Deployment 写操作）
```

代码、依赖与部署配置中均不存在 Kafka：

- `collector/go.mod:5-9` 仅依赖 `k8s.io/api`、`k8s.io/apimachinery`、`k8s.io/client-go`，无任何 Kafka 客户端。
- `server/pom.xml:24-52` 无 `spring-kafka` / `kafka-clients` 依赖。
- `deploy/docker-compose.yml:1-27` 仅定义 `postgres` 与 `redis`，无 Kafka 服务。
- `server/src/main/resources/application.yml` 无 Kafka 配置。
- 代码中无 Informer、Watch、Producer、Consumer、Topic、消息 Schema 或 DLQ 实现。

本 ADR 的作用是把用户确认的架构边界固化为正式决策，并明确：

- 各组件职责与不做事项；
- Go 现有 Deployment 写操作的安全边界与处理建议；
- 后续 Kafka 设计必须遵守的边界（本阶段不实现）。

## 2. 决策

采用如下目标架构与职责边界，按阶段落地：

1. **Go Collector** 使用 client-go SharedInformer（List/Watch + 本地缓存）监听 Kubernetes 资源；对资源事件做标准化；未来作为 Kafka Producer 发布资源事件。
2. **Kafka** 只承载 Kubernetes 资源事件流，不承载 Prometheus CPU/Memory 等时序样本；不将 Kafka 作为 Deployment 写命令通道。
3. **Java Backend** 保留现有 `/api/v1` REST API；后续增加 Kafka Consumer；负责资源事件的业务处理、幂等、数据库持久化、用户认证授权、操作审计与业务校验。
4. **Prometheus** 继续由 kubelet/cAdvisor 与 kube-state-metrics 采集；Java 继续通过 Prometheus API 查询 CPU/Memory 等指标；不把 Prometheus 时序样本重复写入 Kafka。
5. Go 现有同步 HTTP 查询接口暂时保留；现有 Deployment 写操作**不删除**，在完成服务间认证与安全加固前不得继续以无认证方式暴露（详见第 5 节）。
6. 本阶段不引入 Kafka 依赖、不创建 Topic、不实现 Informer/Producer/Consumer、不修改现有 REST API 契约、不修改数据库 Schema、不修改现有 Kubernetes RBAC。

## 3. 目标架构图

> 图例：实线为当前已存在或将保留的同步链路；虚线为后续阶段规划能力（本阶段未实现）。

```mermaid
flowchart LR
    subgraph Client["浏览器"]
        Vue["Vue 3 控制台<br/>frontend/"]
    end

    subgraph Java["Java Spring Boot 业务服务<br/>server/ · /api/v1"]
        Sec["认证/授权层（规划）<br/>Spring Security + JWT"]
        Ctrl["REST Controller"]
        Svc["Service 层<br/>业务校验 / 审计 / 幂等"]
        CC["CollectorClient<br/>同步 HTTP"]
        PC["PrometheusClient"]
        Consumer["Kafka Consumer（规划）<br/>幂等 / 持久化 / 业务处理"]
    end

    subgraph Go["Go Collector 采集服务<br/>collector/ · /internal/v1"]
        GSrv["内部 HTTP Server<br/>读接口 + 受保护的 Deployment 写接口"]
        Inf["SharedInformer（规划）<br/>client-go List/Watch"]
        Norm["资源事件标准化（规划）"]
        Producer["Kafka Producer（规划）"]
        KSvc["k8s Service<br/>client-go 同步读写"]
    end

    subgraph Infra["基础设施"]
        PG[("PostgreSQL<br/>operation_audits<br/>+ 未来资源状态/账号表")]
        Redis[("Redis<br/>当前仅健康检查 PING")]
        Kafka[["Kafka（规划，当前不存在）<br/>仅 Kubernetes 资源事件"]]
        Prom[("Prometheus<br/>kube-prometheus-stack")]
    end

    K8s[("Kubernetes API Server")]
    Kubelet["kubelet / cAdvisor"]
    KSM["kube-state-metrics"]

    Vue -->|"HTTPS /api/v1 + Bearer JWT（规划）"| Sec --> Ctrl --> Svc
    Svc --> CC -->|"服务间认证（规划）：Token / mTLS"| GSrv
    Svc --> PG
    Svc --> Redis
    Svc --> PC -->|"PromQL /api/v1/query*"| Prom

    GSrv --> KSvc -->|"同步 LIST/GET + 受保护写操作"| K8s
    K8s -.->|"Watch / Informer 事件（规划）"| Inf --> Norm --> Producer -.-> Kafka
    Kafka -.->|"资源事件（规划）"| Consumer --> Svc
    Consumer -.->|"幂等写入资源状态（规划）"| PG

    Kubelet -->|"scrape /metrics/cadvisor"| Prom
    KSM -->|"scrape"| Prom
```

说明：

- 图中 Kafka 与 Informer/Producer/Consumer 均为规划能力，当前仓库没有对应代码或依赖。
- CPU/Memory 等时序指标继续沿 `kubelet/cAdvisor + kube-state-metrics → Prometheus → Java PrometheusClient → MonitoringService` 链路查询，不经过 Kafka。
- 浏览器仍然只访问 Java `/api/v1`，不直接访问 Go、Kubernetes 或 Prometheus。
- 图中 `Sec` 认证授权层是 ADR-002 的规划内容，本阶段未实现。

## 4. 组件职责与边界

| 组件 | 当前已实现（代码事实） | 后续职责（本决策确认） | 明确不做 |
|---|---|---|---|
| Go Collector（`collector/`） | 同步 HTTP 读接口：`/internal/v1/cluster`、`/nodes`、`/pods`、`/deployments`、`/deployments/{ns}/{name}/tracking-snapshot` 等；同步 Deployment 写接口：`POST/PATCH/DELETE /internal/v1/deployments`；默认监听 `0.0.0.0:8001`；无认证（`collector/internal/server/server.go:34-169`、`collector/internal/config/config.go:16-24`） | 使用 client-go SharedInformer（`List`/`Watch` + 本地缓存）监听 Kubernetes 资源；将资源对象标准化为统一事件；未来作为 Kafka Producer 发布事件；保留现有同步 HTTP 查询接口作为过渡期读路径；现有 Deployment 写操作保留但必须经过服务间认证与命名空间护栏 | 不查询 Prometheus；不直接连接 PostgreSQL/Redis 业务存储；不将 CPU/Memory 时序样本写入 Kafka；不在无认证状态下继续暴露内部写接口 |
| Kafka（当前不存在） | 无依赖、无配置、无 Topic、无 Producer/Consumer | 只传输 Kubernetes 资源事件；后续设计 Topic、消息 Schema、分区键、消息 ID、重试、DLQ、幂等消费与可观测性 | 不承载 Prometheus CPU/Memory 时序样本；不作为 Deployment 写命令通道；不与现有同步读接口混为同一协议 |
| Java Backend（`server/`） | `/api/v1` REST：Kubernetes 查询、Deployment 读写、审计查询、Monitoring 查询、Health；`DeploymentService` 负责参数校验、命名空间限制、`operation_audits` 幂等与审计；`MonitoringService` 查询 Prometheus；`CollectorClient` 同步调用 Go（`server/src/main/java/com/kubepilot/server/service/DeploymentService.java:61-167`、`CollectorClient.java:41-129`） | 保留现有 REST API；后续增加 Kafka Consumer；负责资源事件的业务处理、幂等、数据库持久化；继续作为用户认证、角色授权、业务校验、操作审计的唯一对外入口 | 不从 Prometheus 之外的地方读取 CPU/Memory 时序指标；不把用户写请求伪装成 Kafka 资源事件；不绕过认证/审计直接调用 Go |
| Prometheus（运维部署） | 采集 kubelet/cAdvisor 与 kube-state-metrics（`deploy/monitoring/`、`docs/development.md:213-347`）；Java 通过 `PrometheusClient` 查询 `/api/v1/query`、`/api/v1/query_range`（`PrometheusClient.java:55-141`、`MonitoringService.java:56-225`） | 继续采集 kubelet/cAdvisor 与 kube-state-metrics；Java 继续通过 Prometheus API 查询 CPU/Memory；保留 7 天 retention 与现有监控部署配置 | 不把 Prometheus 时序样本默认写入 Kafka；不由 Go 直接查询 Prometheus；不将 Prometheus 数据与 Kafka 资源事件混用同一消息契约 |

## 5. Go Collector 现有 Deployment 写操作：安全边界分析与建议

### 5.1 当前事实

- Go 内部接口 `POST /internal/v1/deployments`、`PATCH /internal/v1/deployments/{namespace}/{name}`、`DELETE /internal/v1/deployments/{namespace}/{name}` 直接执行 Kubernetes 写操作（`collector/internal/server/server.go:117-150`）。
- Go 默认监听 `0.0.0.0:8001`（`collector/internal/config/config.go:19-20`），HTTP 层无认证、无 TLS（`collector/cmd/collector/main.go:24-29`、`server.go:34-169`）。
- Go 的 `CreateDeployment` / `PatchDeployment` / `DeleteDeployment` 不校验 Java 侧的 `WORKLOAD_NAMESPACE`；创建时接受请求体中的任意 `namespace`（`collector/internal/k8s/deployments.go:54-114`）；PATCH 只校验 `resource_version` 与 JSON 结构（`deployments.go:120-202`）；DELETE 直接删除（`deployments.go:116-118`）。
- Java 侧在调用 Go 前执行 `DeploymentValidator` 参数校验、`writeNamespaceCheck` 命名空间限制、`AuditService.acquire/finish` 幂等与审计，然后由 `CollectorClient` 无凭据调用 Go（`DeploymentService.java:61-167,169-173`、`CollectorClient.java:61-129`）。
- 因此，任何能访问 Go `:8001` 的客户端都可以直接调用写接口，绕过 Java 校验、命名空间限制、幂等与操作审计；实际影响范围取决于 Go 使用的 kubeconfig 权限。仓库提供的受限 kubeconfig（`deploy/rbac/kubepilot-api.yaml:54-65`）仅允许 `kubepilot` 命名空间写 Deployment，但 Go 在无配置时会回退到 in-cluster 或默认 kubeconfig（`collector/internal/k8s/service.go:68-102,140-146`），本地开发可能使用管理员 kubeconfig，风险会扩大。

### 5.2 建议（不删除写操作）

**短期（安全基线阶段）保留同步写路径，但必须加固：**

1. Java 仍是 Deployment 写操作的唯一业务入口：保留 `DeploymentValidator`、`writeNamespaceCheck`、`operation_audits` 幂等与审计（`DeploymentService.java`）。
2. Go 内部所有 `/internal/v1/**` 增加服务间认证（推荐先共享密钥 Token，生产 Kubernetes 目标为 mTLS；详见 ADR-002），拒绝未认证调用（401）。
3. Go 对 Create/Patch/Delete 增加应用级命名空间护栏：读取与 Java 一致的 `WORKLOAD_NAMESPACE`（或专用 `COLLECTOR_WORKLOAD_NAMESPACE`），非允许命名空间返回 403；作为对 Kubernetes RBAC 的纵深防御。
4. 继续使用仓库提供的受限 kubeconfig / ServiceAccount 最小权限（`scripts/configure-kubepilot-credentials.sh`、`deploy/rbac/kubepilot-api.yaml`），避免以管理员 kubeconfig 运行 Go 服务。
5. 将来如拆分读写身份，可为 Go 的读客户端与写客户端使用不同 ServiceAccount；但需单独阶段与 RBAC 变更确认，本阶段不修改 RBAC。
6. 补充 Go 侧认证与命名空间护栏测试、Java 侧携带认证头的测试。

**不将 Deployment 写操作迁移到 Kafka：**

- Kafka 是资源事件总线，不是命令总线；Deployment 写操作需要同步结果、乐观锁冲突（409）、幂等键与审计状态（`PENDING/SUCCESS/FAILED/UNKNOWN`），当前同步 `Java → Go → Kubernetes` 语义明确（`DeploymentService.java:86-167`）。本决策不为写操作引入 Kafka Command Topic。
- 若未来希望 Go 只读、由 Java 直接写 Kubernetes，需要单独评估 Java 侧 Kubernetes 客户端/凭据管理与 RBAC 拆分；本阶段不删除 Go 写操作，也不预设该迁移。

## 6. Kafka 事件范围与 Prometheus 职责边界

### 6.1 数据分类与传输边界

| 数据类别 | 当前来源 | 当前查询链路 | 是否进入 Kafka |
|---|---|---|---|
| Kubernetes 资源状态（Node、Pod、Deployment、ReplicaSet、Event 等对象字段、状态、resourceVersion） | Kubernetes API Server | Go Collector 同步 LIST/GET；未来由 SharedInformer 转为事件 | **是（未来）**：只传输资源变化事件 |
| Kubernetes 资源事件（ADDED/MODIFIED/DELETED） | Kubernetes Watch | 当前无 Watch/Informer | **是（未来）**：Go Producer → Kafka → Java Consumer |
| 容器 CPU 使用量（cores） | kubelet/cAdvisor → Prometheus，`container_cpu_usage_seconds_total` 经 `rate(...[5m])` | Java `PrometheusClient` 查询 Prometheus `query/query_range` | **否**：不默认写入 Kafka |
| 容器 Memory 使用量（bytes） | kubelet/cAdvisor → Prometheus，`container_memory_working_set_bytes` | Java `PrometheusClient` 查询 Prometheus | **否** |
| CPU/Memory 容量、Allocatable、Requests/Limits | Kubernetes Node/Pod 对象字段（Go 快照） | Go 快照 + Java `QuantityParser` 聚合 | 否（作为 K8s 资源对象字段可由资源事件承载；非 Prometheus 样本） |
| Consumer 状态/offset/DLQ 指标 | Kafka Consumer（未来） | 未来观测体系 | — |

结论：

- Prometheus 继续采集 kubelet/cAdvisor 与 kube-state-metrics（`deploy/monitoring/`、`docs/development.md:213-347`）；Java 继续通过 Prometheus API 查询 CPU/Memory（`PrometheusClient.java:55-141`）。
- 不将 Prometheus 高频 CPU/Memory 样本重复写入 Kafka，也不要求 Java 从 Kafka 读取时序指标。
- Kafka 只负责 Kubernetes 资源事件传输；事件体不包含 CPU/Memory 使用时序样本。

### 6.2 后续消息契约与可靠性设计输入（未实现，待后续阶段确认）

以下仅为后续设计输入，本阶段不创建 Topic、不写代码、不引入依赖：

- **Topic 规划**：按资源事件主题划分（例如 `kubepilot.k8s.resource-events.v1`），后续可再按资源类型/集群分 Topic；命名与分区数需独立评审。
- **消息信封（建议字段）**：`message_id`、`schema_version`、`cluster_id`、`resource_type`、`api_version`、`namespace`、`resource_name`、`uid`、`resource_version`、`event_type`（ADDED/MODIFIED/DELETED/BOOKMARK 处理策略）、`event_time`、`publish_time`、`payload`。
- **分区键**：至少包含 `cluster_id`，并按 `resource_type + namespace + name`（或 `uid`）保证同一资源的顺序性；具体键格式需与多集群规划一起确认。
- **幂等与去重**：Producer 使用幂等发送与 `acks=all`（客户端能力待选型；当前无 Kafka 客户端依赖）；Consumer 以 `message_id` 或 `(cluster_id, resource_type, uid, resource_version, event_type)` 建立幂等键并持久化去重；处理成功后手动提交 offset。
- **重试与 DLQ**：区分可重试与不可重试错误；重试耗尽进入 DLQ；避免单条坏消息阻塞分区；记录消费延迟与失败指标。
- **顺序与乱序**：按资源 key 分区保证同资源有序；消费端按 `resource_version`/事件时间处理迟到或重复事件，禁止仅用版本号数值做简单比较。
- **初始快照与增量一致性**：Informer 首次 List 作为基线、Watch 增量事件再衔接；需明确 Java 侧如何合并初始快照与事件流（或读取 Go 同步接口作为过渡回退）。
- **事件范围**：初始只监听当前已使用的资源（Node、Pod、Deployment、ReplicaSet、Event 视需求）；不要一次性扩大监听到未使用资源。
- **安全**：未来 Kafka 需配置认证（TLS/SASL）、ACL、网络隔离；Java Consumer 不因订阅事件而绕过用户认证/审计。细节在后续 Kafka ADR/阶段确认。

## 7. 过渡期与兼容性

- 同步 HTTP 读接口保留：现有前端页面与监控页面继续通过 Java `/api/v1` 访问，Java 通过 `CollectorClient` 同步调用 Go 快照接口；在 Kafka 消费链路稳定前不得移除同步读接口。
- 双路径一致性：未来 Kafka 资源事件写入 Java 持久化状态后，同步读接口与事件驱动状态可能短时不一致；需要定义以哪个为准（建议 K8s 对象状态以事件流最终一致为准，过渡期保留同步接口回退并在响应中标注数据来源/时间）。
- 安全前置：在引入 Kafka、Informer 之前先完成 ADR-002 的认证授权与服务间认证基线；避免在认证缺失时扩大事件流和内部接口攻击面。
- 本阶段未修改任何现有 REST API 契约、Go 写操作、数据库 Schema、Kubernetes RBAC 或业务代码。

## 8. 后果与风险

**正面影响**：

- 明确 Kafka 仅承载 Kubernetes 资源事件，避免将高频 Prometheus 样本灌入 Kafka 造成成本、延迟和职责混乱。
- Java 保持唯一对外 API 与业务/权限/审计中心；Go 专注 Kubernetes 访问与事件生产。
- 保留同步读接口与现有 Deployment 写语义，降低迁移风险并支持分阶段演进。

**风险与待解问题**：

- Go Collector 同时承担同步读、Deployment 写与未来事件生产，职责较重；需通过认证、命名空间护栏与 RBAC 隔离控制风险。
- Kafka 引入后带来消息重复、乱序、积压、Schema 演进与 DLQ 运维复杂度，需在后续阶段单独设计与压测。
- 当前没有 KubePilot 自身的容器镜像、Kubernetes Deployment/Service/NetworkPolicy 或 Helm chart（`docs/architecture.md:107`）；服务间 mTLS/NetworkPolicy 只能在未来部署形态确定后落地。
- 多集群能力当前缺失（`collector/internal/k8s/service.go:28-66` 单 Provider 单 kubeconfig/context）；若 Kafka 消息需要 `cluster_id`，需同步规划多集群模型（`docs/phase-3.0.3.2-architecture-audit-report.md` P2-7）。

## 9. 待确认事项（后续阶段）

1. 初始 Informer 监听资源范围（是否包含 Event；是否只监听 `kubepilot` 命名空间或全集群）。
2. 多集群模型与 `cluster_id` 定义（当前单 context）。
3. Kafka 部署形态（本地 Compose、集群内自建或托管服务）与 Topic 命名/分区数。
4. 消息格式（JSON Schema/Avro/Protobuf）与 Schema Registry 需求；当前无任何 Schema 文件。
5. Go 现有 Deployment 写操作的最终归属：继续保留在 Go（推荐短期），或未来迁移到 Java/独立写服务（需单独评估）。
6. 过渡期读接口与事件流一致性的验收方式。

## 10. 合规性声明

- 本 ADR 与用户确认的架构选择 A 完全一致：Go Informer → Go Collector 标准化资源事件 → Kafka → Java Consumer 业务处理；Prometheus 负责 CPU/Memory 时序指标；不将高频 CPU/Memory 样本默认写入 Kafka。
- 本阶段未引入 Kafka 依赖、未创建 Topic、未实现 Go Informer、未实现 Producer/Consumer、未修改现有 REST API 契约、未删除或重构 Go Deployment 写操作、未修改数据库 Schema 或 Kubernetes RBAC。
