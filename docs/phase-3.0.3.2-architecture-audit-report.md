# KubePilot AI Phase 3.0.3.2 架构盘点与接口契约审查报告

- 审查日期：2026-12-29
- 审查分支：`refactor/go-collector-java-server`
- 当前提交：`8bdc928 Refactor backend into Go collector and Java Spring Boot server`
- 审查方式：仅只读查看源代码、配置、部署文件与文档；仅执行了不修改业务代码的测试命令
- 重要前提：**本报告以工作区实际代码为准。实际代码中没有 Kafka、没有任何 Kafka 依赖、配置、Topic、Producer、Consumer 或消息 Schema。真实调用关系是 Vue → Java → 同步 HTTP → Go → Kubernetes，Java 另外直接查询 Prometheus、访问 PostgreSQL/Redis。**

---

## 0. 审查前工作区状态（保护记录）

审查开始前命令输出：

- `pwd`：`/c/Users/61002/Source/repo/KubePilot`
- `git branch --show-current`：`refactor/go-collector-java-server`
- `git log -5 --oneline`：
  - `8bdc928 Refactor backend into Go collector and Java Spring Boot server`
  - `602f0dd Add monitoring integration and views`
  - `32d0aea Add workload tracking view and APIs`
  - `954cb57 Add scheduling controls and idempotent deployments`
  - `582cf3c Add deployment operations and audit logging`
- `git status --short`：已有 **63 项**未提交变更（53 项 `D` 删除、10 项 `M` 修改，0 项未跟踪文件），主要包括：
  - `backend/`（旧 Python 代码）、`tests/`（旧 pytest 测试）、`pyproject.toml` 在工作区被删除（未提交）
  - `.gitignore`、`README.md`、`docs/architecture.md`、`docs/development.md` 等 10 个文件被修改
  - 被修改的 Java 文件仅是注释去掉 “Python” 字样（`AuditService.java`、`WorkloadTrackingService.java` 及对应测试/Go 测试注释）

上述已有变更在本次审查中**全部原样保留**，未执行任何 `git reset`、`git clean`、`git checkout`、删除文件、格式化或业务代码修改。

审查过程中的验证命令结果：

- `cd server && mvn -o -q test`：退出码 0，surefire 报告 7 个测试类共 **51 个测试，0 failures / 0 errors / 0 skipped**
- Go 测试：当前终端环境 `go: command not found`，未执行 Go 测试（仓库存在 `collector/internal/server/*_test.go` 测试文件）
- 前端构建：`frontend/node_modules` 不存在，未执行 `npm run build`/类型检查（`package.json` 本身也没有 test 脚本）
- 未对真实 Kubernetes 集群、Prometheus、PostgreSQL、Redis 做运行时连通性验证（本阶段只做静态与代码审查）

---

## A. 当前真实架构图

```mermaid
flowchart LR
    subgraph Browser["浏览器"]
        Vue["Vue 3 + TypeScript + Vite (:5173)"]
    end

    subgraph Java["Java Spring Boot 业务服务 server/ (:8000, /api/v1)"]
        Ctrl["Controller 层"]
        Svc["DeploymentService / AuditService / MonitoringService / WorkloadTrackingService"]
        CC["CollectorClient (java.net.http, 同步 HTTP)"]
        PC["PrometheusClient (java.net.http)"]
    end

    subgraph Go["Go 采集服务 collector/ (:8001, /internal/v1)"]
        GSrv["internal/server HTTP Handler"]
        KSvc["internal/k8s Service (client-go v0.31.4)"]
        Prov["Provider (单 kubeconfig/context 缓存)"]
    end

    K8s[("Kubernetes API Server")]
    PG[("PostgreSQL 16: operation_audits 表")]
    Redis[("Redis 7: 仅 health/ready PING")]
    Prom[("Prometheus (monitoring ns, kube-prometheus-stack 管理)")]
    KSM["kube-state-metrics 2.16.0"]
    Kubelet["kubelet / cAdvisor (/metrics/cadvisor)"]

    Kafka[["Kafka：实际不存在<br/>无依赖 / 无配置 / 无 Topic / 无 Producer / 无 Consumer"]]

    Vue -->|"同源 /api/v1（Vite 代理到 :8000）"| Ctrl
    Ctrl --> Svc
    Svc --> CC
    CC -->|"内部 REST 同步调用 /internal/v1/*, 裸 JSON"| GSrv
    GSrv --> Prov
    Prov --> KSvc
    KSvc -->|"client-go 一次性 LIST/GET/CREATE/PATCH/DELETE<br/>无 Watch / 无 Informer / 无缓存"| K8s
    Svc -->|"JdbcTemplate / HikariCP"| PG
    Ctrl -->|"health/ready: RedisConnection.ping()"| Redis
    Svc --> PC
    PC -->|"HTTP /api/v1/query & /api/v1/query_range"| Prom
    Kubelet -->|"scrape_configs: job kubelet-cadvisor*"| Prom
    KSM -->|"ServiceMonitor scrape"| Prom
    Kafka -.->|"未接入"| Ctrl
```

真实职责边界简述：

- **Vue 前端**：只访问同源 `/api/v1`（开发期由 Vite 代理到 Java `:8000`），不直连 Go、Kubernetes 或 Prometheus。
- **Java 业务服务**：唯一对外 API 层；负责参数校验、统一响应封装、Deployment 写命名空间限制、PostgreSQL 审计/幂等、Redis/DB 就绪检查、Prometheus 查询与聚合、负载跟踪诊断、调用 Go 采集服务。
- **Go 采集服务**：内部 HTTP 服务，通过 client-go 同步读取 Kubernetes 对象并执行 Deployment 写操作（含 `resource_version` 乐观锁与 Strategic Merge Patch）；**不查询 Prometheus、不连接 PostgreSQL/Redis、不产生任何 Kafka 消息**。
- **Kafka**：代码、依赖、Compose、Helm/K8s 配置中均不存在。原 Phase 1 文档 `target.md:533` 甚至将 “Kafka、复杂消息队列” 列为第一阶段明确禁止事项。
- **Prometheus**：由运维通过 Helm release `kube-prometheus-stack` 部署在 `monitoring` namespace（配置与步骤在 `deploy/monitoring/` 和 `docs/development.md`），**由 Java 的 `PrometheusClient`/`MonitoringService` 负责查询**，Go 不参与监控查询。
- **PostgreSQL / Redis**：PostgreSQL 只存 `operation_audits` 单表；Redis 只被 `HealthController` 用于 `PING` 就绪检查，无缓存/分布式锁/消息状态用途。

---

## 第一部分：项目结构盘点

### 1.1 实际目录树（排除 `.git`、`frontend/node_modules`、`server/target`、截图目录）

```text
KubePilot/
├── .env.example
├── .gitignore
├── README.md
├── target.md                                  # 旧 Phase 1 任务规格（Python/FastAPI 时代）
├── collector/                                 # Go 采集服务
│   ├── go.mod / go.sum
│   ├── cmd/collector/main.go                  # 入口
│   └── internal/
│       ├── config/config.go                   # 环境变量/.env
│       ├── k8s/                               # client-go 封装
│       │   ├── service.go / types.go / errors.go / convert.go
│       │   ├── nodes.go / pods.go / deployments.go
│       │   ├── scheduling.go / tracking.go
│       └── server/
│           ├── server.go                      # HTTP 路由与错误映射
│           └── server_test.go / deployments_test.go / tracking_test.go / testhelpers_test.go
├── server/                                    # Java Spring Boot 业务服务
│   ├── pom.xml
│   └── src/
│       ├── main/java/com/kubepilot/server/
│       │   ├── ServerApplication.java
│       │   ├── api/ApiResponse.java
│       │   ├── client/CollectorClient.java
│       │   ├── config/AppConfig.java / AppProperties.java / DotenvEnvironmentPostProcessor.java
│       │   ├── controller/HealthController.java / KubernetesController.java
│       │   │            DeploymentController.java / AuditController.java / MonitoringController.java
│       │   ├── error/GlobalExceptionHandler.java 及 5 个异常类
│       │   ├── integration/PrometheusClient.java
│       │   ├── service/DeploymentService.java / AuditService.java
│       │   │          WorkloadTrackingService.java / MonitoringService.java
│       │   └── validation/DeploymentValidator.java / QuantityParser.java
│       └── main/resources/application.yml / schema.sql / META-INF/spring.factories
│       └── test/java/...（7 个测试类）
├── frontend/                                  # Vue 3 + Vite 控制台
│   ├── package.json / package-lock.json / vite.config.ts / tsconfig*.json / index.html
│   └── src/
│       ├── api/http.ts / kubernetes.ts / operations.ts / monitoring.ts
│       ├── types/api.ts / monitoring.ts
│       ├── router/index.ts
│       ├── stores/cluster.ts
│       ├── layouts/AppLayout.vue
│       ├── components/StatusPill.vue / ResourceChart.vue
│       │            monitoring/MetricCard.vue / MetricChart.vue / TimeRangeSelector.vue
│       └── views/（总览、节点、Pods、部署管理、审计、跟踪诊断 + monitoring/ 7 个监控页面）
├── deploy/
│   ├── docker-compose.yml                     # 只有 postgres、redis
│   ├── kind/cluster.yaml
│   ├── monitoring/
│   │   ├── kube-prometheus-stack-values.yaml
│   │   ├── cadvisor-scrape.yaml
│   │   └── rbac.yaml
│   └── rbac/kubepilot-api.yaml
├── scripts/
│   ├── configure-kubepilot-credentials.sh
│   ├── kind-create.sh
│   └── kind-delete.sh
├── docs/
│   ├── architecture.md / development.md       # 已更新为 Go+Java 架构
│   └── phase-1-delivery-report.md / phase-1-fix-report.md
│       phase-2.1-delivery-report.md / phase-2.2-delivery-report.md   # Python 时代历史报告
└── phase-3.0.3.1-screenshots/                 # 历史截图（非代码）
```

> 工作区已不存在 `backend/`、`tests/`、`pyproject.toml`（但它们仍存在于 git 提交 `8bdc928` 之前的 HEAD 中，见 G 节）。

### 1.2 各服务盘点表

| 服务 | 语言/版本 | 框架/主要依赖 | 入口文件 | 配置文件 | 主要业务模块 | 启动方式 | 部署方式 | 当前实现状态 |
|---|---|---|---|---|---|---|---|---|
| Go Collector | Go 1.23（`collector/go.mod:3`） | `k8s.io/client-go v0.31.4`、`k8s.io/api`、`k8s.io/apimachinery`；无 Kafka/消息队列依赖 | `collector/cmd/collector/main.go` | 环境变量 + `.env`（`collector/internal/config/config.go`） | `internal/k8s`（Node/Pod/Deployment/Tracking/Scheduling）、`internal/server`（`/internal/v1` 与 `/healthz`）、`internal/config` | `go run ./cmd/collector` 或编译二进制（无 Dockerfile） | 本地进程；默认 `0.0.0.0:8001`；无 K8s Deployment/Helm | **已实现**：同步采集/读写 Deployment；**未实现**：Watch/Informer/缓存/Kafka/多集群 |
| Java Backend | Java 21（`pom.xml:21`） | Spring Boot 3.3.5（parent）、spring-boot-starter-web、spring-boot-starter-jdbc、spring-boot-starter-data-redis、PostgreSQL 驱动；测试 H2；无 Spring Kafka、无 Spring Security、无 JPA/MyBatis | `server/src/main/java/com/kubepilot/server/ServerApplication.java` | `application.yml` + `.env`/环境变量（`DotenvEnvironmentPostProcessor`） | Controller 5 个、Service 4 个、CollectorClient、PrometheusClient、DeploymentValidator、GlobalExceptionHandler、AuditService | `mvn spring-boot:run` 或 `java -jar` | 本地进程；默认 `0.0.0.0:8000`；无 Dockerfile/K8s 清单/Helm | **已实现**：REST API、审计幂等、Prometheus 聚合、Tracking 诊断；**未实现**：Kafka Consumer、资源状态持久化、认证授权 |
| Kafka | — | — | — | — | — | — | — | **不存在**：无依赖、无服务配置、无 Topic/Producer/Consumer/Schema |
| Prometheus | Prometheus v3.5.0（Helm values 固定版本，文档说明） | kube-prometheus-stack chart `75.15.1`、Prometheus Operator `v0.83.0`、kube-state-metrics `2.16.0`、Bitnami legacy 镜像 | 非本项目代码，Helm release | `deploy/monitoring/kube-prometheus-stack-values.yaml`、`cadvisor-scrape.yaml`、`rbac.yaml` | 抓取 kubelet/cAdvisor 与 kube-state-metrics；被 Java 查询 | 按 `docs/development.md` 手工 `helm upgrade --install` | `monitoring` namespace，ClusterIP，10Gi PVC，7d retention | **仅有配置/部署脚本/文档**：仓库内无运行态证据；实际是否仍在运行需 `kubectl -n monitoring get pods` 确认（本阶段未连接集群） |
| PostgreSQL / Redis | postgres:16-alpine / redis:7-alpine | Docker Compose 依赖 | — | `deploy/docker-compose.yml` | PostgreSQL 仅 `operation_audits`；Redis 仅就绪检查 | `docker compose --env-file .env -f deploy/docker-compose.yml up -d` | Compose 单机 | **已实现**为依赖；**无**资源状态表/缓存逻辑 |
| Vue Frontend | Vue 3.5 + TypeScript 5.7 | Vite 6、Vue Router 4、Pinia 2、Element Plus 2.9、ECharts 5 + vue-echarts、Axios 1.7 | `frontend/src/main.ts` | `vite.config.ts`（`/api` 代理到 `http://localhost:8000`） | 10 条路由、4 个 API 模块、1 个 Pinia store、7 个监控页面 + 5 个业务页面 | `npm ci && npm run dev` / `npm run build` | 仅静态前端；无部署配置 | **已实现**：页面与 API 封装；**未实现**：登录认证、路由守卫 |

### 1.3 实现状态分类说明

- **已实现（有代码与可调用路径）**：Java REST API、Deployment 写幂等审计、Go client-go 同步采集/写 Deployment、Prometheus 六类指标查询聚合、Vue 监控页面。
- **仅有配置/部署说明**：Prometheus/KSM 的 Helm values、cAdvisor 抓取配置与 RBAC；需手工创建 CA Secret 并执行 Helm；仓库无法证明当前集群中是否仍运行。
- **只有接口定义/文档**：无。Go 内部接口、Java 对外接口都有实际实现。
- **只有文档设计**：无独立于代码的 Kafka 设计文件；`target.md` 是 Phase 1 历史规格，且明确禁止 Kafka。
- **尚未实现**：Kafka 全部链路、Go Watch/Informer/事件流、资源状态持久化、认证授权、应用容器化/K8s 部署清单/Helm chart。

---

## 第二部分：Go Collector 审查

### 2.1 Kubernetes Client

| 检查项 | 实际实现 | 证据 |
|---|---|---|
| 是否使用 client-go | 是，`k8s.io/client-go v0.31.4`（`kubernetes.NewForConfig` + `discovery.NewDiscoveryClientForConfig`） | `collector/go.mod:5-9`；`collector/internal/k8s/service.go:68-102` |
| 配置加载方式 | 若 `KUBECONFIG` 或 `K8S_CONTEXT` 任一非空 → kubeconfig/context；否则先 `rest.InClusterConfig()`，失败后回退 `clientcmd` 默认 kubeconfig（`~/.kube/config`） | `service.go:68-102`、`config.go:16-24` |
| kubeconfig / InClusterConfig | 两者都支持；kubeconfig 优先（只要设置了路径或 context）；in-cluster 优先于用户默认 kubeconfig | `service.go:75-91` |
| API 超时 | **未显式设置** `rest.Config.Timeout`、`TimeoutSeconds` 或请求级 `context.WithTimeout`；仅依赖调用方 HTTP 请求的 `r.Context()`（Java 侧有 30s 读超时） | `service.go` 全文无超时配置；`server.go:76` 等使用 `r.Context()`；`CollectorClient.java:34` |
| 连接失败处理 | 初始化失败返回 503 `kubernetes_unavailable`；单次 K8s API 错误按 `APIStatus` 状态码原样返回 JSON 错误（默认 502 `kubernetes_error`，`outcome_unknown=true` 当 5xx）；**无重试、无退避、无熔断** | `server.go:157-207` |
| RBAC 权限范围 | 仓库 `deploy/rbac/kubepilot-api.yaml`：ClusterRole 对 nodes/pods/events 和 apps/deployments、replicasets `get/list/watch`，`/version` get；仅 `kubepilot` namespace 的 Role 提供 deployments `create/patch/update/delete`。注意：这是部署脚本应用的配置，Go 代码本身不限制 namespace（写路径由 Java 校验与 K8s RBAC 共同约束） | `deploy/rbac/kubepilot-api.yaml:23-80`；`DeploymentService.java:169-173` |
| 多集群支持 | **未实现**。`Provider` 持有一个 `kubeconfig`/`context` 与一个缓存 `*Service`；只有 kubeconfig 文件 mtime/size 或 context 变化才重建客户端，无法按集群参数路由 | `service.go:28-55` |

### 2.2 资源采集能力

所有采集均为 **按 HTTP 请求触发的实时 List/Get 快照**。代码中没有 Informer、Reflector、SharedInformerFactory、Watch、WorkQueue、Lister、Indexer、controller-runtime 或本地缓存。

| 资源 | 采集方式 | List/Watch | 周期全量同步 | 增量更新 | 删除事件 | 资源状态缓存 | 数据标准化 | 证据 |
|---|---|---|---|---|---|---|---|---|
| Cluster | 非真实 K8s “Cluster” 对象：`CoreV1().Nodes().List()` 统计节点数/Ready 数 + `Discovery.ServerVersion()` 取版本 + Provider 当前 context | 仅 List（无 Watch） | 无 | 无 | 无 | 无（每次请求重算） | 组装 `ClusterInfo` DTO | `k8s/nodes.go:10-43` |
| Node | `CoreV1().Nodes().List()` / `.Get(name)`；另有 `GetNodeSnapshot`、`GetOverviewSnapshot`（列所有 Node+Pod）、`GetNodeTaints` | 仅 List/Get | 无 | 无 | 无 | 无 | `nodeToInfo` / `nodeToSnapshot` / `nodeToCandidate`；Quantity 转字符串 | `nodes.go:45-115`；`convert.go:72-137` |
| Namespace | **未采集**（无 namespace 列表/详情接口） | 无 | 无 | 无 | 无 | 无 | 无 | 全仓库无 `Namespaces()` 调用 |
| Pod | `CoreV1().Pods(ns).List`（支持 namespace、`spec.nodeName`、`status.phase` FieldSelector、limit/continue），或 `.Pods(ns).Get(name)` 取资源快照；Tracking 中按 label selector List | 仅 List/Get | 无 | 无 | 无 | 无 | `PodInfo`（name/namespace/node_name/phase/pod_ip/created_at/containers[name,image,state,restart_count,ready]）；`PodResourceSnapshot`（requests/limits/phase/restart_count）；容器 requests/limits 按名字排序 | `pods.go:21-88,90-99,101-126` |
| Deployment | `AppsV1().Deployments(ns).List`（支持 namespace、name FieldSelector、label selector）/ `.Get`；Tracking 中 `.Get` + ReplicaSets List | 仅 List/Get | 无 | 无 | 无 | 无 | `DeploymentSummary` 列表 DTO、`DeploymentInfo` 详情 DTO（含 metadata/resource_version/spec/status/pod_template/scheduling 等） | `deployments.go:21-52,45-52`；`convert.go:177-244` |
| ReplicaSet | 仅在 `GetTrackingSnapshot` 中 `ReplicaSets(namespace).List()`，按 controller owner UID 过滤为当前 Deployment 的 RS | 仅 List | 无 | 无 | 无 | 无 | `TrackingReplicaSet` | `tracking.go:52-82,116-146` |
| Events | 仅在 `GetTrackingSnapshot` 中，针对每个 RS 的每个 Pod 执行 `Events(namespace).List(FieldSelector: involvedObject.uid=<podUID>, Limit: 200)`，再客户端过滤并排序，最多返回 100 条 | 仅 List（每 Pod 一次） | 无 | 无 | 无（事件不作为独立资源采集） | 无 | `TrackingEvent`（reason/type/message/uid/first/last_timestamp/count/source） | `tracking.go:169-190,299-356` |
| 其他资源 | 无。未采集 Service、Endpoints、Ingress、ConfigMap/Secret、PVC/PV、HPA、StatefulSet、DaemonSet、Job/CronJob、CRD、Metrics API | — | — | — | — | — | — | `internal/k8s` 全部文件 |

补充：
- Go 还执行 **Deployment 写操作**：`CreateDeployment`、`PatchDeployment`（先 `Get` 比对 `resource_version` 字符串相等，再带 `metadata.resourceVersion` 发 StrategicMergePatch）、`DeleteDeployment`；这超出“只采集”，但与当前 README 声明的职责一致（`deployments.go:54-202`）。
- 数据标准化：时间统一 `RFC3339Nano` UTC 字符串；Quantity 用 K8s `Quantity.String()`；nil 字段输出 JSON `null`；切片初始化为空数组避免 `null`（多数场景）。
- 所有列表/快照接口在 Go 侧没有 `resourceVersion` 返回（仅 Deployment 详情有 `resource_version`）。

### 2.3 Watch 可靠性逐项结论

| 检查项 | 结论 | 说明/证据 |
|---|---|---|
| resourceVersion 保存与恢复 | **未实现** | 无任何 `ResourceVersion` 保存逻辑；`ListOptions` 未设置 `ResourceVersion`（`nodes.go:11,46,88,92`、`pods.go:33-37`、`deployments.go:22`、`tracking.go:57,61,94,172`） |
| Watch 断线重连 | **未实现** | 无 `Watch()` 调用、无 Informer/Reflector |
| HTTP 410 Gone 处理 | **未实现** | 无 Watch；仅普通 HTTP 请求透传 K8s 状态码 |
| Expired ResourceVersion 处理 | **未实现**（Watch 场景）；写操作场景仅做 `rv != current.ResourceVersion` 的字符串精确相等校验，过旧返回 409（`deployments.go:134-140`） |
| 断线后的重新 List | **未实现**（无长连接、无断线概念；每次请求都是实时 List） |
| 重复事件处理 | **未实现** | 无事件流、无去重键/幂等处理 |
| Deleted 事件处理 | **未实现** | 无事件监听；删除只能通过下一次主动 List/Get 反映 |
| Watch 超时与重试 | **未实现** | 无 Watch、无重试机制 |
| 初始快照与后续事件一致性 | **未实现** | 无初始快照 + 增量事件的组合；Overview 为两次独立 List（先 Nodes 后 Pods，非原子快照，`nodes.go:87-114`） |
| 多集群和多 Namespace 隔离 | **未实现**：单 Provider 单集群；Namespace 仅作为查询参数/路径参数透传，无 per-namespace 缓存或监听隔离 | `service.go:28-55`；`pods.go:43-47`、`deployments.go:30-34` |

关于 `resourceVersion`：代码只在 `PatchDeployment` 中用 `rv != current.ResourceVersion` 做字符串相等比较（`deployments.go:138`），没有把它当整数解析或比较；这一点符合“不得简单当作整数”的要求，但该机制只覆盖单对象写冲突，不构成 Watch 可靠性能力。

### 2.4 Go 到 Kafka 的数据发布

**结论：完全不存在。** 证据：

- `collector/go.mod:5-9` 仅依赖 `k8s.io/api`、`k8s.io/apimachinery`、`k8s.io/client-go`；无 sarama、confluent-kafka-go、franz-go、segmentio/kafka-go 等任何 Kafka 客户端。
- 全仓库对 `kafka|Kafka|sarama|franz-go|confluent` 的搜索只在 `target.md:533` 命中一次（内容为第一阶段“不要实现 Kafka”）。
- 无 Kafka broker 地址、Topic、Producer 配置项（`collector/internal/config/config.go` 只有 Host/Port/Kubeconfig/K8SContext）。

因此以下项目均标记为 **未实现/不适用**：Producer 实现、序列化方式、消息 Key、Topic 配置、Partition 策略、发送确认、发送失败重试、批量发送、压缩、消息发布时间、资源版本/事件 ID。

**真实的数据发布调用链**（同步 HTTP 请求/响应，不是消息发布）：

```text
Kubernetes 资源变化
  └─(无后台监听，仅在客户端请求到达时)
Vue → Vite /api → Java Controller
  └─ Java Service (DeploymentService / MonitoringService / WorkloadTrackingService)
       └─ CollectorClient.get/post/patch/delete (java.net.http.HttpClient, HTTP/1.1, 超时: connect 5s / read 30s)
            └─ Go internal/server.Handler  (/internal/v1/*, /healthz)
                 └─ k8s.Service → client-go → Kubernetes API Server (一次 LIST/GET/POST/PATCH/DELETE)
                      └─ 响应裸 JSON 同步返回 Java → ApiResponse 包装 → Vue
```

Go 内部接口清单（`collector/internal/server/server.go:74-155`）：

| Method | 内部路径 | 作用 |
|---|---|---|
| GET | `/healthz`、`/internal/v1/healthz` | 存活检查（不检查 K8s） |
| GET | `/internal/v1/cluster` | 集群摘要（节点计数 + ServerVersion） |
| GET | `/internal/v1/cluster/overview-snapshot` | 全量 Node 快照 + 全部 Pod 计数（Running/Pending） |
| GET | `/internal/v1/nodes` | 节点列表 |
| GET | `/internal/v1/nodes/{name}/taints` | 节点污点 |
| GET | `/internal/v1/nodes/{name}/snapshot` | 单节点快照（容量/可分配/taints/conditions） |
| GET | `/internal/v1/pods` | Pod 列表（namespace/node_name/phase/limit/continue_token） |
| GET | `/internal/v1/pods/{namespace}/{name}/snapshot` | 单 Pod 资源快照（requests/limits/phase/restart_count） |
| GET | `/internal/v1/deployments` | Deployment 列表 |
| POST | `/internal/v1/deployments` | 创建 Deployment |
| GET | `/internal/v1/deployments/{namespace}/{name}` | Deployment 详情 |
| PATCH | `/internal/v1/deployments/{namespace}/{name}` | 乐观锁 Patch |
| DELETE | `/internal/v1/deployments/{namespace}/{name}` | 删除 Deployment |
| GET | `/internal/v1/deployments/{namespace}/{name}/tracking-snapshot` | Deployment/RS/Pod/Node/Event 跟踪快照 |

内部错误响应统一为裸 JSON `{"code": "...", "status_code": 4xx/5xx, "outcome_unknown": bool}`（`server.go:201-207`）。

---

## 第三部分：Kafka 架构审查

### 3.1 真实 Topic 清单

| Topic | Producer | Consumer Group | 消息类型 | 实际状态 |
|---|---|---|---|---|
| （无） | （无） | （无） | （无） | **Kafka 不存在** |

证据汇总：
- `deploy/docker-compose.yml:1-27` 只定义 `postgres`、`redis` 两个 service。
- `server/pom.xml:24-52` 无 `spring-kafka`、`kafka-clients`。
- `collector/go.mod:5-9` 无任何 Kafka 客户端。
- `server/src/main/resources/application.yml` 无 Kafka 配置。
- `deploy/kind/cluster.yaml`、`deploy/monitoring/*`、`scripts/*` 无 Kafka 部署。
- 仓库无 `.proto`、无 Avro/JSON Schema/Registry 文件。

### 3.2 Producer 检查

| 检查项 | 结论 |
|---|---|
| 发送确认 | 未实现（无 Producer） |
| 发送失败处理 | 未实现 |
| 重试配置 | 未实现 |
| 消息超时 | 未实现 |
| 幂等 Producer | 未实现 |
| 批量发送 | 未实现 |
| 消息丢失风险 | 无 Kafka 消息可丢；真实风险是同步 HTTP：Go/Java 任一方超时或不可用则请求失败；Java 写 Deployment 可能处于 `UNKNOWN` 状态（见 `DeploymentService.java:111-165`，需人工核验） |

### 3.3 Consumer 检查

| 检查项 | 结论 |
|---|---|
| Consumer Group | 无 |
| 分区分配策略 | 无 |
| Offset 提交方式 | 无 |
| 自动/手动提交 | 无 |
| 业务成功与 Offset 关系 | 无 |
| 消费失败重试 | 无 |
| 死信队列 | 无 |
| 重复消费处理 | 无 Kafka 重复消费；幂等仅存在于同步写路径：`operation_audits.request_id` 唯一约束 + SHA-256 请求指纹（`AuditService.java:65-102`、`schema.sql:18`） |
| 消费积压监控 | 无（无 consumer lag、无消息指标） |

### 3.4 消息可靠性重点问题

1. **Go 发布成功、Java 未消费时如何处理**：不适用——不存在“发布/消费”。真实同步链路中，Go 写 K8s 成功但响应在网络上丢失时，Java 将审计留为 `UNKNOWN` 或返回 502，不自动重放；同一 `Idempotency-Key` 重试只返回 409（`DeploymentService.java:111-166`、`AuditService.java:65-125`）。
2. **Java 处理成功、Offset 提交失败**：不适用——无 Kafka Offset；Java 写 K8s 成功后若审计 `finish` 数据库更新失败，返回 503 并提示人工核验，记录可能停留在 `PENDING`（`DeploymentService.java:161-165`）。
3. **Java 消费失败是否阻塞整个分区**：不适用——无分区/消费者；HTTP 请求彼此独立，Tomcat 线程池处理，单个失败不影响其他请求。
4. **是否可能重复消费**：无 Kafka；同步读请求天然无状态；写请求通过审计表唯一键与指纹防止重复执行（同 key 同指纹且 SUCCESS 返回缓存结果，同 key 不同指纹 409，PENDING/FAILED/UNKNOWN 409）。
5. **消息乱序导致资源状态回退**：无消息流；但 `PatchDeployment` 的 `Get → 比对 RV → Patch` 之间若并发更新，API Server 的 resourceVersion 校验会拒绝过期 Patch（409），不会静默回退（`deployments.go:134-140,196`）。
6. **消息 Schema 版本管理**：无。
7. **新旧版本兼容**：无。

### 3.5 消息数据契约

**不存在消息实体。** 逐项核对（全部“缺失/无定义”，因为无 Kafka 消息模型）：

| 参考字段 | 实际情况 |
|---|---|
| message_id | 无（写操作的幂等键来自 HTTP 头 `Idempotency-Key`，存于 `operation_audits.request_id`） |
| cluster_id | 无（Go Provider 只有单一 context；`ClusterInfo.current_context` 仅用于展示） |
| resource_type | 无消息字段；审计表有 `resource_type` 固定为 `deployment`（`AuditService.java:31`） |
| namespace | 无消息字段；审计表、HTTP DTO 有 namespace |
| resource_name | 无消息字段；审计表、HTTP DTO 有 name |
| resource_version | 无消息字段；Deployment 详情 DTO/ Patch 请求有 `resource_version`（`types.go:211`、`deployments.go:125-140`） |
| event_type | 无（无事件类型枚举；审计表 `action` 值仅为 CREATE/UPDATE/DELETE） |
| event_time | 无（DTO 有 created_at 等时间字段） |
| publish_time | 无 |
| schema_version | 无 |

- 无 Protobuf、`.proto` 文件及版本管理。
- 同步 HTTP JSON 使用 Jackson `SNAKE_CASE`，Go 用 struct tag `json:"snake_case"`；Java 对 Go 响应直接以 `JsonNode` 透传或转自定义 Map，没有显式接口版本号（路径固定 `/internal/v1` 只能算 URL 版本）。字段兼容性依赖两边 DTO 字段名手工对齐（现有测试覆盖了主要路径）。

---

## 第四部分：Java Backend 审查

### 4.1 技术栈

| 项 | 实际 |
|---|---|
| Java 版本 | 21（`server/pom.xml:21`；本机 JDK 21.0.12） |
| Spring Boot | 3.3.5（`pom.xml:8-12`） |
| Spring Kafka | **无依赖** |
| ORM / MyBatis | **均无**；使用 `spring-boot-starter-jdbc` 的 `JdbcTemplate` + 手写 SQL（`AuditService.java`、`HealthController` 经 `AuditService.checkDatabase`） |
| PostgreSQL | `org.postgresql:postgresql` runtime；`AppConfig` 用 HikariCP 手工建 DataSource（最大连接 10），兼容 `postgresql+psycopg://`、`postgresql://`、`jdbc:postgresql://` 前缀及 URL 内嵌凭据 |
| Redis | `spring-boot-starter-data-redis`，仅 `HealthController` 中 `RedisConnection.ping()`；无 `RedisTemplate` 业务读写 |
| 其他 | Jackson（SNAKE_CASE、日期非时间戳）、java.net.http（CollectorClient、PrometheusClient）、`META-INF/spring.factories` 注册 `.env` 加载器；测试：JUnit 5、Mockito、MockMvc、H2 |

### 4.2 Kafka Consumer（真实处理链路）

**不存在。** 没有 `@KafkaListener`、`KafkaTemplate`、`ConsumerFactory`、`ErrorHandler`、死信主题、`ConcurrentKafkaListenerContainerFactory` 等任何 Kafka 代码。真实请求处理链路如下：

```text
HTTP 请求
  → Spring DispatcherServlet
  → Controller（参数校验/长度/枚举）
  → Service：
      读路径：DeploymentService.read → CollectorClient → Go → K8s → JsonNode 直接返回
              WorkloadTrackingService.getTracking → CollectorClient → Go tracking-snapshot → Java 诊断/重组
              MonitoringService → CollectorClient 快照 + PrometheusClient 查询 → Java 聚合
      写路径：DeploymentService.idempotentWrite
              1) DeploymentValidator.validateCreate/validateUpdate（参数、资源量、调度约束）
              2) writeNamespaceCheck（必须等于 WORKLOAD_NAMESPACE，否则 403）
              3) AuditService.acquire：INSERT operation_audits(PENDING, request_id, fingerprint)，unique 约束抢占
              4) CollectorClient POST/PATCH/DELETE → Go → K8s
              5) AuditService.finish：UPDATE 状态 SUCCESS/FAILED/UNKNOWN + result_data/error_*
              （失败按异常类型映射；不自动重试/不自动回放）
  → GlobalExceptionHandler 统一映射为 {code,message,data,error} 信封与 HTTP 状态码
```

对应检查项：

- Consumer 注册方式：无（HTTP Controller 而非 Kafka Listener）。
- 消息反序列化：无 Kafka 消息反序列化；HTTP JSON 由 Jackson 解析，Go 响应通过 `ObjectMapper.readTree` 为 `JsonNode`。
- 参数校验：`DeploymentValidator` 校验创建/更新字段与调度约束；Controller 校验 `limit` 1..500、`page_size` 1..500、`Idempotency-Key` 1..128、路径/查询长度、`step` 30..3600、日期格式；`MonitoringService` 校验指标名/时间范围/过滤组合。
- 业务处理：Deployment CRUD 编排、Tracking 诊断、Monitoring 聚合。
- 数据持久化：仅审计表（见 4.3）。
- Offset 提交：无。
- 失败处理：`GlobalExceptionHandler`（422/404/405/409/502/503/500 等）；写路径区分 `FAILED` 与 `UNKNOWN`。
- 幂等性：仅 Deployment 写接口，依赖 `Idempotency-Key` + `operation_audits.request_id` 唯一约束 + SHA-256 规范化请求指纹；不覆盖读接口（读天然幂等）。
- 事务边界：无 `@Transactional`；`AuditService.acquire`/`finish` 各自为单条 JDBC 语句自动提交；Kubernetes 与 PostgreSQL 无分布式事务，文档明确为“不是严格 exactly-once”。

### 4.3 数据持久化

PostgreSQL 实际表（`server/src/main/resources/schema.sql:1-19`，`application.yml:10-12` 设置 `spring.sql.init.mode: never`，需手工执行建表）：

| 表名 | 数据来源 | 主要字段 | 更新方式 |
|---|---|---|---|
| `operation_audits` | Java `AuditService`（Deployment 写操作） | `id` SERIAL PK、`action`(CREATE/UPDATE/DELETE)、`resource_type`(固定 deployment)、`resource_name`、`namespace`、`operator`(DEV_OPERATOR)、`status`(PENDING/SUCCESS/FAILED/UNKNOWN)、`request_data` jsonb（脱敏后）、`error_message`、`error_type`、`created_at`/`updated_at`/`finished_at` timestamptz、`request_id` 唯一、`request_fingerprint`、`result_data` jsonb | 写操作开始时 INSERT PENDING（`acquire`），结束时 UPDATE 状态/结果（`finish`）；无 UPDATE 中间态、无后台清理/归档 |

没有 Cluster、Node、Pod、Deployment、Events 等资源状态表；这些数据均实时从 Go/Kubernetes 获取。没有 Kafka 消费位点表、Outbox 表或消息表。

Redis 实际用途（唯一使用点）：

| 用途 | 是否实现 | 证据 |
|---|---|---|
| 缓存 | 否 | 无 `RedisTemplate`/Repository 读写 |
| 资源状态 | 否 | 无 |
| 分布式锁 | 否 | 无 |
| 消息处理状态 | 否 | 无 |
| 其他 | **仅健康检查 PING** | `HealthController.java:41-54` 获取连接执行 `ping()`；`application.yml:4-6` 配置 URL |

### 4.4 REST API 盘点

所有 Java 对外 API 均以 `/api/v1` 为前缀。统一成功响应 `{"code":"success","message":"Success","data":...,"error":null}`（`ApiResponse.java`）。

| API | Method | 功能 | 数据来源 | 实际实现状态 |
|---|---|---|---|---|
| `/api/v1/health/live` | GET | 进程存活 | 进程内存 | 已实现 |
| `/api/v1/health/ready` | GET | PostgreSQL `SELECT 1` + Redis `PING` 就绪检查；依赖异常 503 `readiness_check_failed` | PostgreSQL/Redis | 已实现（503 响应缺 `error` 键，见问题 P2） |
| `/api/v1/kubernetes/cluster` | GET | 集群摘要（connected/current_context/server_version/node_count/ready_node_count） | Go `/internal/v1/cluster` | 已实现 |
| `/api/v1/kubernetes/nodes` | GET | 节点列表（状态、角色、版本、labels、capacity/allocatable） | Go `/internal/v1/nodes` | 已实现 |
| `/api/v1/kubernetes/pods` | GET | Pod 列表；参数 `namespace`、`node_name`、`phase`、`limit`(默认100，1..500)、`continue_token` | Go `/internal/v1/pods` | 已实现 |
| `/api/v1/nodes/{name}/taints` | GET | 指定节点 taints | Go `/internal/v1/nodes/{name}/taints` | 已实现 |
| `/api/v1/deployments` | GET | Deployment 列表；`namespace`、`name`、`label_selector` | Go `/internal/v1/deployments` | 已实现 |
| `/api/v1/deployments/{namespace}/{name}` | GET | Deployment 详情（含 scheduling/resource_version） | Go `/internal/v1/deployments/{ns}/{name}` | 已实现 |
| `/api/v1/deployments/{namespace}/{name}/tracking` | GET | ReplicaSet/Pod 跟踪、节点调度信息、诊断（Pending/失败原因等） | Go `tracking-snapshot` + Java `WorkloadTrackingService` 诊断 | 已实现 |
| `/api/v1/deployments` | POST | 创建 Deployment（201）；需 `Idempotency-Key`，限 `WORKLOAD_NAMESPACE` | AuditService(PG) + Go POST | 已实现 |
| `/api/v1/deployments/{namespace}/{name}` | PATCH | 部分更新（replicas/image/resources/scheduling）；需 `resource_version` 与 `Idempotency-Key`；冲突 409 | AuditService(PG) + Go PATCH（Strategic Merge Patch + RV 校验） | 已实现 |
| `/api/v1/deployments/{namespace}/{name}` | DELETE | 删除 Deployment；需 `Idempotency-Key` | AuditService(PG) + Go DELETE | 已实现 |
| `/api/v1/audits` | GET | 审计分页查询；过滤 `namespace`、`resource_type`、`resource_name`、`operation`、`status`、`start_time`、`end_time`、`page`、`page_size`(默认20, 1..500) | PostgreSQL `operation_audits` | 已实现 |
| `/api/v1/audits/{audit_id}` | GET | 审计详情 | PostgreSQL | 已实现 |
| `/api/v1/audits/request-status` | GET | 按 `request_id`（幂等键）查执行状态 | PostgreSQL | 已实现 |
| `/api/v1/monitoring/cluster/overview` | GET | 集群容量/可分配/实时用量 + 节点/Pod 计数 | Go `/internal/v1/cluster/overview-snapshot` + Prometheus 两次 query | 已实现 |
| `/api/v1/monitoring/nodes/{node_name}` | GET | 单节点容量/可分配/实时用量 + 近 1h 历史（step 30s） | Go node snapshot + Prometheus query/query_range | 已实现 |
| `/api/v1/monitoring/pods/{namespace}/{pod_name}` | GET | Pod 各容器用量、requests/limits、重启数、相位、终止标记 | Go pod snapshot + Prometheus（非 Succeeded/Failed 时查） | 已实现 |
| `/api/v1/monitoring/deployments/{namespace}/{deployment_name}` | GET | Deployment 副本状态、归属 Pod 列表与用量、近 1h CPU/Memory 历史 | Go tracking-snapshot + Prometheus | 已实现 |
| `/api/v1/monitoring/query` | GET | 六类指标历史查询：`metric`(node_cpu/node_memory/pod_cpu/pod_memory/deployment_cpu/deployment_memory)、`start`、`end`、`step`(30..3600)、过滤参数 | Prometheus query_range（deployment 类先查 Go tracking-snapshot 获取归属 Pod） | 已实现（无 node 过滤时异常，见问题 P1） |

横切能力检查：

- **统一响应结构**：`ApiResponse<T>` 四字段；Controller 正常/异常大多经 `GlobalExceptionHandler` 输出四字段。例外：`HealthController.ready()` 503 分支手工构造 `{code,message,data}`，缺 `error`（`HealthController.java:59-63`）。
- **异常处理**：统一 `GlobalExceptionHandler`，不返回底层异常详情；日志只记异常类名（`GlobalExceptionHandler.java:75-79`）。错误码：`validation_error`(422)、`kubernetes_unavailable`(503)、`prometheus_unavailable`(503)、`kubernetes_error`、`http_error`、`readiness_check_failed`(503)、`internal_error`(500)。
- **分页**：仅 `/kubernetes/pods`（K8s continue_token + limit）与 `/audits`（page/page_size）；Deployment 列表、节点列表无分页。
- **权限验证**：**无认证/无授权框架**（无 Spring Security、无 Filter、无登录接口、前端无登录页/路由守卫）。唯一限制是 Deployment 写接口的 `WORKLOAD_NAMESPACE` 命名空间白名单与 K8s RBAC；`DEV_OPERATOR` 只是审计字符串配置（`README.md:193` 明确“当前没有用户认证与多租户体系”）。
- **参数校验**：Controller/Service 两侧校验并存；Deployment 创建/更新有完整 `DeploymentValidator`（名称、镜像、资源量、调度约束、禁止字段等）；监控查询校验 step/时间范围/过滤组合；部分校验漏项见问题清单。

---

## 第五部分：Prometheus 监控链路

1. **Prometheus 是否仍然存在**：仓库中仍保留完整监控部署配置（`deploy/monitoring/`）与文档（`docs/development.md:213-347`），Java 代码也仍以 Prometheus 为核心数据源；但“当前集群是否实际运行”属于运行态，仓库静态审查无法证明，需要只读命令 `kubectl -n monitoring get pods,svc,pvc` 验证（本阶段未执行）。
2. **由谁部署和管理**：运维手工通过 Helm 安装 `kube-prometheus-stack`（chart 固定 `75.15.1`，Operator/config-reloader `v0.83.0`，Prometheus `v3.5.0`）到 `monitoring` namespace；Prometheus CR/PVC/ServiceMonitor 由 Prometheus Operator 管理；kube-prometheus-stack values 关闭 Grafana、Alertmanager、Node Exporter、默认规则、CoreDNS/API Server/Controller Manager/Scheduler/kube-proxy/etcd/kubelet 默认抓取（`deploy/monitoring/kube-prometheus-stack-values.yaml:55-177`）。项目本身不包含部署 Prometheus 的自动化脚本（只有文档命令）。
3. **是否采集 kubelet/cAdvisor**：是，通过 `deploy/monitoring/cadvisor-scrape.yaml` 中 3 个静态 job（`kubelet-cadvisor`、`kubelet-cadvisor-worker`、`kubelet-cadvisor-worker2`），`scheme: https`，`metrics_path: /metrics/cadvisor`，`scrape_interval: 30s`，使用 ServiceAccount token 与 per-node CA；作为 `additionalScrapeConfigsSecret` 注入（values 第 87-90 行）。**注意：配置文件硬编码 kind 节点 IP（`172.19.0.x`）与 `server_name`，CA 需运维手工创建 Secret，不是动态服务发现。**
4. **是否采集 kube-state-metrics**：是，`kubeStateMetrics.enabled: true`，values 中通过 `prometheus.monitor.enabled: true`/namespace `monitoring` 生成 ServiceMonitor；kube-state-metrics 只启用 `nodes`、`pods`、`deployments` collectors（values 第 108-141 行）；镜像为 `docker.io/bitnamilegacy/kube-state-metrics:2.16.0`。RBAC 在 `deploy/monitoring/rbac.yaml:23-47`，只授予 nodes/pods/deployments 的 list/watch。
5. **哪个服务负责查询 Prometheus**：**Java 服务**。`server/.../integration/PrometheusClient.java` 用 `java.net.http.HttpClient` 请求 `PROMETHEUS_BASE_URL`（默认 `http://prometheus-operated.monitoring.svc:9090`）的 `/api/v1/query` 与 `/api/v1/query_range`；业务聚合在 `MonitoringService.java`。Go 不查询 Prometheus。
6. **Go 是否只负责 Kubernetes 对象采集**：读取侧是（Go 只调用 K8s API 返回对象快照，不访问 Prometheus/DB/Redis/Kafka）；但严格说 Go **还负责执行 Kubernetes Deployment 写操作**（创建/Patch/删除），并非纯只读采集。
7. **Java 是否直接查询 Prometheus**：是，直接 HTTP 查询，无独立 Monitoring Service 中转、无缓存、无降级数据；不可用时抛 `PrometheusUnavailableException` → HTTP 503 `prometheus_unavailable`（`GlobalExceptionHandler.java:60-63`）。
8. **是否有独立 Monitoring Service**：仓库内没有独立服务/模块；Prometheus 监控由 Java 内 `MonitoringController` + `MonitoringService` + `PrometheusClient` 承担。前端有 `/monitoring/*` 页面路由，但不是独立后端服务。
9. **监控 API 实际路径**：`GET /api/v1/monitoring/cluster/overview`、`/nodes/{node_name}`、`/pods/{namespace}/{pod_name}`、`/deployments/{namespace}/{deployment_name}`、`/query`（`MonitoringController.java:27-71`）。
10. **监控数据是否写入 PostgreSQL 或 Redis**：**不写入**。所有监控数据为按请求实时查询 Prometheus/Go 后合并返回；PostgreSQL 只有 `operation_audits`，Redis 只做 `PING`；无指标历史落库、无缓存。

### 5.1 数据类型区分（实际来源）

| 数据类别 | 实际来源 | 说明 |
|---|---|---|
| Kubernetes 对象状态（Node Ready、Pod phase/容器状态、Deployment 副本与条件、Taints、Requests/Limits、Capacity/Allocatable） | Go Collector，通过 K8s API 的 Node/Pod/Deployment/RS 对象字段 | 来自 K8s 声明/状态字段，不是 Prometheus |
| 容器实际 CPU 使用量 | Prometheus：`container_cpu_usage_seconds_total` 经 `rate(...[5m])` | 来自 kubelet/cAdvisor 抓取。单位 cores。 |
| 容器实际 Memory 使用量 | Prometheus：`container_memory_working_set_bytes` | 来自 kubelet/cAdvisor；单位 bytes（working set）。 |
| Capacity | Go Node 对象 `status.capacity` → Java `QuantityParser` 换算成 cores/bytes 求和 | 不使用 kube-state-metrics 的 capacity 指标（虽然 KSM 暴露了此类指标，但 Java 未查询） |
| Allocatable | Go Node 对象 `status.allocatable` → Java 换算求和 | 同上 |
| Requests | Go Pod 对象 `spec.containers[].resources.requests`（及 Deployment 详情/DTO）；`MonitoringService.podMonitoring` 由 Go pod snapshot 提供并用 `QuantityParser` 转数值 | 不来自 Prometheus |
| Limits | Go Pod 对象 `spec.containers[].resources.limits` | 同上 |

### 5.2 Phase 3.0.2 六类固定指标查询能力

仍存在，映射在 `MonitoringService.java:39-46` 的静态 `METRICS`，经 `GET /api/v1/monitoring/query` 提供：

| metric | 目标 | PromQL 表达式（核心） | 单位 | 过滤参数要求 |
|---|---|---|---|---|
| `node_cpu` | node | `sum by (node) (rate(container_cpu_usage_seconds_total{node="<node>",container!="",container!="POD",image!=""}[5m]))` | cores | 只允许 node（可选但见问题：不传时 PromQL 非法） |
| `node_memory` | node | `sum by (node) (container_memory_working_set_bytes{node="<node>",container!="",container!="POD",image!=""})` | bytes | 同上 |
| `pod_cpu` | pod | `sum by (pod) (rate(container_cpu_usage_seconds_total{namespace="<ns>",pod="<pod>",...}[5m]))` | cores | 必须 `namespace` + `pod`，禁止 node/deployment |
| `pod_memory` | pod | `sum by (pod) (container_memory_working_set_bytes{namespace="<ns>",pod="<pod>",...})` | bytes | 同上 |
| `deployment_cpu` | deployment | 先 Go `tracking-snapshot` 取该 Deployment 归属 Pod 名，再 `pod=~"^(pod1\|pod2)$"` 对 `container_cpu_usage_seconds_total` 做 `sum by (pod)` rate(5m) | cores | 必须 `namespace` + `deployment`；无归属 Pod 返回 404 |
| `deployment_memory` | deployment | 同上，`container_memory_working_set_bytes` | bytes | 同上 |

历史查询约束：`step` 30..3600 秒；时间范围 ≤ 7 天；样本数上限 10000；`end` 不能超过当前时间 60 秒；输出 `samples: [{timestamp, value}]`。**与 Phase 3.0.2 的差异**：`/monitoring/query` 返回的是当前 Java 实现的历史样本格式（`metric/unit/start/end/step_seconds/samples`），不是旧 Python 实现的响应结构；页面级接口（overview/node/pod/deployment）形态也以 Java 现状为准。

---

## 第六部分：Vue 前端兼容性审查

### 6.1 现有前端基础

- **路由**（`frontend/src/router/index.ts:11-29`）：`/` 总览、`/nodes`、`/pods`、`/deployments`、`/deployments/:namespace/:name/tracking`、`/audits`、`/monitoring`（Overview）、`/monitoring/nodes`、`/monitoring/nodes/:nodeName`、`/monitoring/pods`、`/monitoring/pods/:namespace/:podName`、`/monitoring/deployments`、`/monitoring/deployments/:namespace/:deploymentName`。
- **Axios 实例**（`frontend/src/api/http.ts:4-8`）：`baseURL: '/api/v1'`，timeout `12000ms`，`Accept: application/json`；响应拦截器对 `error` 字段或 `code` 非 success 的响应 reject（兼容 number/string 形态）。
- **API 封装**：`kubernetes.ts`（readiness/cluster/nodes/pods）、`operations.ts`（deployments CRUD/tracking/node taints/audits）、`monitoring.ts`（5 个监控接口 + history 构造）。
- **TypeScript 类型**：`types/api.ts`、`types/monitoring.ts` 与后端字段基本对齐（snake_case）。
- **页面组件**：业务页面 5 个 + `monitoring/` 7 个。
- **登录认证**：**无**。无登录页、无 token 存储、无路由守卫、无 Authorization 头（`grep login|Authorization|token|localStorage` 仅命中 `continue_token`）。`AppLayout.vue` 底部账户信息为静态展示。
- **全局错误处理**：`http.ts` 导出 `errorMessage`；但多个监控视图各自定义了 `errorMessage = reason instanceof Error ? reason.message : ...`，不解析后端 `message`/`error` 字段（见 P3）。

### 6.2 监控页面逐一核对

| 页面 | 前端调用 | Java 实际接口 | 参数 | 返回字段/单位/null | 结果 |
|---|---|---|---|---|---|
| Overview（`/monitoring`） | `fetchMonitoringOverview` → `GET /monitoring/cluster/overview`；`fetchNodes` → `GET /kubernetes/nodes`；对每个 node 调 `GET /monitoring/query`（`node_cpu`/`node_memory`） | 均存在 | query：`metric,start,end,step,node` 与 Controller 定义一致 | 字段一致：`node_count/ready_node_count/cpu_capacity/cpu_allocatable/cpu_usage/memory_*/pod_count/running_pod_count/pending_pod_count`；单位 cores/bytes；null 时 `MetricValue.value=null` 前端显示 `—` | 基本兼容；历史聚合有“所有节点时间点必须齐全”丢点问题（P2） |
| Nodes（`/monitoring/nodes`） | `GET /kubernetes/nodes` 后逐个 `GET /monitoring/nodes/{node}` | 存在 | 路径编码正确 | 字段 `node_name/cpu_usage/cpu_capacity/cpu_allocatable/memory_*/cpu_history/memory_history` 一致；`MetricValue` 单位/空值一致 | 兼容（N+1 调用为性能问题） |
| NodeDetail（`/monitoring/nodes/:nodeName`） | `GET /monitoring/nodes/{node}`；`GET /monitoring/query`（`node_cpu`/`node_memory` + `node`） | 存在 | `node` 传值，避免后述无 node 缺陷 | 字段/单位一致；`Sample {timestamp, value}` 一致 | 兼容 |
| Pods（`/monitoring/pods`） | `GET /kubernetes/pods?limit=500`；逐个 `GET /monitoring/pods/{ns}/{pod}` | 存在 | `limit=500` 在 Java 1..500 范围内 | `items/limit/continue_token` 一致；`containers[].container_name/cpu_usage/memory_usage/cpu_requests/cpu_limits/memory_requests/memory_limits` 一致；`terminated` 用于前端显示“已终止” | 兼容；>500 个 Pod 时前端不翻页会截断（P2） |
| PodDetail（`/monitoring/pods/:namespace/:podName`） | `GET /monitoring/pods/{ns}/{pod}`；`GET /monitoring/query`（`pod_cpu`/`pod_memory` + `namespace`+`pod`） | 存在 | 与后端“必须 namespace+pod”一致 | `phase/terminated/cpu_usage/memory_usage/containers/restart_count/sample_time` 一致；`cpu_requests` 等为 number\|null，前端 `formatCores/formatBytes` 处理 null → “无数据” | 兼容 |
| Deployments（`/monitoring/deployments`） | `GET /deployments`（无参数取全部）→ 逐个 `GET /monitoring/deployments/{ns}/{name}` | 存在 | 列表返回 `{items}`，名称/命名空间兼容 `metadata`/top-level；监控路径参数编码正确 | `desired_replicas/current_replicas/ready_replicas/available_replicas/cpu_usage/memory_usage/pods[]` 字段一致；`DeploymentRecord` 读取 `metadata.name||name`、`metadata.namespace||namespace` 兼容列表与详情两种形态 | 兼容（全量列表 + 每项并发 5 个跟踪/其它调用，开销大 P2） |
| DeploymentDetail（`/monitoring/deployments/:ns/:name`） | `GET /monitoring/deployments/{ns}/{name}`；`GET /monitoring/query`（`deployment_cpu`/`deployment_memory` + `namespace`+`deployment`） | 存在 | 一致 | 详情字段一致；但 Deployment 当前无归属 Pod 时详情接口返回 200 + `pods: []`，历史查询接口返回 404（`Deployment has no current owned Pods`），前端详情能显示但历史图表显示错误 | 部分不一致（0 Pod 场景 P2）；`tracking` 链接路由名/参数正确 |

### 6.3 不兼容/偏差清单

| 前端调用 | Java 实际接口 | 差异 | 影响 |
|---|---|---|---|
| `GET /monitoring/query?metric=node_cpu&start=...&end=...&step=30`（不传 `node`，当前 UI 不会出现，但 API 允许可选） | `MonitoringController.query` → `MonitoringService.queryHistory` | 无 `node` 时 `selector` 返回空串，拼出 `container_cpu_usage_seconds_total{,...}` 非法 PromQL，Prometheus 返回错误被映射为 HTTP 503 `prometheus_unavailable`，而不是 422 或全节点聚合 | API 契约缺陷：合法的“可选参数省略”调用返回 503；前端当前因始终传 node 未触发 |
| Deployment 详情页历史趋势（Deployment 无归属 Pod） | `GET /monitoring/deployments/{ns}/{name}` 返回 200；`GET /monitoring/query`（deployment_*）返回 404 `http_error` | 同一页面两个接口对“无 Pod”状态语义不一致 | 详情正常渲染但历史趋势区域显示 404 错误，用户看到相互矛盾状态 |
| `/api/v1/health/ready` 503 | `HealthController.ready` | 失败响应只有 `{code,message,data}`，缺统一信封的 `error` 键；`docs/architecture.md:40` 宣称错误响应保留四个顶层字段 | 依赖四键信封的客户端解析 `error` 为 undefined；当前前端仍能因 `code` 非 success 而 reject，但属契约不一致 |
| 监控列表页（Pods/Nodes/Deployments）多请求 | Java 侧各接口均存在，但 `http.ts` 超时 12s；Java 调 Go 读超时 30s、Prometheus 读超时 8s | 客户端超时短于后端单次调用上限；页面并发大量 N+1 请求，慢集群下前端先超时而后端仍在执行 | 前端显示超时错误或部分行失败，即使后端最终成功；高延迟/被中断请求增加后端负载 |
| Pods 列表 `fetchPods({ limit: 500 })` | `GET /kubernetes/pods` 支持 `continue_token` | 前端只取第一页 500 条，不继续翻页 | 超过 500 个 Pod 时页面静默截断，监控列表不完整 |
| 监控视图错误提示（各 `.vue` 内局部 `errorMessage`） | Java 统一信封 `message`/`error.message` | 局部函数只取 `Error.message`（AxiosError 的通用文案如 “Request failed with status code 503”），未使用 `http.ts` 的 `errorMessage` 解析后端消息 | 用户看不到 Java 返回的具体错误信息（如 `prometheus_unavailable` 对应消息），可观测性/体验下降 |
| 登录/认证 | 无对应 API | 前端无登录页、无路由守卫、无 Authorization；Java 无认证过滤器和权限校验 | 任何可访问前端/后端网络的人均可调用全部读写 API；与 P0 权限问题对应 |

### 6.4 其他已核对一致项

- URL 前缀：前端 `baseURL: '/api/v1'` 与 Java `@RequestMapping("/api/v1")` 一致；Vite 代理 `/api` → `http://localhost:8000`。
- Method：所有页面调用方法（GET/POST/PATCH/DELETE）与 Java Controller 一致。
- Query/Path 参数名：`namespace`、`node_name`、`phase`、`limit`、`continue_token`、`label_selector`、`request_id`、`metric`、`start`、`end`、`step`、`node`、`pod`、`deployment` 均一致；路径编码使用 `encodeURIComponent` 与 Java `URLEncoder` 编码后再交给 Go 的匹配逻辑，正常名称可用。
- 返回字段：监控页面使用的 `snake_case` 字段与 Java 返回一致（单元类型、sample_time、null 语义均已核对）。
- 删除/创建/更新返回值：创建返回 `DeploymentInfo`，更新返回 `DeploymentInfo`，删除返回 `{deleted: true}`，前端 `unwrap` 处理与 Java 一致。
- `Idempotency-Key`：前端创建/更新/删除均带 UUID；更新冲突（409）通过 `isConflict` 判断。

---

## 第七部分：旧架构遗留检查

搜索关键字：`FastAPI`、`Uvicorn`、`SQLAlchemy`、`Alembic`、`Python`、`pyproject`、`pytest`、`kubernetes` Python client 等。

| 遗留项 | 位置/证据 | 状态分类 | 说明 |
|---|---|---|---|
| 旧 Python 后端代码 `backend/app/*`（FastAPI 路由/服务/Schema/Integrations） | `git status --short` 中 53 个 `D` 条目；工作区 `ls backend` 不存在；HEAD 提交中仍存在 | **已从工作区删除（未提交），git 历史保留** | 工作区已无旧后端运行代码；删除变更本身未提交，需用户确认是否保留这一删除 |
| 旧 pytest 测试 `tests/*` | 工作区不存在；HEAD 中仍存在；`git status` 为删除 | **已从工作区删除（未提交），git 历史保留** | 不再执行；`docs/development.md:211` 明确历史报告为 Python 版本记录 |
| `pyproject.toml`（FastAPI/uvicorn/pydantic/sqlalchemy/alembic/kubernetes/httpx/pytest 依赖） | 工作区不存在；`git show HEAD:pyproject.toml` 可看到内容 | **已从工作区删除（未提交），git 历史保留** | 当前构建无 Python 依赖 |
| Alembic 迁移 `backend/migrations/*`、`alembic.ini` | 工作区不存在；HEAD 中存在 0001-0004 迁移 | **已删除（工作区）** | Java 侧改为 `server/src/main/resources/schema.sql` 单表建表脚本，需手工执行，无自动迁移工具 |
| `.gitignore` 中 Python 条目（`__pycache__/`、`.pytest_cache/` 等） | HEAD 中 15 行，工作区已删到仅剩 `.env`、`node_modules` 等条目（diff 显示 11 行删除） | **已清理（未提交修改）** | 不再忽略 Python 产物（因无 Python 代码） |
| 旧 Docker Compose 后端服务 | `deploy/docker-compose.yml:1-27` 仅 postgres、redis | **不存在旧服务** | 无 FastAPI/Uvicorn service |
| 旧启动脚本/环境变量 | `scripts/` 三个脚本均非 Python 启动脚本；`.env.example` 中 `APP_HOST/APP_PORT=8000` 现为 Java，`COLLECTOR_*` 为 Go；无 `UVICORN_*`、`BACKEND_*` 残留 | **已替换/无残留** | `scripts/configure-kubepilot-credentials.sh` 为纯 `kubectl`（无 Python 调用） |
| 旧 API 地址 | 前端 `baseURL=/api/v1`、Vite 代理 `:8000` 与 Java 一致；无 `localhost:8000/docs`、无 `/docs` Swagger 地址配置 | **已替换** | — |
| 旧 Python Prometheus Client / Kubernetes Client | 工作区无 Python 源码；对应能力由 Java `PrometheusClient.java`、Go `internal/k8s`（client-go）实现 | **已替换** | 旧实现仅存在于 HEAD |
| 旧文档 `docs/phase-1-delivery-report.md`、`phase-1-fix-report.md`、`phase-2.1-delivery-report.md`、`phase-2.2-delivery-report.md` | 工作区仍存在，内容描述 FastAPI/pytest/Alembic/Python Client | **文档未更新（保留为历史报告）** | 与当前 Go+Java 实现不一致，未标注“已归档/历史”以外的替换说明（`docs/development.md:211` 仅说明是历史 Python 记录） |
| 根目录 `target.md` | `target.md:44-52` 要求 Python 3.11+/FastAPI/SQLAlchemy/Alembic/pytest；`target.md:533` 禁止 Kafka；`target.md:70-77` 描述 Uvicorn/FastAPI | **文档未更新（旧任务规格）** | 与当前架构完全冲突；若仍被当作需求文档会误导（例如误以为应使用 Python、或误以为禁止 Kafka） |
| `.env.example` 数据库 URL 前缀 `postgresql+psycopg://` | `.env.example:16`；`AppConfig.java:55-59` 显式兼容该前缀 | **旧格式残留（兼容层）** | 不是运行依赖，Java 可解析；但属于 Python/psycopg 时代格式 |

---

## 第八部分：架构问题分析（按优先级）

> 说明：以下问题均有代码/配置证据；“是否通过测试验证”指本次或仓库现有自动化测试是否覆盖/锁定该行为。Java 本次执行 51 个单测全部通过，但不代表以下问题已被测试验证覆盖。

### P0

#### P0-1 全部对外 API / 内部 Go 接口无认证与授权（越权风险）
- **问题描述**：Java 服务未引入 Spring Security/过滤器/登录机制，所有 `/api/v1/**` 可被任意网络客户端调用；写接口唯一限制是 `WORKLOAD_NAMESPACE` 配置白名单（默认 `kubepilot`）与 Kubernetes RBAC，无法识别真实用户。Go 内部接口同样无任何认证，且默认监听 `0.0.0.0:8001`，可直接触发 Deployment 创建/修改/删除并绕过 Java 侧校验（Go 只校验自身参数与 K8s API）。
- **文件位置**：
  - `server/pom.xml:24-52`（无安全依赖）
  - `server/src/main/java/com/kubepilot/server/controller/DeploymentController.java:52-78`（写接口无认证检查）
  - `collector/internal/server/server.go:34-44,74-155`（所有内部路由无认证）
  - `collector/internal/config/config.go:19-22`、`.env.example:5-8`（默认 `0.0.0.0`）
  - `README.md:193`（明确当前无认证）
- **相关函数/配置**：`DeploymentController.create/patch/delete`、`DeploymentService.writeNamespaceCheck`、`server.Server.ServeHTTP`、`COLLECTOR_HOST`/`COLLECTOR_PORT`
- **具体影响**：任何能访问 `:8000` 的主机可任意创建/修改/删除 `kubepilot` 命名空间的 Deployment，并读取全部节点/Pod/Deployment/审计信息；任何能访问 `:8001` 的主机可直接调用 Go 写接口（若 kubeconfig 为较高权限则影响范围更大）；审计记录中的 `operator` 固定为 `DEV_OPERATOR`，无法追溯真实操作者。
- **是否已经通过测试验证**：否。现有测试均直接构造无安全链路的 Controller/Mock；无认证相关测试；未做真实网络暴露验证。
- **建议处理方式**：Java 接入认证（OIDC/JWT/会话）与角色授权（至少区分只读/写），从认证主体写入审计 operator；Go 内部接口改为仅监听 `127.0.0.1` 或集群内 ClusterIP + 网络策略，并增加服务间认证（mTLS/共享令牌/网关白名单）；写接口按用户/角色二次校验；为 Go 直接写路径也加 namespace 白名单校验。

### P1

#### P1-1 Kafka 异步架构与消息可靠性机制完全缺失，Go→Java 实为同步 HTTP
- **问题描述**：任务背景描述的 Go + Java + Kafka 架构在代码中不存在：无 Kafka 服务、无 Producer/Consumer、无 Topic、无消息契约/Schema 版本、无 DLQ/重试/积压监控。Go 采集结果不发布事件，Java 每个 API 请求通过 `CollectorClient` 同步调用 Go；Prometheus 也由 Java 同步查询。同步链路下 Go 或 Java 任一方故障/变慢会直接造成接口 503/超时，且没有事件流用于增量处理、回放、审计或消费积压观测。
- **文件位置**：
  - `collector/go.mod:5-9`、`server/pom.xml:24-52`（无 Kafka 依赖）
  - `deploy/docker-compose.yml:1-27`（仅 postgres/redis）
  - `server/src/main/java/com/kubepilot/server/client/CollectorClient.java:45-129`（同步 HTTP 调用）
  - `server/src/main/java/com/kubepilot/server/service/DeploymentService.java:61-167`（同步写编排）
  - `collector/internal/server/server.go:74-155`（内部 HTTP 路由）
- **相关函数/配置**：`CollectorClient.exchange`、`server.Server.handleInternal`；无 Kafka 配置项
- **具体影响**：与既定重构目标不符；无法满足 Kafka 消息可靠性要求（发送确认/幂等 Producer/手动 Offset/DLQ/重复与乱序治理等全部不存在）；Java 依赖 Go 实时可用，采集与业务强耦合；无资源变更事件可供后续异步扩展。
- **是否已经通过测试验证**：不适用/否。仓库无 Kafka 相关代码与测试；现有测试只验证同步 HTTP 契约。
- **建议处理方式**：先与架构方确认 Kafka 是否确为本阶段目标：若是，定义 Topic（如资源事件按资源类型/集群分区）、统一消息信封（message_id、cluster_id、resource_type、namespace、resource_name、resource_version、event_type、event_time、publish_time、schema_version、payload）、Producer acks=all/幂等/重试、Consumer 手动提交与幂等消费、DLQ 与消费积压指标；若否，纠正架构文档/任务预期，明确同步 HTTP 是有意设计。

#### P1-2 Go Collector 无 Watch/Informer/缓存，所有资源读取均为请求触发的实时 LIST/GET
- **问题描述**：`collector/internal/k8s` 中没有任何 Watch、Informer、Reflector、缓存或断线恢复逻辑；Nodes/Pods/Deployments/RS/Events 均在每次 HTTP 请求中直接调用 K8s API。没有初始快照与增量事件一致性模型，也没有删除事件、410 Gone 处理、RV 续传。
- **文件位置**：
  - `collector/internal/k8s/nodes.go:10-115`（`Cluster`、`ListNodes`、`GetOverviewSnapshot` 每次 List）
  - `collector/internal/k8s/pods.go:21-126`
  - `collector/internal/k8s/deployments.go:21-52`
  - `collector/internal/k8s/tracking.go:52-167`（每次请求 List RS/Node/Pods/Events）
  - `collector/internal/k8s/service.go:28-55`（仅客户端缓存，无资源缓存）
- **相关函数/配置**：`Service.Cluster/ListNodes/ListPods/ListDeployments/GetTrackingSnapshot`、`Provider.Get`
- **具体影响**：列表/监控页面对应多次 K8s API LIST，集群规模大或并发高时压垮 API Server/触发限流，延迟随对象数增长；Overview 的 Nodes 与 Pods 为两次非原子 List，可能得到不一致计数；无法感知删除/更新（只能等下次请求）；不具备任务要求的 Watch 可靠性能力（RV 恢复、410、断线重连、重复/删除事件、一致性快照）。
- **是否已经通过测试验证**：否。Go 单测使用 fake clientset 仅验证单次 List/Get 的 DTO 与路由；本环境无 Go 工具链未执行。
- **建议处理方式**：引入 SharedInformerFactory/controller-runtime cache，按资源类型（Node/Pod/Deployment/RS/Event）建立 List-Watch；使用资源 version 作为同步边界（不做数值比较），正确处理 410 Gone 后 relist 与去重；提供初始快照一致性（例如 Reflector store 作为读缓存）与就绪/同步状态；对多 Namespace/多集群设计隔离键；保留按需直读作为回退并设置超时。

#### P1-3 `/api/v1/monitoring/query` 的 node_cpu/node_memory 在未传 `node` 时生成非法 PromQL，返回 503
- **问题描述**：`queryHistory` 在 metric 目标为 `node` 且调用方未提供 `node` 过滤时，`labels` 为空，`selector(empty)` 返回空字符串，`cpuExpr("")`/`memoryExpr("")` 拼出 `container_cpu_usage_seconds_total{,container!="",...}`，Prometheus 视为非法查询（400），`PrometheusClient` 抛 `PrometheusUnavailableException`，最终返回 HTTP 503 `prometheus_unavailable`。这是 API 契约缺陷而非真实依赖不可用。
- **文件位置**：
  - `server/src/main/java/com/kubepilot/server/service/MonitoringService.java:252-255`（node 分支只判断非空才加 node label，未要求必填）
  - `MonitoringService.java:284`（`spec.expression().apply(selector(labels))`）
  - `MonitoringService.java:320-337`（`selector` 对空 map 返回 ""）
  - `MonitoringService.java:339-360`（表达式拼接固定带逗号）
  - `MonitoringController.java:51-71`（controller 未要求 node 必填）
- **相关函数/配置**：`MonitoringService.queryHistory`、`selector(Map)`、`cpuExpr`/`memoryExpr`、`PrometheusClient.queryRange`
- **具体影响**：调用文档中可选参数的合法请求得到误导性 503（看似 Prometheus 故障）；API 契约不稳定；若未来前端或其他客户端查询全节点历史将直接失败。
- **是否已经通过测试验证**：否（测试中被 Mockito mock 了 `PrometheusClient.queryRange`，所以 `MonitoringServiceTest:365,479` 在 `node` 为 null 时仍通过，未暴露非法 PromQL；真实 Prometheus 会 400）。
- **建议处理方式**：二选一：将 node 设为 node_* 指标必填，缺失返回 422；或当 `node` 为空时构造全节点合法的 `selector`（如省略该 label 并确保表达式无前导逗号），并补充针对生成的 PromQL 字符串的测试。修复前不修改业务代码（本阶段仅记录）。

### P2

#### P2-1 Go 客户端/HTTP 服务缺少显式超时，长请求可能长期占用 goroutine
- **问题描述**：`rest.Config` 未设置 `Timeout`，K8s 调用也没有 per-request timeout，仅靠 Java `CollectorClient` 的 30s 读超时与 HTTP 请求 context 取消；Go `http.Server` 仅设置 `ReadHeaderTimeout: 10s`，无 `ReadTimeout`/`WriteTimeout`/`IdleTimeout`。`GetTrackingSnapshot` 会串行发起大量 List（每 RS 的 Pod、每 Pod 的 Event，逐个等待）。
- **文件位置**：`collector/internal/k8s/service.go:68-102`；`collector/cmd/collector/main.go:25-29`；`collector/internal/k8s/tracking.go:52-190`
- **相关函数/配置**：`Provider.build`、`http.Server`、`GetTrackingSnapshot`、`buildTrackingPod`
- **具体影响**：K8s API 卡顿时 Go 请求长时间挂起；大量并发监控/跟踪请求可耗尽 goroutine 和 K8s API 配额；前端 12s 超时先于 Java 30s/Go 无超时，造成无效后端负载。
- **是否已经通过测试验证**：否。
- **建议处理方式**：为 `rest.Config` 设置合理 Timeout（或每个 K8s 调用使用带超时的 context），`http.Server` 增加 Read/Write/Idle 超时；Tracking 改为并发（带限流）或基于缓存，避免串行 N+1；统一前后端/服务间超时预算。

#### P2-2 前端监控页面 N+1/全量扇出与超时预算不匹配
- **问题描述**：`Nodes.vue` 对每个节点调一次 `/monitoring/nodes/{name}`（每节点内部再发 2 次 Prometheus range 查询）；`Pods.vue` 取最多 500 个 Pod 后每批 5 个逐个调 `/monitoring/pods/{ns}/{name}`（每 Pod 2 次 Prometheus query）；`Deployments.vue` 取全部 namespace 的所有 Deployment 后逐项调 `/monitoring/deployments/{ns}/{name}`（内部触发 Go tracking-snapshot 与 Prometheus 查询）；同时 Axios 超时 12s 小于 Java→Go 读超时 30s（CollectorClient.java:34）。
- **文件位置**：`frontend/src/views/monitoring/Nodes.vue:60-70`、`Pods.vue:60-85`、`Deployments.vue:29-64`、`frontend/src/api/http.ts:4-8`、`server/src/main/java/com/kubepilot/server/config/AppProperties.java:70-71`
- **相关函数/配置**：`loadNodes`、`loadPods`、`load`、`http timeout`、`COLLECTOR_READ_TIMEOUT`
- **具体影响**：大集群下页面加载缓慢、请求风暴、大量行显示加载失败/超时，且前端中止后后端仍在执行；监控接口缺少批量聚合端点。
- **是否已经通过测试验证**：否（前端无自动化测试脚本）。
- **建议处理方式**：后端提供批量/列表级聚合接口（一次返回一页 Node/Pod/Deployment 的指标），前端改为分页/虚拟列表或合并请求；对齐 Axios 超时与服务端超时并展示进行中状态；限制并发。

#### P2-3 Prometheus 抓取配置硬编码 kind 节点 IP/CA，依赖手工 Secret，不可重复部署
- **问题描述**：`cadvisor-scrape.yaml` 使用静态 targets（`172.19.0.9/4/3:10250`）和固定 `server_name`，CA 文件路径指向手工创建的 Secret `kubelet-cadvisor-tls`；values 引用 `kubelet-cadvisor-scrape` Secret；`docs/development.md` 要求运维手工 `docker cp` 提取 CA、验证 SAN、创建 Secret、`helm upgrade`。仓库无自动化部署/前置校验。节点 IP 或 kind 重建后配置失效。
- **文件位置**：`deploy/monitoring/cadvisor-scrape.yaml:1-42`、`deploy/monitoring/kube-prometheus-stack-values.yaml:85-90`、`docs/development.md:243-284`
- **相关配置**：`additionalScrapeConfigsSecret`、kubelet static targets、CA Secret
- **具体影响**：Prometheus 目标 DOWN/指标缺失时监控 API 返回空数据或 503；kind 重建后需人工重新制作 Secret 并修改 IP；仓库无法独立复现监控部署；kube-state-metrics 使用已下架的 Bitnami legacy 镜像。
- **是否已经通过测试验证**：否（配置静态审查；无运行态集群验证）。
- **建议处理方式**：改用基于节点/EndpointSlice 的动态发现或模板生成 targets，避免硬编码 IP；提供部署脚本/Helm values 校验与 CA 注入说明；规划迁移到受支持的上游 kube-state-metrics 镜像；在 CI 中加入配置 lint。

#### P2-4 错误响应契约不一致（readiness 503 缺 `error`；读接口错误码 `kubernetes_error` 与 `http_error` 混用）
- **问题描述**：
  1. `HealthController.ready()` 依赖失败时手工构造响应，只有 `code/message/data`，缺少 `ApiResponse` 的 `error` 字段；与 `docs/architecture.md:40` “错误响应保留相同四个顶层字段”矛盾。
  2. 同一类上游 K8s 404/409：`KubernetesController`/`MonitoringService` 直接让 `CollectorClient` 抛 `KubernetesRequestException` → `GlobalExceptionHandler` 返回 `kubernetes_error`；而 `DeploymentService.read()` 捕获后转换为 `HttpErrorException` → 返回 `http_error`（且 5xx 映射为 503）。
- **文件位置**：`server/src/main/java/com/kubepilot/server/controller/HealthController.java:59-63`；`server/src/main/java/com/kubepilot/server/error/GlobalExceptionHandler.java:48-53,29-32`；`server/src/main/java/com/kubepilot/server/service/DeploymentService.java:175-190`
- **相关函数/配置**：`HealthController.ready`、`GlobalExceptionHandler.handleKubernetesRequest`、`DeploymentService.read/mapWriteStatus`
- **具体影响**：客户端/前端无法用统一逻辑解析错误码；同一 404 在 `/kubernetes/*` 与 `/deployments/*` 返回不同 `code`，影响 SDK、告警与错误处理。
- **是否已经通过测试验证**：部分被测试“锁定”：`ApiContractWebMvcTest.java:86-94` 断言 ready 503 的 `$.error` 为 `doesNotExist`；`ApiContractWebMvcTest.java:119-123` 断言 deployment 404 为 `http_error`。测试通过，说明当前不一致行为是已写入契约测试的，但与文档冲突。
- **建议处理方式**：明确并统一错误模型：ready 503 也返回四键信封（`error: {code,message}`）；统一所有上游 K8s 错误映射（区分上游状态与统一错误码规则），同步更新测试与文档；本阶段不修改。

#### P2-5 前端 Pod 列表超过 500 条被静默截断，未消费 `continue_token`
- **问题描述**：`Pods.vue` 调用 `fetchPods({ limit: 500 })`，只取第一页；Java 接口支持 `continue_token` 分页，但前端不使用。`cluster` 也可能有大量历史 Pod（含 Succeeded/Failed）。
- **文件位置**：`frontend/src/views/monitoring/Pods.vue:60-72`；`server/src/main/java/com/kubepilot/server/controller/KubernetesController.java:37-66`；`collector/internal/k8s/pods.go:21-88`
- **相关函数/配置**：`fetchPods`、`GET /api/v1/kubernetes/pods`
- **具体影响**：Pod 数 >500 时监控页数据不完整，用户误以为集群只有 500 个 Pod；监控请求只覆盖部分 Pod。
- **是否已经通过测试验证**：否（前端无自动化测试）。
- **建议处理方式**：前端循环拉取 `continue_token` 或改用分页/服务端筛选（namespace/phase），后端对监控指标提供批量接口；补充前端契约测试。

#### P2-6 零归属 Pod 的 Deployment：详情 200 与历史查询 404 语义不一致
- **问题描述**：`MonitoringService.deploymentMonitoring` 在 `tracking-snapshot` 返回空 Pod 时仍返回 200，`pods: []`、`cpu_usage/memory_usage` 为 null；而 `queryHistory` 对 `deployment_cpu/deployment_memory` 在无归属 Pod 时抛 `HttpErrorException(404, "Deployment has no current owned Pods")`。`DeploymentDetail.vue` 同时调用两者。
- **文件位置**：`server/src/main/java/com/kubepilot/server/service/MonitoringService.java:169-225, 269-282`；`frontend/src/views/monitoring/DeploymentDetail.vue:40-75`
- **相关函数/配置**：`deploymentMonitoring`、`queryHistory`、`DeploymentDetail.loadMonitoring/loadHistory`
- **具体影响**：同一 Deployment 详情页，概览卡片正常但历史图表报 404 错误；客户端难以判断是部署不存在（应 404）还是暂无可监控 Pod（可展示空数据）。
- **是否已经通过测试验证**：是（后端单测 `MonitoringServiceTest.java:420-430` 明确断言空 owned pods 返回 404，测试通过）；但测试只覆盖后端，不覆盖前端页面表现。
- **建议处理方式**：统一语义：Deployment 不存在返回 404；存在但无 Pod 时历史接口返回 200 + 空 samples（或前端对 404 做空态处理），并在 API 文档明确；保持历史兼容前先评估客户端影响。

#### P2-7 多集群能力缺失（单 Provider 单 kubeconfig/context）
- **问题描述**：Go `Provider` 只持有一组 kubeconfig/context 和单个缓存 `Service`；没有按 cluster 参数构造客户端或缓存多套连接；切集群只能修改 kubeconfig 文件（触发 mtime/size 签名变化）或 context 并重启/等待重建。
- **文件位置**：`collector/internal/k8s/service.go:28-66`；`collector/internal/config/config.go:9-24`；`frontend`/Java 无 cluster 选择参数
- **相关函数/配置**：`Provider.Get/computeSignature/build`、`KUBECONFIG`、`K8S_CONTEXT`
- **具体影响**：无法同时管理多个 Kubernetes 集群；若项目后续目标是多集群 AI 基础设施管理（`target.md` 背景提到，但 Phase 1 明确禁止），当前模型需要重构；单上下文设计也使 cluster_id 类消息/审计无法落地。
- **是否已经通过测试验证**：否。
- **建议处理方式**：先确认多集群是否在近期范围；若是，在 Go 侧按 cluster_id 管理 Provider 池与缓存 key，在 API 路径/头/配置中增加集群标识，并与 Kafka/审计契约统一。

#### P2-8 监控历史无持久化/缓存，全部实时查询，Prometheus 故障时页面直接 503
- **问题描述**：监控数据不写 PostgreSQL/Redis，每次页面请求实时查询 Prometheus；没有降级缓存、无请求合并/缓存；Prometheus 不可达即 503 `prometheus_unavailable`。
- **文件位置**：`server/src/main/java/com/kubepilot/server/service/MonitoringService.java:56-225`；`server/src/main/java/com/kubepilot/server/integration/PrometheusClient.java:55-141`；`schema.sql`、`HealthController.java`
- **相关函数/配置**：`clusterOverview/nodeMonitoring/podMonitoring/deploymentMonitoring/queryHistory`、`PROMETHEUS_BASE_URL`
- **具体影响**：Prometheus 抖动弹窗时监控页大面积失败；高频刷新放大 Prometheus 负载；历史数据仅受 Prometheus retention 7d 限制，无应用层缓存与降级。
- **是否已经通过测试验证**：否（单测 mock PrometheusClient，无法验证真实超时/故障表现）。
- **建议处理方式**：明确监控数据是否允许缓存（Redis）及一致性窗口；增加短 TTL 缓存/请求合并与超时重试策略；提供明确的 503 与部分降级响应。

### P3

#### P3-1 旧文档/规格未标注归档，与当前架构冲突
- **问题描述**：`target.md` 仍写“必须遵守 Python 3.11+/FastAPI/SQLAlchemy/Alembic”并禁止 Kafka；`docs/phase-1-*`、`phase-2.1/2.2-delivery-report.md` 仍描述 FastAPI/pytest/Alembic/Python Client；未在文件头注明已被 Go+Java 架构取代（只有 `docs/development.md:211` 提及历史记录）。
- **文件位置**：`target.md:42-53,70-77,533`；`docs/phase-1-delivery-report.md`、`docs/phase-1-fix-report.md`、`docs/phase-2.1-delivery-report.md`、`docs/phase-2.2-delivery-report.md`
- **具体影响**：新成员或自动化流程可能按旧规格误判技术栈/引入 Python 或误以为 Kafka 被禁止；文档与代码事实冲突。
- **是否已经通过测试验证**：不适用。
- **建议处理方式**：将历史文档移到 `docs/archive/` 或文件头标注“历史归档，以当前 README/architecture 为准”；更新 `target.md` 或改名为历史规格；补充当前架构/接口文档索引。

#### P3-2 前端监控视图局部 `errorMessage` 不解析统一信封
- **问题描述**：`Nodes.vue`、`NodeDetail.vue`、`Pods.vue`、`PodDetail.vue`、`Deployments.vue`、`DeploymentDetail.vue` 各自实现 `errorMessage = reason instanceof Error ? reason.message : String(reason)`，未复用 `api/http.ts` 的 `errorMessage`，无法读取后端 `message`/`error.message`。
- **文件位置**：`frontend/src/views/monitoring/Nodes.vue:30`、`NodeDetail.vue:29`、`Pods.vue:29`、`PodDetail.vue:32`、`Deployments.vue:23`、`DeploymentDetail.vue:28`；对比 `frontend/src/api/http.ts:37-45`
- **具体影响**：页面错误提示退化为 Axios 默认文案（如 “Request failed with status code 503”），丢失 `prometheus_unavailable` / `kubernetes_unavailable` 等业务信息。
- **是否已经通过测试验证**：否（无前端测试）。
- **建议处理方式**：统一复用 `http.ts` 的 `errorMessage` 或封装组合式错误处理；增加错误场景测试。

#### P3-3 监控历史查询代码存在冗余/易误读逻辑
- **问题描述**：`queryHistory` 在判断 target 前无条件把 `namespace` 放入 `labels`，随后 node 分支又对 `namespace` 非空抛 422，逻辑多余且容易误读；`node` 分支缺省参数缺陷即由此路径暴露。
- **文件位置**：`server/src/main/java/com/kubepilot/server/service/MonitoringService.java:252-262`
- **具体影响**：维护性下降，增加契约修复出错概率。
- **是否已经通过测试验证**：部分过滤组合测试覆盖（`MonitoringServiceTest.java:371-392`），但未覆盖无 node 情况。
- **建议处理方式**：按 metric target 分别构造过滤参数，避免先写入再拒绝；补充表驱动单元测试覆盖所有 target/过滤组合与生成的 PromQL。

#### P3-4 `.env.example` 保留 Python 时代数据库 URL 前缀
- **问题描述**：`DATABASE_URL=postgresql+psycopg://...` 为旧 Python 驱动前缀；Java 通过字符串替换兼容。
- **文件位置**：`.env.example:16`；`server/src/main/java/com/kubepilot/server/config/AppConfig.java:55-59`
- **具体影响**：新部署者可能误以为需要 psycopg/psycopg2 或 Python 驱动；文档中同时解释兼容前缀，增加认知成本。
- **是否已经通过测试验证**：不适用；`AppConfig` 兼容逻辑无专门测试？检查 `DeploymentServiceTest`/无 AppConfig 测试（未看到）；未执行真实连接测试。
- **建议处理方式**：新环境示例默认使用 `postgresql://` 或 `jdbc:postgresql://`，保留兼容解析但标注为旧格式兼容。

---

## 第九部分（I. 下一阶段建议）

基于真实代码（不是假设），建议下一阶段按以下顺序推进，经架构确认后再动手：

1. **先确认架构基线（阻断项）**：明确 Go + Java + Kafka 是否确实是目标架构。若是，补齐 Topic/消息契约/可靠性设计（见 P1-1）；若实际仍以同步 HTTP 为长期方案，应修正文档与验收标准，避免按 Kafka 架构验收一个不存在的系统。
2. **安全基线（P0-1）优先**：Java 增加认证与授权（OIDC/JWT/会话 + 角色），保护全部 `/api/v1`；Go 内部服务仅内网/回环监听并加服务间认证；审计 operator 使用认证主体；补充越权测试。
3. **Go Collector Watch 可靠性（P1-2）**：用 SharedInformer/controller-runtime 缓存替代每次实时 LIST；处理初始快照一致性、resourceVersion 续传、410 Gone relist、断线重连、重复/删除事件、多集群/Namespace 隔离；补齐 fake informer 单测。
4. **Java 数据一致性与幂等**：保持现有 `operation_audits` 幂等模型并明确 UNKNOWN 人工核验流程；若引入 Kafka，则设计消费幂等键（如 message_id + resource_version/事件去重表）与手动提交/重试/DLQ；增加真实 PostgreSQL 集成测试（现有测试用 H2）。
5. **Monitoring API 契约修复（P1-3、P2-4、P2-6）**：修复无 node 过滤的非法 PromQL，统一错误信封与错误码，统一 Deployment 无 Pod 的历史/详情语义；补齐真实 Prometheus 表达式验证或至少对生成的 PromQL 做黄金字符串断言。
6. **前端监控页面适配（P2-2、P2-5、P3-2）**：增加分页/批量聚合与请求合并，统一错误解析，修正超时预算；为监控页面补 Vitest/Playwright 契约测试；0 Pod 空态与 404/422 处理统一。
7. **可运维性（P2-1、P2-3、P2-7）**：为 Go/Java 增加 Dockerfile 与 K8s Deployment/Service/Ingress/Helm（或明确容器化不在范围）；Prometheus 抓取改为动态发现并提供可重复部署脚本；补超时与可观测指标；如需要多集群，重构 Provider 为 cluster_id 池。
8. **文档治理（P3-1）**：归档 Python 时代文档与 `target.md`，更新根 README/架构索引，使文档与现有 Go+Java 实现及下一阶段决策一致。

---

## 第十部分（J. 文件修改情况）

- 审查开始前工作区已有未提交修改：**63 个文件**（53 个 `D` 删除 + 10 个 `M` 修改），全部原样保留，未做任何还原/清理/覆盖。
- 本次审查新增文件：**1 个**，即本报告 `docs/phase-3.0.3.2-architecture-audit-report.md`。
- 本次审查修改已有文件：**0 个**。
- 本次审查删除文件：**0 个**（已记录的旧 Python 文件删除均为审查前工作区原有状态，非本次操作）。
- 业务代码、数据库 Schema、Kafka Topic（本就不存在）、Kubernetes RBAC、前端 API 均未修改。
- 副作用说明：执行 `mvn -o -q test` 刷新了 `server/target/surefire-reports/` 下的构建产物（`server/target/` 被 `.gitignore` 忽略，不产生 Git 跟踪变更）；`git status --short` 原有 63 项变更在测试后保持不变。
- 审查完成后即停止，等待用户与架构审查确认后再进入下一阶段。
