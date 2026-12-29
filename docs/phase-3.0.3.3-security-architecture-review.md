# KubePilot AI Phase 3.0.3.3 安全基线与架构边界审查报告

- 审查日期：2026-12-29
- 审查分支：`refactor/go-collector-java-server`
- 当前提交：`8bdc928 Refactor backend into Go collector and Java Spring Boot server`
- 审查方式：只读查看代码、配置、部署文件与文档；执行不修改业务代码的基线测试命令；未连接真实 Kubernetes/Prometheus/PostgreSQL/Redis 做运行时验证
- 重要前提：**当前实际代码仍为 Vue → Java REST → 同步 HTTP → Go Collector → Kubernetes；Kafka 尚未接入，代码中没有 Kafka 依赖、配置、Topic、Producer、Consumer 或消息 Schema。** 本阶段只做安全审查、认证方案设计与架构决策文档，不修改业务代码、数据库 Schema、Kubernetes RBAC 或旧文档。

---

## 0. 当前工作区状态（保护记录）

### 0.1 开始前检查结果

- `pwd`：`/c/Users/61002/Source/repo/KubePilot`
- `git branch --show-current`：`refactor/go-collector-java-server`
- 最近提交（`git log --oneline -10` 中前 6 条）：
  - `8bdc928 Refactor backend into Go collector and Java Spring Boot server`
  - `602f0dd Add monitoring integration and views`
  - `32d0aea Add workload tracking view and APIs`
  - `954cb57 Add scheduling controls and idempotent deployments`
  - `582cf3c Add deployment operations and audit logging`
  - `6c6f44a Initial commit`
- `git status --short` 统计：**64 行**
  - `53` 项 `D`（删除，均为 `backend/**`、`tests/**`、`pyproject.toml` 旧 Python 文件）
  - `10` 项 `M`（修改）：`.gitignore`、`README.md`、`docs/architecture.md`、`docs/development.md`、`collector/internal/server/server_test.go`、`collector/internal/server/tracking_test.go`、`server/src/main/java/com/kubepilot/server/service/AuditService.java`、`server/src/main/java/com/kubepilot/server/service/WorkloadTrackingService.java`、`server/src/test/java/com/kubepilot/server/service/AuditServiceTest.java`、`server/src/test/java/com/kubepilot/server/service/MonitoringServiceTest.java`
  - `1` 项 `??`：`docs/phase-3.0.3.2-architecture-audit-report.md`

### 0.2 与 Phase 3.0.3.2 报告记录对比

Phase 3.0.3.2 报告记录审查前工作区为 **63 项未提交变更（53 项删除、10 项修改）**。本次开始前核对结果：

| 项目 | 3.0.3.2 记录 | 本次检查 | 结论 |
|---|---|---|---|
| 分支 | `refactor/go-collector-java-server` | 同左 | 一致 |
| 当前提交 | `8bdc928` | 同左 | 一致 |
| 删除（`D`） | 53 项 | 53 项 | 全部仍存在，未恢复/未改动 |
| 修改（`M`） | 10 项 | 10 项（文件名与列表一致） | 全部仍存在，未覆盖 |
| 未跟踪文件 | 0 项（3.0.3.2 报告在审查后生成） | 1 项（3.0.3.2 报告） | 与阶段产物一致 |
| 工作区变更行数总计 | 63 项 | 64 行（63 项既有变更 + 1 个上阶段报告） | 一致，无异常差异 |

本阶段严格遵守保护性边界：

- 未执行 `git reset`、`git clean`、`git checkout`、`git restore` 或任何还原/覆盖/删除既有变更的命令。
- 未提交、未合并、未切换分支。
- 未修改任何已有业务代码、配置、数据库 Schema、Kubernetes RBAC、前端代码或旧文档。

### 0.3 本阶段执行的验证命令

| 命令 | 结果 | 说明 |
|---|---|---|
| `git rev-parse --abbrev-ref HEAD`、`git log --oneline -10`、`git status --short` | 成功 | 见 0.1 |
| `cd server && mvn -o -q test` | 退出码 `0` | surefire 7 个测试类共 **51 个测试，0 failures / 0 errors / 0 skipped**（`ApiContractWebMvcTest=4`、`PrometheusClientTest=7`、`AuditServiceTest=3`、`DeploymentServiceTest=12`、`MonitoringServiceTest=13`、`WorkloadTrackingServiceTest=7`、`DeploymentValidatorTest=5`） |
| `go version` | `go: command not found` | **Go 测试未运行（未验证）**；仓库存在 Go 测试文件但本环境无 Go 工具链 |
| 前端测试/构建 | 未运行 | `frontend/package.json:6-10` 没有 test 脚本；本阶段未执行 `npm ci`/`npm run build`（不改变业务代码） |
| 真实集群/Prometheus/DB 连通性 | 未执行 | 本阶段仅静态审查与单元测试，不连接真实环境 |

> 说明：Maven 测试通过只证明**当前无认证实现的既有行为**与契约测试通过，不代表认证、授权、服务间认证或审计身份改造已验证（这些能力尚未实现）。`server/target/` 构建产物被 `.gitignore` 忽略，不产生 Git 跟踪变更。

---

## 1. 结论摘要

### 1.1 核心结论（按验收要求）

1. **Java `/api/v1/**` 当前全部未受认证与授权保护**：没有 Spring Security 依赖、没有认证过滤器/拦截器、没有登录接口、没有角色/授权注解、不会对未登录请求返回 401。任何能访问 Java 端口的客户端都可以读取集群/节点/Pod/Deployment/审计/监控数据，并在 `WORKLOAD_NAMESPACE`（默认 `kubepilot`）内创建、修改、删除 Deployment。
2. **Go `/internal/v1/**` 当前全部未受认证保护且默认监听 `0.0.0.0:8001`**：任何能访问 Go 端口的客户端可以直接调用 `POST/PATCH/DELETE /internal/v1/deployments`，绕过 Java 的 `DeploymentValidator` 参数校验、`writeNamespaceCheck` 命名空间限制、`Idempotency-Key` 幂等与 `operation_audits` 操作审计。实际影响取决于 Go 使用的 kubeconfig 权限；本地默认回退到用户 kubeconfig 时可能是管理员权限。
3. **Java → Go 无服务身份**：`CollectorClient` 不发送任何凭据，Go 无 TLS、无认证中间件、无来源限制；仓库没有 KubePilot 应用自身的容器部署清单或 NetworkPolicy。
4. **审计操作者仍是固定配置值 `DEV_OPERATOR`**（默认 `local-dev`）：`DeploymentService.idempotentWrite` 使用 `AppProperties.getDevOperator()`，不是真实认证主体；`operation_audits.operator` 无法追溯真实操作者。
5. **没有任何认证、授权、越权或未登录访问测试**：现有 Java 契约测试通过 `MockMvcBuilders.standaloneSetup(...)` 构造，不经过任何安全过滤链；Go 测试也没有认证头。
6. **本阶段交付了可实施的认证授权与边界设计**：详见 `docs/architecture-decisions/ADR-002-authentication-and-service-security.md` 与 `docs/architecture-decisions/ADR-001-kubernetes-resource-event-bus.md`，本阶段未实施代码变更，等待用户确认设计决策。

### 1.2 关键证据索引

| 主题 | 关键证据 |
|---|---|
| Java 无安全依赖 | `server/pom.xml:24-52`（仅 web/jdbc/redis/postgresql/h2/test） |
| Java 无认证/授权组件 | 全仓库检索无 `SecurityFilterChain`/`OncePerRequestFilter`/`HandlerInterceptor`/`@PreAuthorize`/`@Secured`/`Login`；`ServerApplication.java:6-11` 仅 `@SpringBootApplication` |
| Java 写接口 | `DeploymentController.java:52-78`；`DeploymentService.java:61-84,86-167` |
| Java 命名空间限制（唯一业务限制） | `DeploymentService.java:169-173`、`AppProperties.java:35-37` |
| Java 审计固定操作者 | `AppProperties.java:39-41`、`DeploymentService.java:90-91`、`AuditService.java:65-102`、`schema.sql:7` |
| Go 默认监听 | `collector/internal/config/config.go:16-24`、`.env.example:7-8`、`README.md:21` |
| Go 无认证 | `collector/internal/server/server.go:34-44,54-169` |
| Go 写接口 | `server.go:117-150`；`internal/k8s/deployments.go:54-114,116-118,120-202` |
| 无服务间凭据 | `CollectorClient.java:27-39,61-79`、`AppProperties.java:62-72` |
| 无 Kafka | `collector/go.mod:5-9`、`server/pom.xml:24-52`、`deploy/docker-compose.yml:1-27` |
| 无认证测试 | `ApiContractWebMvcTest.java:57-65`；`DeploymentServiceTest.java:38` |
| 无部署/网络策略 | `deploy/` 文件清单无应用 Deployment/Service/Ingress/NetworkPolicy；`docs/architecture.md:107` |

---

## 2. 任务 1：Java 对外 API 安全审查

### 2.1 检查项逐项结论

| 检查项 | 结论 | 证据 |
|---|---|---|
| 是否存在认证机制 | **不存在**。无 Spring Security 依赖、无认证 Filter/Interceptor、无登录/令牌端点、无 `Authorization` 解析；`/api/v1/**` 全部直接进入 Controller | `server/pom.xml:24-52`；`ServerApplication.java:6-11`；`GlobalExceptionHandler.java:21-79`；`frontend/src/api/http.ts:4-8` |
| 是否存在角色授权机制 | **不存在**。无角色定义、无权限注解、无 `SecurityFilterChain`；`WORKLOAD_NAMESPACE` 是全局配置白名单，不等于用户角色授权 | `DeploymentService.java:169-173`；`AppProperties.java:35-37`；全仓库检索无安全注解 |
| 是否存在未认证即可执行写操作的路径 | **存在**。`POST /api/v1/deployments`、`PATCH/DELETE /api/v1/deployments/{namespace}/{name}` 可被任意能访问 Java 端口者调用；唯一限制是命名空间必须等于 `WORKLOAD_NAMESPACE` 与 `Idempotency-Key` 长度 | `DeploymentController.java:52-78`；`DeploymentService.java:61-84,169-173` |
| 是否存在通过不同 Controller 或 Service 绕过权限校验的路径 | **存在结构性风险**。当前写操作只在 `DeploymentController` 暴露，但 `CollectorClient` 作为共享 Bean 暴露通用 `get/post/patch/delete`（`CollectorClient.java:41-59`），任何 Bean/未来 Controller 都可直接调用内部写路径；且 `AuditController` 直接走 `AuditService` 查库、`MonitoringController` 直接走 `MonitoringService`（同时调用 Go 快照与 Prometheus）、`HealthController` 直接访问 DB/Redis，说明**不能靠单个 Controller 注解保护，必须在统一过滤链/方法级做授权**。最大绕过路径是直接访问 Go `:8001`（见第 3 节） | `CollectorClient.java:41-59`；`AuditController.java:29-75`；`MonitoringController.java:27-71`；`KubernetesController.java:27-73`；`HealthController.java:27-64` |
| 是否存在身份信息缺失时仍允许执行敏感操作的情况 | **存在**。没有任何地方要求 `Principal`/`Authentication`；`DeploymentService.idempotentWrite` 无条件使用 `properties.getDevOperator()`，即使请求完全匿名也会写入审计并执行写操作；应用不产生 401 | `DeploymentService.java:86-92`；`AppProperties.java:39-41`；`GlobalExceptionHandler.java:29-79`（无 Authentication 异常处理）；`DeploymentService.java:185-190`（仅透传上游 401） |
| 当前审计 operator 是否仍使用固定值 `DEV_OPERATOR` | **是**。配置键 `DEV_OPERATOR` 默认 `local-dev`，由 `DeploymentService` 传入 `AuditService.acquire` 写入 `operation_audits.operator`；文档也明确说明其仅为标签 | `AppProperties.java:39-41`；`DeploymentService.java:90-91`；`AuditService.java:65-102`；`schema.sql:7`；`.env.example:22`；`README.md:146,193`；`docs/architecture.md:83` |
| 是否有认证、授权、越权和未登录访问测试 | **没有**。现有 51 个 Java 测试不包含 401/403 认证授权测试；`ApiContractWebMvcTest` 使用 standalone MockMvc 不带安全过滤链；`DeploymentServiceTest` mock 了 `getDevOperator()` 返回 `local-dev`；Go 测试也没有认证测试 | `ApiContractWebMvcTest.java:34-65`；`DeploymentServiceTest.java:32-45`；`collector/internal/server/server_test.go:32-55`；Go 测试函数清单（`TestDeploymentGetAndList` 等）均无 Token |

### 2.2 全量接口与真实调用链

所有 Java 对外 API 均以 `/api/v1` 为前缀，成功响应为 `ApiResponse` 四字段信封（`ApiResponse.java:3-14`），异常由 `GlobalExceptionHandler` 统一映射（`GlobalExceptionHandler.java:21-79`）。下表按完整调用链列出：

| 类别 | Method 与路径 | Controller → Service → 下游 | 当前认证/授权 | 是否写操作 |
|---|---|---|---|---|
| Health | `GET /api/v1/health/live` | `HealthController.live()` → 返回内存 `{"status":"ok"}`（`HealthController.java:27-30`） | 无 | 否 |
| Health | `GET /api/v1/health/ready` | `HealthController.ready()` → `AuditService.checkDatabase()` 执行 `SELECT 1`（`AuditService.java:412-414`）+ `RedisConnection.ping()`（`HealthController.java:32-64`） | 无 | 否（只读探测） |
| Kubernetes | `GET /api/v1/kubernetes/cluster` | `KubernetesController.cluster()` → `CollectorClient.get("/internal/v1/cluster")` → Go `Server.handleInternal` → `k8s.Service.Cluster`（节点 List + `Discovery.ServerVersion`） | 无 | 否 |
| Kubernetes | `GET /api/v1/kubernetes/nodes` | `KubernetesController.nodes()` → `CollectorClient.get("/internal/v1/nodes")` → Go `ListNodes` → `Nodes().List` | 无 | 否 |
| Kubernetes | `GET /api/v1/kubernetes/pods` | `KubernetesController.pods()` → 参数校验（limit 1..500）→ `CollectorClient.get("/internal/v1/pods", query)` → Go `ListPods` → `Pods(ns).List` | 无 | 否 |
| Kubernetes | `GET /api/v1/nodes/{name}/taints` | `KubernetesController.nodeTaints()` → URL 编码 name → `CollectorClient.get("/internal/v1/nodes/{name}/taints")` → Go `GetNodeTaints` | 无 | 否 |
| Deployment 读 | `GET /api/v1/deployments` | `DeploymentController.list()` → `DeploymentService.list()` → `CollectorClient.get("/internal/v1/deployments")` → Go `ListDeployments` | 无 | 否 |
| Deployment 读 | `GET /api/v1/deployments/{namespace}/{name}` | `DeploymentController.get()` → `DeploymentService.get()` → `CollectorClient.get("/internal/v1/deployments/{ns}/{name}")` → Go `GetDeployment` | 无 | 否 |
| Deployment 读 | `GET /api/v1/deployments/{namespace}/{name}/tracking` | `DeploymentController.tracking()` → `DeploymentService.tracking()` → `WorkloadTrackingService.getTracking()` → `CollectorClient.get(".../tracking-snapshot")` → Go `GetTrackingSnapshot`（List RS/Pod/Node/Event） | 无 | 否 |
| Deployment 写 | `POST /api/v1/deployments` | `DeploymentController.create()` → `DeploymentService.create()` → `DeploymentValidator.validateCreate()` → `writeNamespaceCheck()` → `idempotentWrite()` → `AuditService.acquire()` + `CollectorClient.post("/internal/v1/deployments")` → Go `CreateDeployment` | 无（仅 `Idempotency-Key` 长度、`WORKLOAD_NAMESPACE` 限制） | **是** |
| Deployment 写 | `PATCH /api/v1/deployments/{namespace}/{name}` | `DeploymentController.patch()` → `DeploymentService.patch()` → `DeploymentValidator.validateUpdate()` → `writeNamespaceCheck()` → `idempotentWrite()` → `AuditService.acquire()` + `CollectorClient.patch(...)` → Go `PatchDeployment`（RV 比对 + Strategic Merge Patch） | 无（仅 `Idempotency-Key`、`resource_version`、`WORKLOAD_NAMESPACE` 限制） | **是** |
| Deployment 写 | `DELETE /api/v1/deployments/{namespace}/{name}` | `DeploymentController.delete()` → `DeploymentService.delete()` → `writeNamespaceCheck()` → `idempotentWrite()` → `AuditService.acquire()` + `CollectorClient.delete(...)` → Go `DeleteDeployment` | 无（仅 `Idempotency-Key`、`WORKLOAD_NAMESPACE` 限制） | **是** |
| 审计查询 | `GET /api/v1/audits` | `AuditController.list()` → `AuditService.list()` → `JdbcTemplate` 查询 `operation_audits`（分页、过滤） | 无 | 否 |
| 审计查询 | `GET /api/v1/audits/request-status?request_id=...` | `AuditController.requestStatus()` → `AuditService.getRequestStatus()` → 查 `operation_audits` | 无 | 否 |
| 审计查询 | `GET /api/v1/audits/{audit_id}` | `AuditController.detail()` → `AuditService.getAudit()` → 查 `operation_audits` | 无 | 否 |
| Monitoring | `GET /api/v1/monitoring/cluster/overview` | `MonitoringController.clusterOverview()` → `MonitoringService.clusterOverview()` → `CollectorClient.get("/internal/v1/cluster/overview-snapshot")` + `PrometheusClient.query(...)` | 无 | 否 |
| Monitoring | `GET /api/v1/monitoring/nodes/{node_name}` | `MonitoringService.nodeMonitoring()` → Go node snapshot + Prometheus query/query_range | 无 | 否 |
| Monitoring | `GET /api/v1/monitoring/pods/{namespace}/{pod_name}` | `MonitoringService.podMonitoring()` → Go pod snapshot + Prometheus query | 无 | 否 |
| Monitoring | `GET /api/v1/monitoring/deployments/{namespace}/{deployment_name}` | `MonitoringService.deploymentMonitoring()` → Go tracking-snapshot + Prometheus query/query_range | 无 | 否 |
| Monitoring | `GET /api/v1/monitoring/query` | `MonitoringService.queryHistory()` → Prometheus query_range（deployment 指标先经 Go tracking-snapshot 取归属 Pod） | 无 | 否 |

补充：

- 所有 Java Controller 均未接收 `Principal`、`Authentication`、`@RequestHeader("Authorization")` 或会话参数（`DeploymentController.java:31-78`、`KubernetesController.java:27-73`、`AuditController.java:29-75`、`MonitoringController.java:27-71`、`HealthController.java:27-64`）。
- 前端 `frontend/src/api/http.ts:4-8` 只设置 `Accept` 头，没有 `Authorization` 注入；`frontend/src/router/index.ts:9-32` 无路由守卫；`frontend/src/layouts/AppLayout.vue:37` 账户信息是静态展示。
- `GlobalExceptionHandler` 没有处理认证/授权异常（`GlobalExceptionHandler.java:21-79` 仅处理 `ApiException`、校验异常、K8s/Prometheus 异常、405/404/未知异常），说明当前不存在认证失败路径。

### 2.3 Deployment 写操作完整调用链

以 `POST /api/v1/deployments` 为例（`PATCH`/`DELETE` 共享同一幂等审计骨架）：

```text
1. 浏览器 Vue
   frontend/src/api/operations.ts: createDeployment()/updateDeployment()/deleteDeployment()
   → Axios baseURL '/api/v1'、仅带 Idempotency-Key（frontend/src/api/http.ts:4-8）
   → Vite dev proxy /api → http://localhost:8000（frontend/vite.config.ts:6-14）
   （无登录页、无 Authorization 头、无路由守卫）

2. Java Controller
   DeploymentController.create() / patch() / delete()   （DeploymentController.java:52-78）
   - 仅检查 Idempotency-Key 非空且长度 1..128（checkIdempotencyKey, 80-84）
   - 无任何认证/角色/身份参数

3. Java Service：校验与命名空间限制
   DeploymentService.create()
   → DeploymentValidator.validateCreate(body)           （DeploymentValidator.java:28-51）
   → DeploymentService.writeNamespaceCheck(namespace)   （DeploymentService.java:169-173）
       仅比较 namespace == properties.getWorkloadNamespace()（默认 "kubepilot"，AppProperties.java:35-37）
   DeploymentService.patch()
   → DeploymentValidator.validateUpdate(body)           （DeploymentValidator.java:59-121）
   → writeNamespaceCheck(namespace)
   DeploymentService.delete()
   → writeNamespaceCheck(namespace)

4. Java Service：审计与幂等
   DeploymentService.idempotentWrite()                  （DeploymentService.java:86-167）
   → AuditService.acquire(requestId, action, name, namespace,
         properties.getDevOperator(), requestData)       （DeploymentService.java:90-91）
     · operator = AppProperties.getDevOperator() = 环境变量 DEV_OPERATOR（默认 "local-dev"）
       （AppProperties.java:39-41；.env.example:22）
     · ActiveRecord: INSERT operation_audits(status=PENDING, request_id UNIQUE, request_fingerprint=...)
       （AuditService.java:65-102；schema.sql:1-19）
     · fingerprint 包含 action/resource_name/namespace/operator/request_data 的 SHA-256
       （AuditService.java:284-301）
   → operation.get()

5. Java → Go 同步 HTTP（无服务身份）
   CollectorClient.post("/internal/v1/deployments", requestData)  （CollectorClient.java:49-51）
   → exchange(): 仅设置 Accept / Content-Type；无 Token、无 mTLS、无签名
     （CollectorClient.java:61-79）
   → HttpClient 超时：connect 5s / read 30s（AppProperties.java:66-72；CollectorClient.java:34-38）

6. Go Collector HTTP 入口（无认证、默认 0.0.0.0:8001）
   collector/cmd/collector/main.go:24-29：net.JoinHostPort(0.0.0.0, 8001)，ListenAndServe() 无 TLS
   → Server.ServeHTTP()                                  （collector/internal/server/server.go:34-44）
   → handleInternal(): 按 method + path 匹配，无任何认证中间件
        （server.go:54-169）
   → routes POST /internal/v1/deployments               （server.go:117-130）
        → k8s.Service.CreateDeployment()                （collector/internal/k8s/deployments.go:54-114）
        → client-go AppsV1().Deployments(ns).Create()

7. Kubernetes API Server
   → 按 Go 使用的 kubeconfig/ServiceAccount 权限执行。
     受限 RBAC（deploy/rbac/kubepilot-api.yaml:54-65）仅允许 kubepilot namespace 写 Deployment；
     若 Go 使用默认 ~/.kube/config 或高权限凭据，写范围可能扩大
     （collector/internal/k8s/service.go:68-102）。

8. 审计收尾
   → AuditService.finish(audit, SUCCESS/FAILED/UNKNOWN, ...)（AuditService.java:104-125）
   → DeploymentService 根据异常类型映射 HTTP 状态（DeploymentService.java:111-165,185-190）
   → 无真实用户身份进入审计 operator；匿名请求同样可执行该链路。
```

关键结论：

- 这条链路中**唯一与身份/权限相关的点是 `WORKLOAD_NAMESPACE` 字符串比较**（`DeploymentService.java:169-173`），它限制的是命名空间而非用户角色；任何匿名用户都可以在 `kubepilot` 命名空间执行 `POST/PATCH/DELETE`。
- 写操作完整依赖 `Idempotency-Key`/`resource_version`/审计，但这些是**幂等与一致性机制**，不是认证或授权（`DeploymentController.java:52-78`、`DeploymentService.java:86-167`、`DeploymentValidator.java:59-121`）。
- `AuditService.toAuditInfo` 返回 `operator`（`AuditService.java:232-247`），所以审计页展示的仍是 `DEV_OPERATOR`/`local-dev`，不能追溯到真实操作者。

### 2.4 绕过路径分析（不只依赖 Controller 注解）

即使未来仅在 `DeploymentController` 上添加权限注解，仍存在以下绕过/漏保护路径：

1. **直接调用 Go 内部接口**：不经过 Java，直接 `POST/PATCH/DELETE http://<go-host>:8001/internal/v1/deployments...`。Go 不执行 Java 校验/命名空间限制/审计/幂等（`server.go:117-150`、`k8s/deployments.go:54-202`）。
2. **通过其他 Java Controller/Service 的独立数据路径**：
   - `AuditController` 直接调用 `AuditService` 访问 PostgreSQL，不经过 `DeploymentService`（`AuditController.java:25-75`）。
   - `MonitoringController` 直接调用 `MonitoringService`（同时调用 Go 快照和 Prometheus），不经过 `DeploymentService`（`MonitoringController.java:20-71`）。
   - `KubernetesController` 直接持有 `CollectorClient`（`KubernetesController.java:20-73`）。
   - `HealthController` 直接访问 DB 和 Redis（`HealthController.java:19-64`）。
   如果只在某个 Controller 加注解，其他 Controller 仍然暴露读数据和内部快照。
3. **共享通用客户端**：`CollectorClient` 是一个 `@Component`，公开 `get/post/patch/delete` 方法（`CollectorClient.java:20-59`），没有“只读客户端/写客户端”隔离；未来任何新 Service/Controller 注入它即可调用 Go 写接口。建议在实现阶段拆分只读/写客户端或只暴露受限方法，但根本保护必须在 Go 侧认证 + Java 统一过滤链/方法级授权。
4. **Health 依赖探测**：`/api/v1/health/ready` 未认证即返回数据库/Redis 依赖状态（`HealthController.java:32-64`），可被用于探测内部依赖可用性。
5. **CORS 不是认证**：`AppConfig.corsConfigurer` 虽然限制了允许的来源（默认 `http://localhost:5173`，`AppProperties.java:43-48`、`AppConfig.java:30-42`），但 CORS 只约束浏览器的跨域读取，不能阻止 curl、服务端请求或同源 XSS 调用。

### 2.5 审计 operator 现状

- `DEV_OPERATOR` 读取：`AppProperties.getDevOperator()` → `get("DEV_OPERATOR", "local-dev")`（`server/src/main/java/com/kubepilot/server/config/AppProperties.java:39-41`）。
- 写入点：`DeploymentService.idempotentWrite` 将 `properties.getDevOperator()` 作为 `operator` 传给 `AuditService.acquire`（`DeploymentService.java:86-92`）。
- 存储：`operation_audits.operator VARCHAR(255) NOT NULL`（`server/src/main/resources/schema.sql:7`）；`AuditService.acquire` 将其写入（`AuditService.java:73-90`）。
- 幂等指纹：`AuditService.fingerprint(action, resourceName, namespace, operator, requestData)` 将 `operator` 纳入 SHA-256（`AuditService.java:284-291`）。
- 查询暴露：`AuditService.toAuditInfo` 返回 `operator`（`AuditService.java:232-247`）；`toStatusInfo` 未返回 `operator`（`AuditService.java:249-263`）。
- 文档：`.env.example:22` 默认 `DEV_OPERATOR=local-dev`；`README.md:146` 说明“审计记录中的操作人标识（非身份认证）”；`README.md:193` 说明当前没有用户认证；`docs/architecture.md:83` 说明其只是配置标签；`docs/development.md:115,186` 同样说明不是认证。
- 测试：`DeploymentServiceTest.java:38` 直接 `when(properties.getDevOperator()).thenReturn("local-dev")`，没有真实身份对象。

**结论**：审计 operator 当前仍使用固定配置值 `DEV_OPERATOR`，不是从请求认证主体提取；在生产中无法满足“保存真实操作者”的要求。改造方案见第 4.7 节与 ADR-002 第 6 节。

### 2.6 认证 / 授权 / 越权 / 未登录访问测试现状

- **没有认证/授权/越权/未登录测试**：全仓库无 401 测试、无 `@WithMockUser`/`spring-security-test` 依赖、无角色/权限断言、无“匿名写 Deployment 被拒绝”测试。
- `ApiContractWebMvcTest.java:57-65` 通过 `MockMvcBuilders.standaloneSetup(...)` 直接注册 Controller 与 `GlobalExceptionHandler`，**完全不经过任何 Servlet Filter/SecurityFilterChain**；其 4 个测试只验证响应契约/校验/错误码（`ApiContractWebMvcTest.java:68-202`）。
- 现有测试中与 403 相关的只有：
  - `ApiContractWebMvcTest.java:131-142`：mock `CollectorClient` 抛出上游 `KubernetesRequestException(403, false)`，验证 K8s 403 透传，不是应用授权测试。
  - `DeploymentServiceTest.java:99`：`foreignNamespaceRejectedBeforeAudit` 测试命名空间白名单，不是用户/角色授权测试。
- Go 测试：`collector/internal/server/server_test.go:32-55` 的 `newTestServer`/`doReq` 不设置任何认证头；`deployments_test.go` 中 `TestCreateDeploymentBody`、`TestPatchDeploymentConflictAndExplicitFields`、`TestDeleteDeployment` 等直接请求路由（`deployments_test.go:145,254,311,384,409`），无认证测试。
- 前端：`frontend/package.json:6-10` 无测试脚本；无登录/权限相关测试。

**测试状态标注：未验证（尚未实现认证授权能力，现有测试不能证明安全性）。**

### 2.7 API 权限矩阵

| 接口类型 | 是否需要认证 | 建议角色 | 是否涉及写操作 |
|---|---|---|---|
| Kubernetes 查询（`/api/v1/kubernetes/**`、`/api/v1/nodes/**`） | 是 | `VIEWER` / `OPERATOR` / `ADMIN` | 否 |
| Deployment 读（`GET /api/v1/deployments`、`GET .../{ns}/{name}`、`GET .../tracking`） | 是 | `VIEWER` / `OPERATOR` / `ADMIN` | 否 |
| Deployment 写操作（`POST /api/v1/deployments`、`PATCH/DELETE .../{ns}/{name}`） | 是 | `OPERATOR` / `ADMIN`（且 namespace 必须为 `WORKLOAD_NAMESPACE`） | 是 |
| 审计查询（`GET /api/v1/audits/**`） | 是 | `OPERATOR` / `ADMIN`（可选独立 `AUDITOR`） | 否 |
| Monitoring 查询（`GET /api/v1/monitoring/**`） | 是 | `VIEWER` / `OPERATOR` / `ADMIN` | 否 |
| Health（`GET /api/v1/health/live`、`GET /api/v1/health/ready`） | 单独评估（探针可匿名但最小化响应/限制内部访问） | 单独评估（非业务角色） | 否 |

> 当前实际状态：上述所有接口当前均无认证（`当前实际：无`）；`OPERATOR`/`ADMIN`/`VIEWER` 为建议目标模型，尚未实现。详细角色、权限与方案的比较见第 4 节及 ADR-002。

### 2.8 逐接口建议授权规则（实现阶段参考）

| 路径模式 | 允许的 HTTP 方法 | 建议授权 |
|---|---|---|
| `/api/v1/health/live` | GET | 匿名或仅探针网络；最小响应 |
| `/api/v1/health/ready` | GET | 建议最小响应并限制内部访问；若匿名，不返回依赖拓扑细节 |
| `/api/v1/kubernetes/**` | GET | `hasAnyRole('VIEWER','OPERATOR','ADMIN')` |
| `/api/v1/nodes/**` | GET | `hasAnyRole('VIEWER','OPERATOR','ADMIN')` |
| `/api/v1/deployments/**` | GET | `hasAnyRole('VIEWER','OPERATOR','ADMIN')` |
| `/api/v1/deployments` | POST | `hasAnyRole('OPERATOR','ADMIN')` + 业务层命名空间校验 |
| `/api/v1/deployments/{namespace}/{name}` | PATCH、DELETE | `hasAnyRole('OPERATOR','ADMIN')` + 业务层命名空间校验 |
| `/api/v1/audits/**` | GET | `hasAnyRole('OPERATOR','ADMIN')`（或 `AUDITOR`） |
| `/api/v1/monitoring/**` | GET | `hasAnyRole('VIEWER','OPERATOR','ADMIN')` |
| 其他未定义 `/api/v1/**` | 任意 | 默认拒绝（未认证 401，已认证无权限 403） |

---

## 3. 任务 2：Go 内部接口安全审查

### 3.1 检查项逐项结论

| 检查项 | 结论 | 证据 |
|---|---|---|
| 1. Go 是否仍默认监听 `0.0.0.0:8001` | **是**。`Config.Load()` 中 `Host` 默认 `0.0.0.0`、`Port` 默认 `8001`；`.env.example` 与 README 也以 `0.0.0.0:8001` 为默认；`main.go` 用 `net.JoinHostPort(cfg.Host, cfg.Port)` 监听且无 TLS | `collector/internal/config/config.go:16-24`（19-20 行）；`.env.example:7-8`；`README.md:21,100,139`；`collector/cmd/collector/main.go:24-29` |
| 2. Go 内部接口是否存在认证 | **不存在**。`Server.ServeHTTP` / `handleInternal` 没有任何认证中间件、Header 校验、Token、mTLS、IP 白名单；`/healthz`、`/internal/v1/healthz` 与所有 `/internal/v1/**` 均直接路由 | `collector/internal/server/server.go:34-44,46-52,54-169`；`collector/cmd/collector/main.go:20-29` |
| 3. 未认证客户端能否直接调用 Deployment 写接口 | **能**。路由直接公开：`POST /internal/v1/deployments`、`PATCH /internal/v1/deployments/{namespace}/{name}`、`DELETE /internal/v1/deployments/{namespace}/{name}`；Go 测试也是无认证直接调用 | `server.go:117-150`；`collector/internal/k8s/deployments.go:54-114,116-118,120-202`；`collector/internal/server/deployments_test.go:145,254,311,384,409` |
| 4. 是否存在绕过 Java 参数校验、权限检查和操作审计的路径 | **存在且直接可利用**：任何能连到 Go `:8001` 的客户端都可直接调用写接口。绕过内容见 3.2；K8s RBAC 只在凭据层面提供最后一道限制，且本地可能回退到管理员 kubeconfig | `collector/internal/server/server.go:117-150`；`collector/internal/k8s/deployments.go:54-202`；`collector/internal/k8s/service.go:68-102,140-146`；`deploy/rbac/kubepilot-api.yaml:54-65` |
| 5. Java 与 Go 之间是否有服务身份认证 | **没有**。`CollectorClient` 只设置 `Accept`/`Content-Type`，无 Token/证书/签名；Go 也不读取任何调用方身份配置 | `CollectorClient.java:27-39,61-79`；`AppProperties.java:62-72`；`collector/internal/config/config.go:9-24` |
| 6. Go 服务是否可以通过网络策略、容器网络或其他机制限制访问范围 | **当前仓库无法落地**：无 Dockerfile、无 KubePilot 应用 K8s Deployment/Service/Ingress/NetworkPolicy、无 Helm chart；`deploy/docker-compose.yml:1-27` 只有 postgres/redis 且端口发布到宿主机；Go 作为宿主机进程暴露在 `0.0.0.0:8001`。Kubernetes 中目前仅存在目标集群 RBAC 配置（`deploy/rbac/kubepilot-api.yaml`），不是 KubePilot 自身部署清单 | `deploy/docker-compose.yml:1-27`；`deploy/` 文件清单（无 NetworkPolicy/应用 Service）；`docs/architecture.md:107`；`collector/internal/config/config.go:19-20` |

### 3.2 未认证写接口与“绕过 Java”的完整路径

**攻击/绕过路径（当前代码真实可行）：**

```text
客户端（任意能访问 Go:8001 的进程/主机/容器）
  → TCP:8001（默认 0.0.0.0 暴露；无 TLS）
  → Go Server.ServeHTTP（无认证）
  → handleInternal 路由匹配：
       POST   /internal/v1/deployments
       PATCH  /internal/v1/deployments/{namespace}/{name}
       DELETE /internal/v1/deployments/{namespace}/{name}
  → k8s.Service.CreateDeployment / PatchDeployment / DeleteDeployment
  → client-go → Kubernetes API Server
```

**绕过内容对比：**

| Java 侧控制（`DeploymentService`） | 直接调用 Go 是否绕过 | 说明 |
|---|---|---|
| `DeploymentValidator.validateCreate` / `validateUpdate`（名称、镜像、资源量、labels、scheduling 约束、允许字段） | **绕过** | Go 只校验 JSON 结构、`resource_version` 必须存在且为字符串、Create 时解析 Quantity；不执行 Java 的完整字段/调度约束校验（`collector/internal/server/server.go:117-143`、`collector/internal/k8s/deployments.go:54-114,120-202`） |
| `writeNamespaceCheck`（必须等于 `WORKLOAD_NAMESPACE`） | **绕过** | Go 的 `CreateDeployment` 直接使用请求体 `req.Namespace`；`PatchDeployment`/`DeleteDeployment` 直接使用路径 `namespace`，均无白名单检查（`deployments.go:54-118`） |
| `Idempotency-Key` 与 `operation_audits` 幂等 | **绕过** | Go 不接收/校验 `Idempotency-Key`，不访问 PostgreSQL，不写审计（`server.go:117-150`、`go.mod:5-9`） |
| `AuditService.acquire/finish` 操作审计与状态机 | **绕过** | 直接写 Go 不会产生任何 `operation_audits` 记录 |
| 请求体限制 4MB / JSON 解析 | Go 有部分 | Go 对 POST/PATCH 使用 `io.LimitReader(r.Body, 4<<20)`（`server.go:118,136`），但不等于业务校验 |
| 乐观并发控制 | Go 有部分 | `PatchDeployment` 先 Get 比较 `resource_version`，不一致返回 409（`deployments.go:134-140`），并带 `metadata.resourceVersion` 发 Strategic Merge Patch（`deployments.go:187-196`）；仍不能替代身份与审计 |

**底层 Kubernetes RBAC 的限制与边界：**

- 若 Go 使用 `scripts/configure-kubepilot-credentials.sh` 生成的受限 kubeconfig（`KUBECONFIG=/.../kubepilot-api.conf`、`K8S_CONTEXT=kubepilot-api`）：
  - ClusterRole 只授予 nodes/pods/events、deployments/replicasets 的 `get/list/watch`（`deploy/rbac/kubepilot-api.yaml:23-37`）；
  - Role/RoleBinding 仅在 `kubepilot` 命名空间授予 deployments 的 `create/patch/update/delete`（`deploy/rbac/kubepilot-api.yaml:54-80`）；
  - Kubernetes API Server 会拒绝跨 namespace 的写请求（403）。
- 但 Go 的 `Provider.build` 在未设置 `KUBECONFIG`/`K8S_CONTEXT` 时，先尝试 `rest.InClusterConfig()`，失败后回退到默认 kubeconfig（`collector/internal/k8s/service.go:68-102`，默认路径 `~/.kube/config`，见 `140-146`）。本地开发者常用的 `kind-kubepilot` 默认 context 可能是管理员权限；在这种运行方式下，直接调用 Go 写接口可以跨 namespace 操作，完全脱离 RBAC 的命名空间写限制。
- 因此，**Kubernetes RBAC 是最后一道防线，不是 Java → Go 认证或操作审计的替代品**。

### 3.3 Java 与 Go 之间身份及网络边界现状

- `CollectorClient` 构造函数只配置 `baseUrl`、连接/读超时与 HTTP/1.1（`CollectorClient.java:27-39`）；`exchange()` 中只添加 `Accept`、`Content-Type`（`CollectorClient.java:61-79`）。
- `AppProperties` 只有 `COLLECTOR_BASE_URL`、`COLLECTOR_CONNECT_TIMEOUT`、`COLLECTOR_READ_TIMEOUT`（`AppProperties.java:62-72`），无 Token/证书/服务身份配置。
- Go 配置 `collector/internal/config/config.go:9-14` 只有 `Host`、`Port`、`Kubeconfig`、`K8SContext`，没有认证配置。
- `collector/cmd/collector/main.go:25-29` 的 `http.Server` 只设置 `ReadHeaderTimeout: 10s`，无 TLS 配置、无认证 Handler 包装。
- 网络隔离现状：
  - 本地：Java/Go 均为宿主机进程；Go 监听 `0.0.0.0:8001`，同局域网可访问；Java 监听 `0.0.0.0:8000`（`application.yml:14-16`）；Vite 监听 `0.0.0.0:5173`（`frontend/vite.config.ts:6-14`）。
  - Docker：`deploy/docker-compose.yml:1-27` 只有 postgres/redis，未容器化 Java/Go；数据库/Redis 端口直接发布到宿主机。
  - Kubernetes：仓库没有 KubePilot 自身 Deployment/Service/NetworkPolicy/Helm（`docs/architecture.md:107`）；`deploy/rbac/kubepilot-api.yaml` 只是 Go 访问目标集群的 ServiceAccount/RBAC 定义，不是应用部署与网络隔离。
- Go 与 Java 均无 TLS：Go 无 `ListenAndServeTLS`（`main.go:25-29`），Java `application.yml` 无 `server.ssl` 配置。即使未来加入 Bearer Token，非回环网络也会明文传输 Token。

### 3.4 可实施的服务间认证方案（摘要；完整设计见 ADR-002 第 5 节）

不能简单把 Go 监听地址改成 `127.0.0.1` 就宣称解决：Docker 跨容器、Kubernetes Pod 网络无法共享 loopback；同机其他进程/用户仍可访问 loopback；且 loopback 不提供调用者身份与审计。推荐分阶段：

**阶段 1（建议随下一阶段实施）：共享密钥 Token + 本地回环 + Go 命名空间护栏**

- 新增 `COLLECTOR_SERVICE_TOKEN`（至少 32 字节随机值，`openssl rand -hex 32` 生成）：
  - Java `CollectorClient` 为所有 `/internal/v1/**` 请求附加 `Authorization: Bearer <token>`；
  - Go 在 `internal/server` 入口增加认证中间件：除最小 `/healthz` 外，`/internal/v1/**` 全部要求正确 Token；常量时间比较；缺失/错误返回 401；不记录 Token；支持双 Token 轮换窗口；
  - Go 与 Java 启动时若缺少 Token 配置则 **fail-closed**（拒绝启动或拒绝所有内部请求，不允许静默匿名）；`.env.example` 只放空占位符，不放默认值；
  - 本地开发：`COLLECTOR_HOST` 默认改为 `127.0.0.1`（当前默认 `0.0.0.0`，`config.go:19`），`.env.example`/README/docs 同步说明；Java `COLLECTOR_BASE_URL=http://127.0.0.1:8001`；
  - Go 在 Create/Patch/Delete 入口增加命名空间护栏（读取 `WORKLOAD_NAMESPACE`，不匹配返回 403），避免只依赖 Java；
  - 测试：Go 无 Token/错 Token/正确 Token、写命名空间拒绝；Java 断言 Token 头与缺失配置失败。

**阶段 2（生产 Kubernetes / Docker 网络）：mTLS + NetworkPolicy + 最小权限**

- 内部 CA 签发证书；Go 校验客户端证书（Java 的 SAN/SPIFFE ID），Java 校验 Go 服务端证书与 CA，不关闭证书校验；强制 TLS 1.2+；证书轮换（cert-manager 或运维 PKI 为未来部署前置条件，当前未安装，不假设已存在）。
- Kubernetes：Go 用 ClusterIP Service（禁止 NodePort/LoadBalancer/Ingress 暴露），NetworkPolicy 默认拒绝、仅允许 Java Pod 访问 Go 8001；Java 出站限定必要目标；新增 KubePilot 应用 Deployment/Service/NetworkPolicy 清单需后续阶段与用户确认（本阶段不创建）。
- Docker：内部 bridge 网络，不发布 Go 8001 到宿主机；容器内显式 `COLLECTOR_HOST=0.0.0.0`（容器内监听所有网卡是容器网络模型需要，不是暴露给宿主机）。
- Go 使用受限 ServiceAccount/kubeconfig（`deploy/rbac/kubepilot-api.yaml`）；生产可进一步拆分只读/写入 ServiceAccount（需单独 RBAC 变更确认）。
- `/healthz` 保持最小存活响应；内部业务健康检查纳入认证范围。

---

## 4. 任务 3：认证与授权方案设计

### 4.1 当前项目约束

- **没有身份提供方**：仓库无 OIDC/Keycloak/LDAP 配置、无用户/角色表、无 Spring Security、无登录页；不能虚构已有外部认证服务。
- **已有基础设施**：PostgreSQL 16（当前仅 `operation_audits` 表，`schema.sql:1-19`；`AppConfig` 使用 HikariCP 手工建 DataSource，`AppConfig.java:44-83`）；Redis 仅用于健康检查（`HealthController.java:32-64`）；Java 21 / Spring Boot 3.3.5（`server/pom.xml:20-22,6-12`）；前端 Vue 3 + Axios（`frontend/package.json:11-26`、`frontend/src/api/http.ts:1-8`）。
- **当前没有 KubePilot 容器化/K8s 部署清单**（`docs/architecture.md:107`），本地为宿主机进程与 Vite 开发服务器；kind 集群只是目标被管理集群。
- **`APP_ENV` 未接入代码**：仅 `.env.example:2` 有 `APP_ENV=development`；Java 与 Go 代码均不读取它，无法区分开发/生产配置；也没有生产 profile 校验。

### 4.2 方案比较

| 方案 | 身份签发/验证 | 优点 | 缺点 / 当前项目适用性 |
|---|---|---|---|
| A. 外部 OIDC / OAuth2 身份提供方 | 外部 IdP（如企业 SSO/Keycloak/Dex；**当前不存在**）签发 JWT；Java Spring Security OAuth2 Resource Server 通过 issuer/JWKS 验证；前端 Authorization Code + PKCE | 成熟、支持 SSO/MFA、集中账号管理；生产长期最佳 | 需要部署/对接外部 IdP；当前仓库无 IdP、无账号目录、无部署网络；不能作为当前唯一立即落地路径；若用户现有 IdP 可采用 |
| B. Java 自包含账号 + JWT Resource Server（推荐基线） | Java `AuthService` 使用 RS256/EdDSA 签发短期 JWT；PostgreSQL 存用户与角色（Argon2id/BCrypt 密码哈希）；Java Resource Server 验证 JWT | 不依赖外部服务，可在当前项目完整实施；复用 PostgreSQL；接口/角色模型可平滑切换外部 OIDC | 需新增账号表与登录接口、前端登录/令牌管理；需实现密码策略、登录限流、密钥轮换与安全评审；需用户批准 Schema 变更 |
| C. 开发阶段受控认证适配 | 仅开发环境使用 `.env` 显式配置的受控开发用户；Java dev auth adapter 签发短时 JWT（无默认账号/默认密码） | 本地开发简单，不依赖真实 IdP；与 B/A 共用同一 Spring Security 验证链与权限模型 | 仅限开发；生产必须禁用；不能默认放行；需显式配置，不配置则无法登录但接口仍返回 401 |

**推荐**：**B 作为当前项目的可实施认证基线，C 作为与 B 共用同一认证链的本地开发模式**。若用户确认已有/计划部署外部 OIDC，则选 A 并用同一 Resource Server + 角色映射，只是令牌签发方改为外部 IdP。推荐理由：

- 当前无外部 IdP，B 不需要虚构或额外部署服务，能立即落地且可测试；
- 复用已有 PostgreSQL 与 Spring Boot，不引入新中间件；
- 未来接 OIDC 时，只需将 `AuthService` 签发切换为外部 issuer/JWKS 配置并把前端登录改为 OIDC，权限模型、过滤链、审计身份与测试保持兼容；
- 安全责任明确：密码哈希、登录限流、JWT 签名密钥管理、账号生命周期都在 Java 与数据库内闭环管理。

### 4.3 推荐方案的关键流程

1. **用户身份签发与验证**（方案 B）：
   - 账号存储：新增 PostgreSQL 表（建议 `auth_users`、`auth_user_roles`；本阶段不改 Schema，需用户确认后实施）。字段至少包含用户 ID（UUID）、用户名（唯一）、密码哈希、显示名、启用状态、角色、创建/更新时间；**无默认账号/默认密码**。
   - 密码：Argon2id（首选）或 Spring Security `PasswordEncoder` 支持的 BCrypt；禁止明文、可逆加密或弱哈希；登录接口加限流/锁定策略（例如按用户名+IP 计数）。
   - 令牌：`AuthService` 使用服务端私钥签发短时 JWT（访问令牌建议 15 分钟），包含 `sub`、`name`/`preferred_username`、`roles`、`iss`、`aud`、`iat`、`exp`、`jti`；私钥来自环境变量/Secret（开发为本地 `.env`），不写日志、不入库、不入 Git。刷新令牌/会话建议 `HttpOnly + Secure + SameSite` Cookie 并支持轮换/撤销。具体刷新机制在实现阶段评审确认。
   - 验证：Spring Security `oauth2ResourceServer().jwt()` 验证签名、issuer、audience、时间窗口与算法（固定允许算法，拒绝 `none`/非预期算法）；`roles` claim 映射为 `ROLE_VIEWER`/`ROLE_OPERATOR`/`ROLE_ADMIN`；未知/缺失角色默认无权限。
2. **Java 如何识别用户身份**：
   - 所有 `/api/v1/**` 走统一 `SecurityFilterChain`，默认 `authenticated()`；仅按确认后的健康探针策略放行；未认证返回 **401 统一信封**，已认证无角色返回 **403 统一信封**（需在 `GlobalExceptionHandler`/`AuthenticationEntryPoint`/`AccessDeniedHandler` 中按 `ApiResponse` 四字段输出，不改现有成功响应契约）。
   - 通过 `SecurityContextHolder` 提取 `Authentication`；新增 `ActorProvider` 统一生成不可变 `Actor`（`subject`、`issuer`、`username`、`roles`、`authMethod`）供 Service 与审计使用。
   - 不在 Controller 手工拼接身份，不允许从请求头自定义用户字段（如 `X-User`）替代认证。
3. **角色映射**：见 2.7/2.8 与 ADR-002 4.3；建议 `VIEWER`（只读，不可读审计）、`OPERATOR`（读 + Deployment 写 + 审计查看）、`ADMIN`（全权限，未来账号管理）。是否允许 `VIEWER` 读审计、是否需要独立 `AUDITOR` 需用户确认。
4. **哪些 API 需要哪些权限**：见 2.7/2.8 权限矩阵；实现时同时使用 URL 级与方法级校验，Service 层继续做命名空间/参数校验，业务层不信任前端。
5. **Java 如何安全调用 Go**：见第 3.4 节与 ADR-002 第 5 节：阶段 1 Bearer Token + 本地回环 + Go 命名空间护栏；阶段 2 K8s mTLS + NetworkPolicy；`CollectorClient` 统一注入凭据，日志脱敏；Go 对 `/internal/v1/**` 强制认证。
6. **Go 如何验证调用者身份**：阶段 1 用常量时间 Token 比对（可加双 Token 轮换）；阶段 2 用 mTLS 客户端证书 SAN/SPIFFE ID 校验 + CA 验证；认证失败返回 401/403 并记录安全日志（不打印 Token/证书私钥）；内部写接口额外校验 `WORKLOAD_NAMESPACE`。
7. **审计如何保存真实操作者**：见第 4.7 节与 ADR-002 第 6 节：`ActorProvider` → `DeploymentService.idempotentWrite` → `AuditService.acquire`；停止使用 `DEV_OPERATOR`；建议新增 `operator_subject`/`operator_issuer`/`operator_display`/`auth_method` 字段（需批准 Schema 变更），保留 `operator` 兼容展示；指纹改为使用稳定主体；历史 `local-dev` 记录不自动改写。
8. **开发环境如何测试认证流程**：
   - 开发模式显式配置受控开发用户（`.env` 中 `DEV_AUTH_USERS`，无默认值/默认密码），开发登录端点仅 `APP_ENV=development` 启用并签发短时 JWT；Java 过滤链与生产一致；
   - 服务间 Token 在 `.env` 显式配置（`COLLECTOR_SERVICE_TOKEN`），Go 对缺失 Token fail-closed；
   - 用 curl 验证：匿名读/写 401、`VIEWER` 写 403、`OPERATOR` 写成功且审计记录真实操作者、直接调 Go 无 Token/错 Token 401、对 Go 写非 `kubepilot` 403；配合 `spring-security-test` 与 MockMvc 自动化测试（后续实现阶段补充，本阶段未运行）。
9. **生产环境如何管理密钥、Token 和配置**：
   - `APP_ENV=production` 启用 fail-fast 校验：缺少 JWT 签名密钥/issuer/JWKS/`COLLECTOR_SERVICE_TOKEN` 等必要配置拒绝启动；禁止开发登录端点/开发用户配置生效；
   - 所有密钥通过 Kubernetes Secret/受控密钥系统注入，不用 ConfigMap/镜像/代码/日志保存；JWT 私钥、服务 Token、数据库密码、Kubeconfig/ServiceAccount Token 分开管理并支持轮换；
   - JWT 密钥使用 `kid` 轮换；服务 Token 支持双值过渡；mTLS 证书短周期轮换；
   - 生产入口 HTTPS；内部 Java→Go 阶段 2 mTLS；NetworkPolicy 默认拒绝；禁止将 Go/Prometheus/PostgreSQL/Redis 直接暴露公网；
   - 生产禁止默认放行、固定 `DEV_OPERATOR`、匿名写操作、默认账号/默认密码；`DEV_OPERATOR` 从配置/文档移除。

### 4.4 为什么不能只靠修改端口/注解

- Java：只在 `DeploymentController` 加 `@PreAuthorize` 不能保护 `AuditController`、`MonitoringController`、`KubernetesController`、`HealthController` 以及未来新 Controller；Spring Security 的统一 `SecurityFilterChain` + Service 方法级校验才能默认拒绝。
- Go：只把 `COLLECTOR_HOST` 改为 `127.0.0.1` 无法覆盖 Docker/K8s 网络、同机其他进程，也不提供身份与审计；必须同时有服务间认证、命名空间护栏与网络策略。
- CORS 与前端隐藏按钮不是权限控制；后端必须对所有请求强制检查。

### 4.5 开发模式与生产模式差异（汇总）

| 维度 | 开发模式（本地） | 生产模式 |
|---|---|---|
| 身份签发/验证 | 方案 C：显式 `.env` 开发用户 + 开发登录端点签发短时 JWT；Java 同一过滤链验证 | 方案 B 自包含账号（PostgreSQL + 哈希）或方案 A 外部 OIDC；Java Resource Server 验证 |
| 默认账号/放行 | 无默认账号/密码；未配置则无法登录，接口仍 401 | 无默认账号/密码；禁止默认放行、匿名写、DEV_OPERATOR |
| 审计 operator | 来自认证主体，不用 DEV_OPERATOR | 来自认证主体；存 subject/issuer/显示名/认证方式 |
| Go 监听 | 默认 `127.0.0.1:8001` | 容器内网络监听但仅集群内部 Service + NetworkPolicy；mTLS |
| Java → Go | 回环 HTTP + `COLLECTOR_SERVICE_TOKEN` | 集群内 mTLS（阶段 2）+ Token 纵深防御；仅 Java 可访问 |
| 密钥 | 本地 `.env`（Git 忽略），本地生成 | K8s Secret/受控密钥系统；轮换、审计、最小权限 |
| 配置校验 | 缺 Token/认证配置明确报错 | 启动 fail-fast，禁止开发开关/默认密钥 |

### 4.6 Java → Go 服务间认证方案（完整）

见第 3.4 节与 `docs/architecture-decisions/ADR-002-authentication-and-service-security.md` 第 5 节。核心要点：Token 阶段 1 必须 fail-closed、常量时间比较、轮换窗口；生产 K8s 以 mTLS + NetworkPolicy 为目标；Go 写接口必须加命名空间护栏；不能以 `127.0.0.1` 替代认证。

### 4.7 审计身份改造方案

**改造前**：`DeploymentService.idempotentWrite` 直接使用 `properties.getDevOperator()`（`DeploymentService.java:86-92`）→ `AuditService.acquire` 写入 `operation_audits.operator`（`AuditService.java:65-102`、`schema.sql:7`）；`toAuditInfo` 原样返回（`AuditService.java:232-247`）。

**改造后（建议，待批准）**：

1. `ActorProvider` 从已认证 `Authentication` 获取 `Actor`；`DeploymentService` 将 `actor.subject`（及必要展示信息）传入审计；若 `Actor` 缺失直接抛出 401/403，禁止默认值回退。
2. 移除 `AppProperties.getDevOperator()` 与 `DEV_OPERATOR` 配置（`.env.example`、README、docs 同步清理）。
3. 建议 `operation_audits` 新增字段（**本阶段不改 Schema，需用户确认**）：`operator_subject VARCHAR(255)`、`operator_issuer VARCHAR(255)`、`operator_display VARCHAR(255)`、`auth_method VARCHAR(32)`；保留 `operator` 作为兼容展示字段（新记录填真实用户名/显示名或 subject）；旧记录保持原值并视为历史 `local-dev` 标签。
4. 幂等指纹使用稳定、不可变的 `operator_subject`（或 `issuer + sub`），不再使用配置值；角色不纳入指纹，避免角色变化导致同用户同请求被拒；注意历史 key 因 operator 变化重放会返回 409，需发布说明告知。
5. 审计查询 API 加认证与角色限制（建议 `OPERATOR`/`ADMIN`）；`toAuditInfo` 返回真实操作者相关字段（`operator_subject`/`operator_display` 等可按需最小化暴露）；`toStatusInfo` 保持现状或按需补充身份，但不得泄露给未认证用户。
6. 保持 `PENDING → SUCCESS/FAILED/UNKNOWN` 状态机、唯一约束幂等与失败后人工核验语义（`AuditService.java:65-125`、`schema.sql:18`、`DeploymentService.java:111-165`）。
7. 补充测试：匿名写 401 不写审计、`VIEWER` 写 403、`OPERATOR` 写成功审计记录真实主体、同 key 不同用户 409、同 key 同用户重放返回缓存、审计查询权限。

**验收标准**：审计表新记录的 `operator` 不再出现 `local-dev`/`DEV_OPERATOR`（历史记录除外）；每条写操作可追溯到认证主体、签发方、角色/认证方式（以最终批准字段为准）。

### 4.8 自动化测试设计要求（后续实现；当前未验证）

- Java：引入 `spring-security-test`；使用带安全过滤链的 MockMvc（不要仅 `standaloneSetup`）覆盖所有接口的未认证 401、角色不足 403、正确角色 2xx；覆盖登录成功/失败/过期令牌/刷新；覆盖 `DeploymentService` 审计 operator 来自认证主体而非配置；更新 `ApiContractWebMvcTest`、`DeploymentServiceTest`。
- Go：覆盖 `/internal/v1/**` 无 Token 401、错 Token 401、正确 Token 200、Token 缺失 fail-closed、双 Token 轮换、`/healthz` 最小响应、写接口命名空间 403；更新 `server_test.go`/`deployments_test.go` 的请求构造以支持/验证认证头。
- 端到端/联调：本地双服务启动后的 curl 负向与正向流程；如果未来容器化，补 Docker 网络与 K8s NetworkPolicy/mTLS 集成测试。

---

## 5. 任务 4：Kafka 架构边界确认

### 5.1 当前代码事实

- 当前无 Kafka 实现与依赖：`collector/go.mod:5-9` 无 Kafka 客户端；`server/pom.xml:24-52` 无 Spring Kafka/kafka-clients；`deploy/docker-compose.yml:1-27` 仅 postgres/redis；`application.yml` 无 Kafka；无 Topic/Producer/Consumer/Schema/Informer（详见 `docs/phase-3.0.3.2-architecture-audit-report.md` 第二部分/第三部分）。
- 当前 Go 无 Watch/Informer：所有资源读取为按请求实时 List/Get（`collector/internal/k8s/service.go:28-55`、`nodes.go`、`pods.go`、`deployments.go`、`tracking.go`）。
- 当前 Java 是同步 REST 业务服务，无 Kafka Consumer（`server/src/main/java/com/kubepilot/server/` 无 Kafka 相关类）；Java 直接查询 Prometheus（`PrometheusClient.java:55-141`）。

### 5.2 已确认的职责边界

| 组件 | 后续职责（用户确认的方案 A） | 边界/不做事项 |
|---|---|---|
| Go Collector | 使用 client-go SharedInformer 监听 Kubernetes 资源变化；标准化资源事件；未来作为 Kafka Producer；保留现有同步 HTTP 查询接口（过渡期） | 不查询 Prometheus；不负责 CPU/Memory 时序样本入 Kafka；Deployment 写操作保留但必须加固（见 5.4） |
| Kafka（尚未接入） | 只负责 Kubernetes 资源事件传输；后续设计 Topic、消息 Schema、分区键、消息 ID、重试、DLQ、幂等消费 | 不承载 Prometheus CPU/Memory 时序样本；不承载用户写命令/Deployment 写操作；本阶段不创建 Topic、不引入依赖 |
| Java Backend | 保留现有 `/api/v1` REST API；后续增加 Kafka Consumer；负责资源事件业务处理、幂等、数据库持久化；负责用户权限、操作审计、业务校验 | 不从 Kafka 读取 Prometheus 时序指标；不绕过认证/审计直接处理写请求；当前不改 REST 契约 |
| Prometheus | 继续采集 kubelet/cAdvisor 与 kube-state-metrics；Java 继续通过 Prometheus API 查询 CPU/Memory | 不把 Prometheus 高频样本默认写入 Kafka |

> 完整架构决策见 `docs/architecture-decisions/ADR-001-kubernetes-resource-event-bus.md`。

### 5.3 目标架构图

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

> 图例：实线为现有/保留链路；虚线为后续规划（本阶段未实现）。Kafka、Informer、Producer、Consumer、认证层均尚未实现。

### 5.4 Go 现有 Deployment 写操作的安全边界与建议

**现状风险**：`POST/PATCH/DELETE /internal/v1/deployments` 无认证（`server.go:117-150`），默认监听 `0.0.0.0:8001`（`config.go:19-20`），Go 不校验 `WORKLOAD_NAMESPACE`（`deployments.go:54-118`），直接调用可绕过 Java `DeploymentValidator`、`writeNamespaceCheck`、`Idempotency-Key` 与审计；K8s RBAC 仅在受限 kubeconfig 下限制写 `kubepilot` namespace，本地可能回退管理员 kubeconfig（`service.go:68-102,140-146`）。

**建议（不删除写操作）**：

1. 保留同步写路径与现有业务语义：Deployment 写需要同步结果、乐观锁 409、幂等审计状态机（`DeploymentService.java:86-167`），不将其改造为 Kafka 命令。
2. Go 内部所有 `/internal/v1/**` 加服务间认证（先 Token，后 mTLS）；未认证拒绝 401。
3. Go 的 Create/Patch/Delete 增加应用级 `WORKLOAD_NAMESPACE` 校验，非允许 namespace 返回 403（纵深防御）。
4. 继续使用受限 kubeconfig/ServiceAccount 最小权限（`deploy/rbac/kubepilot-api.yaml`、`scripts/configure-kubepilot-credentials.sh`）；禁止用管理员 kubeconfig 运行 Go。
5. 不删除、不重构现有写操作；若未来考虑将写操作迁移到 Java 或独立写服务，需新的架构决策与用户确认；本阶段不预设、不实施。
6. 写操作仍由 Java 统一做用户认证、角色授权、业务校验与审计；Kafka 仅承载资源事件，不替代写命令链路。

### 5.5 Prometheus 与 Kafka 的数据职责边界

| 数据 | 来源 | 传输/查询链路 | 进入 Kafka？ |
|---|---|---|---|
| Container CPU usage | kubelet/cAdvisor → Prometheus（`container_cpu_usage_seconds_total`，`rate(...[5m])`） | Java `PrometheusClient` 查询 Prometheus `query/query_range` | **否** |
| Container Memory working set | kubelet/cAdvisor → Prometheus（`container_memory_working_set_bytes`） | Java `PrometheusClient` 查询 Prometheus | **否** |
| Node/Pod/Deployment 状态对象、resourceVersion、Events | Kubernetes API Server | Go Collector 同步读取；未来 Informer | **是（未来资源事件）** |
| Node capacity/allocatable、Pod requests/limits | Kubernetes 对象字段（Go 快照/DTO） | Java 通过 Go 同步快照获取并聚合；不作为 Prometheus 时序样本重复写入 Kafka | 否（作为 K8s 对象字段可承载于资源事件；非 Prometheus 样本） |
| Kafka 消费位点/失败/DLQ | Kafka Consumer（未来） | 未来可观测性体系 | — |

结论：**CPU/Memory 查询链路保持独立**：`kubelet/cAdvisor + kube-state-metrics → Prometheus → Java MonitoringService/PrometheusClient → `/api/v1/monitoring/**` / `/api/v1/monitoring/query`**，不经过 Kafka，也不因为 Kafka 接入改变现有监控 API 契约。

### 5.6 后续消息契约与可靠性设计输入

后续阶段需要设计（本阶段仅列出，不实现）：Topic 命名与分区、统一消息信封（`message_id`、`schema_version`、`cluster_id`、`resource_type`、`api_version`、`namespace`、`resource_name`、`uid`、`resource_version`、`event_type`、`event_time`、`publish_time`、`payload`）、分区键（至少含 `cluster_id`，按资源类型/namespace/name 或 uid 保证同资源顺序）、Producer 幂等与 `acks=all`、Consumer 手动提交 offset、幂等消费键（`message_id` 或 `(cluster_id, resource_type, uid, resource_version, event_type)`）、重试与 DLQ、乱序/迟到事件处理、初始快照与增量事件衔接、Schema 演进兼容、Kafka 认证/ACL/网络隔离、消费积压与 DLQ 监控。详细边界见 ADR-001。

---

## 6. 任务 5：旧文档冲突审查

### 6.1 冲突清单

| 文档 | 位置/证据 | 冲突或过时内容 | 建议处理（本阶段未执行） |
|---|---|---|---|
| `target.md` | `target.md:44-52`、`61`、`70-77`、`533`、`583` | Phase 1 旧规格仍要求 Python 3.11+、FastAPI、Pydantic、SQLAlchemy、Alembic、Kubernetes Python Client、pytest，并写“不要擅自更换上述技术栈”；描述 Uvicorn/FastAPI 运行方式；`533` 明确第一阶段不要实现 Kafka、复杂消息队列（与已确认的 Kafka 架构选择 A 冲突）；`583` 验收标准要求 FastAPI 连接 kind | 标记为历史 Phase 1 规格；建议归档到 `docs/archive/`（需用户确认），不再作为当前验收依据；如保留原位置，在文件头增加“历史归档”提示并指向当前 README/ADR |
| `README.md` | `README.md:5-23`（已更新 Go+Java）；`21` 默认 `0.0.0.0:8001`；`100`/`139`；`146` DEV_OPERATOR；`193` 无认证与多租户声明 | 已不再写 Python/FastAPI，但仍是安全改造前描述：默认暴露 `0.0.0.0:8001`、`DEV_OPERATOR` 仅作标签、明确无认证；没有认证/角色/服务间认证/Kafka 边界说明 | 认证方案落地后更新：移除 DEV_OPERATOR、描述登录/角色/401/403、服务间 Token/mTLS、健康检查策略、Kafka ADR 链接；若批准本地默认回环，修改默认端口说明 |
| `docs/architecture.md` | `docs/architecture.md:5-24`、`83`、`107` | 主体已更新为 Go+Java 架构；但 `83` 仍写 operator 来自 `DEV_OPERATOR` 默认 `local-dev` 只是配置标签；`24` 声称“只供 Java 服务内部调用，不对浏览器暴露”但没有认证/网络策略支撑；`107` 明确无应用容器化/K8s 部署清单/Helm；无 Kafka 事件总线边界章节 | 认证落地后更新架构图/边界（认证层、服务间认证、审计主体字段、部署现状）；补充 ADR-001/ADR-002 链接；明确“不对外暴露”需通过监听/认证/网络策略实现而不是口头约束 |
| `docs/development.md` | `docs/development.md:29`、`111-116`、`118`、`186`、`211` | 已更新 Go+Java 启动步骤；仍指导设置 `DEV_OPERATOR=local-dev`（`115`、`186`）并声明当前无用户认证（`118`）；`29` 说明 DEV_OPERATOR 是审计标签；`211` 称历史 phase 报告为 Python 版本历史记录但历史文件本身未标归档 | 认证落地后更新开发步骤：开发登录/开发用户配置、Token、401/403 测试命令、移除 DEV_OPERATOR；在历史报告头部加归档提示或移入归档目录（需确认） |
| `docs/phase-1-delivery-report.md` | 文件全文（如 `7`、`16`、`102-114`、`123-124`、`164`、`185`；无归档头） | 描述旧 FastAPI/Uvicorn/Python Client/pytest/`backend/app/` 结构与 `.venv`；与当前 Go+Java 架构及 Kafka 方案冲突 | 仅作为历史审计记录保留；建议在文件头加“历史归档（Python/FastAPI 时代，已废弃）”banner，或后续移入 `docs/archive/`；本阶段不修改/不移动 |
| `docs/phase-1-fix-report.md` | 文件开头（无归档头）与全文 | 描述 Python logging、FastAPI Client 缓存修复等，属于旧实现；`target.md` 的 FastAPI 修复背景 | 同上：历史归档标注（需确认），不删除、不重写历史 |
| `docs/phase-2.1-delivery-report.md` | `7-12`、`27-29`、`50`、`81`、`112`、`128-130`、`139`（无归档头；`82` 提到 DEV_OPERATOR 非认证） | 仍列 `backend/app/...`、Pydantic DTO、pytest 35 passed 等旧 Python 实现与测试结果；与当前 Java/Go 文件结构、测试体系冲突 | 同上：归档标注；历史测试结果仅代表当时状态，不作为当前验证证据 |
| `docs/phase-2.2-delivery-report.md` | `5-11`、`94`、`112-114`、`125-126`（无归档头） | 仍列 `backend/app/schemas/deployment.py`、`services/scheduling.py` 等旧 Python 文件与 pytest 44 passed；描述旧 Client 转换 | 同上：归档标注；不修改历史内容 |
| `.env.example` | `.env.example:2`（`APP_ENV=development`）、`7`（`COLLECTOR_HOST=0.0.0.0`）、`16`（`postgresql+psycopg://`）、`22`（`DEV_OPERATOR=local-dev`） | 保留 Python 时代 `postgresql+psycopg://` 前缀（Java 通过 `AppConfig.java:55-59` 兼容）；包含 `DEV_OPERATOR`；`APP_ENV` 代码未使用；缺少认证/服务 Token 占位；Go 默认对外监听 | 认证方案确认后更新：移除 DEV_OPERATOR、默认改为 `COLLECTOR_HOST=127.0.0.1`（开发）、增加空占位凭据变量说明、更新 DB URL 前缀；不提交真实凭据 |
| `docs/phase-3.0.3.2-architecture-audit-report.md` | 全文 | 与当前代码一致，是上一阶段审查记录；本阶段在其基础上继续，不冲突 | 保留为审计轨迹；本阶段报告引用其 P0-1/P1-1/P1-2/P1-3 等结论；不删除、不修改 |
| `docs/architecture-decisions/ADR-001-...md`、`ADR-002-...md`（本次新增） | 新增文件 | 记录已确认 Kafka 边界与待确认认证方案；不冲突 | 保留；作为后续实现依据与决策记录 |

### 6.2 归档与修改清单（仅提出，本阶段不执行）

1. **历史归档**：`docs/phase-1-delivery-report.md`、`docs/phase-1-fix-report.md`、`docs/phase-2.1-delivery-report.md`、`docs/phase-2.2-delivery-report.md` 在文件头增加“历史归档（Python/FastAPI 时代，已废弃，以当前 README/docs/architecture.md/ADR 为准）”；或经用户同意后移动到 `docs/archive/`。**不删除历史报告，不移动用户文件（本阶段未执行）。**
2. **`target.md`**：在文件头标注“Phase 1 历史规格，已被 Go+Java+Kafka 架构取代”；其中 Python/FastAPI 技术栈与“禁止 Kafka”条款不再作为当前约束；可另建新的当前目标/路线文档，或后续归档（需用户确认）。
3. **当前文档更新（认证改造完成后）**：`README.md`、`docs/architecture.md`、`docs/development.md` 更新认证模式、角色、401/403、服务间认证、审计主体字段、`COLLECTOR_HOST` 默认策略，移除 `DEV_OPERATOR` 说明，增加 ADR-001/ADR-002 链接。
4. **`.env.example`**：更新环境变量说明与占位符；删除 `DEV_OPERATOR`；补充认证/服务 Token 的空占位与生成说明；`DATABASE_URL` 改用现代前缀（保留 `AppConfig` 兼容解析但不把旧前缀作为默认示例，属后续修改）。
5. **文档索引**：在 README 或 docs/architecture.md 增加“历史报告已归档/仅作历史记录”的说明与当前架构文档索引。
6. **本阶段未执行上述任何修改/移动/删除**；`target.md`、历史报告、README、docs/architecture.md、docs/development.md 均保持原样。

---

## 7. 问题清单（P0 / P1 / P2 / P3）

> 说明：以下问题均有代码/配置证据；“是否通过测试验证”均为静态审查/现有测试判断。既有非安全类问题（Kafka 缺失、Informer 缺失、PromQL 缺陷、监控 N+1 等）仍在 `docs/phase-3.0.3.2-architecture-audit-report.md` 第八部分跟踪，本清单聚焦本阶段安全与边界问题，并保留必要的关联项。

### P0（阻断级，必须先解决）

#### P0-1 Java `/api/v1/**` 全部无认证与授权，存在匿名读写
- **问题**：无 Spring Security/Filter/登录/角色授权；任何可访问 Java 的客户端可读取集群/Pod/Deployment/审计/监控数据，并在 `WORKLOAD_NAMESPACE` 内写入 Deployment；无 401 路径。
- **证据**：`server/pom.xml:24-52`；`ServerApplication.java:6-11`；`DeploymentController.java:52-78`；`KubernetesController.java:27-73`；`AuditController.java:29-75`；`MonitoringController.java:27-71`；`HealthController.java:27-64`；`GlobalExceptionHandler.java:21-79`；`frontend/src/api/http.ts:4-8`；`README.md:193`。
- **影响**：未授权读取集群敏感信息；任意创建/修改/删除 `kubepilot` 命名空间 Deployment；无法区分只读/运维用户；无法追责。
- **建议**：按 ADR-002 引入 Spring Security + JWT Resource Server、角色权限矩阵、统一 401/403 信封、默认拒绝；补自动化测试。
- **测试状态**：未验证（无认证测试；现有测试使用 standalone MockMvc 绕过安全链）。

#### P0-2 Go 内部接口全部无认证，默认监听 `0.0.0.0:8001`，可直接调用写接口
- **问题**：`/internal/v1/**` 无认证/TLS；默认 `0.0.0.0:8001`；`POST/PATCH/DELETE deployments` 对任意网络客户端开放；可直接绕过 Java 校验/命名空间限制/幂等/审计。
- **证据**：`collector/internal/config/config.go:16-24`；`collector/cmd/collector/main.go:24-29`；`collector/internal/server/server.go:34-44,54-169,117-150`；`collector/internal/k8s/deployments.go:54-118,120-202`；`.env.example:7-8`。
- **影响**：若 Go 使用高权限 kubeconfig（默认回退 `~/.kube/config` 可能为管理员），可跨 namespace 操作集群；无审计记录，无法追责；成为绕过 Java 的直接后门。
- **建议**：Go 增加认证中间件（Token 阶段 1，生产 mTLS 阶段 2）、默认回环（开发）或容器内网策略、Go 写接口 `WORKLOAD_NAMESPACE` 护栏、受限 kubeconfig；补测试。
- **测试状态**：未验证（Go 测试无认证；本环境无 Go 工具链，Go 测试未运行）。

#### P0-3 审计操作者固定为 `DEV_OPERATOR`，不是真实身份
- **问题**：`DeploymentService.idempotentWrite` 使用 `properties.getDevOperator()`（默认 `local-dev`）写入 `operation_audits.operator`；没有任何认证主体提取；幂等指纹包含该固定值。
- **证据**：`AppProperties.java:39-41`；`DeploymentService.java:90-91`；`AuditService.java:65-102,284-291`；`schema.sql:7`；`.env.example:22`；`README.md:146,193`；`DeploymentServiceTest.java:38`。
- **影响**：所有写操作审计无法追溯到真实人或服务账号；越权操作无法定位责任人；不满足审计要求。
- **建议**：按第 4.7 节/ADR-002 第 6 节改为 `ActorProvider` 认证主体；移除 `DEV_OPERATOR`；新增身份字段（需 Schema 变更批准）；补测试。
- **测试状态**：未验证（现有测试直接 mock 配置值）。

#### P0-4 Java → Go 无服务身份认证与网络隔离
- **问题**：`CollectorClient` 不携带任何凭据；Go 无 TLS/无认证；没有 Docker/K8s 网络策略或应用部署清单；`127.0.0.1` 修改也不能覆盖 Docker/K8s/同机其他进程。
- **证据**：`CollectorClient.java:27-39,61-79`；`AppProperties.java:62-72`；`collector/internal/config/config.go:9-24`；`collector/cmd/collector/main.go:24-29`；`deploy/docker-compose.yml:1-27`；`docs/architecture.md:107`。
- **影响**：内网任意主机/容器/进程可冒充 Java 调用 Go；Token（若未来明文添加）可能被窃听；无法审计调用者。
- **建议**：阶段 1 `COLLECTOR_SERVICE_TOKEN` + fail-closed + 回环/内部网络 + Go 命名空间护栏；阶段 2 K8s mTLS + NetworkPolicy + 最小权限；详见第 3.4 节与 ADR-002 第 5 节。
- **测试状态**：未验证（无相关代码/测试）。

### P1（高优先级）

#### P1-1 完全没有认证、授权、越权与未登录访问测试
- **证据**：`ApiContractWebMvcTest.java:57-65`（standalone MockMvc 无安全过滤链）；`DeploymentServiceTest.java:38`；Go `server_test.go:32-55`、`deployments_test.go` 测试函数无认证头；`frontend/package.json:6-10` 无测试脚本。
- **影响**：任何未来的安全回归无法被 CI 发现；当前“安全”无法验证。
- **建议**：按第 4.8 节补充 Spring Security 测试、Go 认证/命名空间测试、端到端负向测试。
- **测试状态**：未实现/未验证。

#### P1-2 Go 写路径缺少业务级命名空间护栏，策略分散在 Java 与 Go
- **证据**：Java 有 `DeploymentService.writeNamespaceCheck`（`DeploymentService.java:169-173`），Go 的 `CreateDeployment` 直接使用 `req.Namespace`、`PatchDeployment`/`DeleteDeployment` 直接使用路径 namespace，无白名单（`collector/internal/k8s/deployments.go:54-118`）。
- **影响**：即使 Java 被绕过或未来新调用方接入，Go 本身不执行命名空间约束；依赖 K8s RBAC 单点防护。
- **建议**：Go 读取 `WORKLOAD_NAMESPACE`（与 Java 同名或专用变量）在写入口统一校验，不匹配返回 403；补测试。
- **测试状态**：未验证。

#### P1-3 缺少环境隔离/配置 fail-fast：`APP_ENV` 未被代码使用，危险默认值可进入生产
- **证据**：`APP_ENV=development` 仅在 `.env.example:2`（全仓库无代码读取）；`DEV_OPERATOR` 默认 `local-dev`（`AppProperties.java:39-41`）；Go `COLLECTOR_HOST` 默认 `0.0.0.0`（`collector/internal/config/config.go:19`）；Java 默认 `APP_HOST=0.0.0.0`（`application.yml:14-16`）；代码未校验运行环境与必需密钥。
- **影响**：开发配置可在生产默认生效，无法 fail-closed；与“生产不得默认放行/固定 DEV_OPERATOR/匿名写”要求冲突。
- **建议**：实现 `APP_ENV` profile 与启动校验（生产缺少认证配置/存在开发开关即拒绝启动）；移除 DEV_OPERATOR；开发默认回环。
- **测试状态**：未验证。

#### P1-4 前端无登录页、无令牌管理、无路由守卫
- **证据**：`frontend/src/api/http.ts:4-8`（无 Authorization）；`frontend/src/router/index.ts:9-32`（无 beforeEach/守卫）；`frontend/src/layouts/AppLayout.vue:37`（静态账户信息）；`frontend/package.json` 无认证依赖/测试脚本。
- **影响**：在 Java 增加认证后，前端所有页面/写操作都将无法使用（401），且目前 UI 直接向任意访问者暴露写操作入口；前端不能作为权限边界。
- **建议**：认证实现阶段增加登录页、令牌存储/刷新、Authorization 拦截器、401 跳转、基于角色的按钮/路由显示（后端仍强制鉴权）；补测试。
- **测试状态**：未验证（前端无自动化测试）。

#### P1-5 审计查询接口无认证、无角色/归属限制，暴露操作者与请求载荷
- **证据**：`AuditController.java:29-75`（无权限检查）；`AuditService.list/getAudit/getRequestStatus` 直接查询表（`AuditService.java:127-174`）；`toAuditInfo` 返回 `operator` 与 `request_payload`（`232-247`）；即使 `sanitize` 已脱敏（`370-389`），记录本身仍含资源名、操作者、请求参数、错误信息。
- **影响**：匿名者可读取全部审计历史（当前 `operator` 仍是 `local-dev`），泄露运维行为和请求数据；`request_id` 状态可被枚举查询。
- **建议**：审计全部接口纳入认证与角色授权（建议 `OPERATOR`/`ADMIN`，或独立 `AUDITOR`）；后续按操作者/命名空间范围过滤；返回字段最小化；补测试。
- **测试状态**：未验证。

#### P1-6 缺少应用容器化/K8s 部署清单与 NetworkPolicy，服务间网络隔离目前无法落地
- **证据**：仓库无 Dockerfile；`deploy/` 只有 compose（postgres/redis）、kind 配置、monitoring 配置、RBAC；`docs/architecture.md:107` 明确无应用 Deployment/Service/Ingress/Helm；`deploy/docker-compose.yml:1-27` 仅 postgres/redis 且端口发布到宿主机。
- **影响**：无法在 Kubernetes 中通过 ClusterIP + NetworkPolicy 限制 Go 仅 Java 可访问；生产部署前置条件缺失，安全方案无法完整验收。
- **建议**：在认证方案确认后，规划应用容器化/部署清单/NetworkPolicy/mTLS 作为单独阶段；本阶段不创建。
- **测试状态**：不适用（配置缺失，静态审查确认）。

#### P1-7 Go kubeconfig 回退与读写共用凭据带来权限扩大风险
- **证据**：`collector/internal/k8s/service.go:68-102`：未设置 `KUBECONFIG`/`K8S_CONTEXT` 时先 in-cluster，失败回退默认 kubeconfig（`140-146` 指向 `~/.kube/config`）；同一 `Service` 客户端既做集群范围读（`deploy/rbac/kubepilot-api.yaml:23-37`）又写 `kubepilot` Deployment（`54-65`）；本地开发 `kind-kubepilot` 默认 context 常为管理员。
- **影响**：Go 进程权限可能高于预期；一旦 Go 被未授权访问（P0-2），影响范围扩大；不满足最小权限。
- **建议**：生产优先 in-cluster ServiceAccount；本地/远程强制显式设置受限 `KUBECONFIG`/`K8S_CONTEXT`，禁止无配置回退管理员 kubeconfig（或在生产 fail-fast）；后续可拆分只读/写入 ServiceAccount（需 RBAC 变更确认）。
- **测试状态**：未验证（无运行态 kubeconfig 权限审计）。

### P2（中优先级）

#### P2-1 读接口无 namespace 授权边界，认证后仍可能造成跨命名空间信息暴露
- **证据**：Go ClusterRole 对 nodes/pods/events/deployments/replicasets 集群范围只读（`deploy/rbac/kubepilot-api.yaml:23-37`）；`KubernetesController.pods` 接受任意 `namespace`（`KubernetesController.java:37-67`）；`DeploymentController.list` 接受任意 namespace（`DeploymentController.java:31-38`）；Monitoring 可查询任意 namespace（`MonitoringController.java:32-60`）。
- **影响**：仅增加登录认证但角色不做 namespace 范围限制时，任意 `VIEWER` 可查看全集群工作负载与监控。
- **建议**：实现阶段定义命名空间范围策略（如角色绑定允许的 namespace 列表，或先限制只读用户范围）；至少在文档明确当前为集群级只读视图。
- **测试状态**：未验证。

#### P2-2 健康检查 `/health/ready` 暴露依赖状态，且 503 响应缺 `error` 字段
- **证据**：`HealthController.java:32-64` 返回 `dependencies.database.status`、`dependencies.redis.status`；503 分支手工构造仅含 `code`/`message`/`data` 的 Map（缺 `error`），与 `ApiResponse` 四字段及 `docs/architecture.md:40` 不一致（与 3.0.3.2 P2-4 重合）。
- **影响**：匿名探测依赖拓扑；客户端统一解析失败。
- **建议**：按确认后的策略最小化响应/内部访问；统一四字段信封（后续阶段，不在本阶段修改）。
- **测试状态**：现有契约测试锁定缺 `error` 行为（`ApiContractWebMvcTest.java:86-94`），认证/探针策略尚未验证。

#### P2-3 缺少安全可观测性与限流：认证失败、越权、登录失败无审计指标
- **证据**：`GlobalExceptionHandler.java:75-79` 仅记录未知异常类名；`AuditService` 只记录 Deployment 写操作（`AuditService.java:65-125`）；代码无认证失败日志/指标、无速率限制或登录防暴力破解。
- **影响**：无法发现暴力破解、越权尝试、Go 认证失败/扫描；未来登录接口可能被爆破。
- **建议**：认证实现阶段增加安全日志（不记录密码/Token）、登录限流/锁定、认证失败计数、审计安全事件；后续接指标。
- **测试状态**：未验证（功能不存在）。

#### P2-4 CORS 配置可放行凭据且方法/头为通配，生产需收紧
- **证据**：`AppConfig.java:30-42`：`allowedOrigins(properties.getCorsOrigins())`、`allowedMethods("*")`、`allowedHeaders("*")`、`allowCredentials(true)`；默认 origin `http://localhost:5173`（`AppProperties.java:43-48`）。
- **影响**：若生产 `CORS_ORIGINS` 配置过宽，任意被允许来源可携带凭据访问；但 CORS 本身不是认证（当前无认证更不构成保护）。
- **建议**：生产明确 HTTPS 来源白名单、限制方法/头、结合认证策略评审；不要依赖 CORS 做授权。
- **测试状态**：未验证（无 CORS 安全测试）。

#### P2-5 Java/Go HTTP 均无 TLS，服务间 Token 若明文传输有被窃听风险
- **证据**：`collector/cmd/collector/main.go:25-29` 无 TLS；`server/src/main/resources/application.yml` 无 `server.ssl`；`CollectorClient` 使用 `http://127.0.0.1:8001` 默认（`AppProperties.java:62-64`）。
- **影响**：跨主机/容器明文传输凭据与集群数据；Token 仅回环安全，不能直接用于非信任网络。
- **建议**：阶段 1 限回环/受信内部网络；阶段 2 强制 mTLS/TLS；生产入口 HTTPS。
- **测试状态**：未验证。

#### P2-6 审计/监控/跟踪查询可被匿名放大利用（无认证 + 无速率限制 + 重查询）
- **证据**：所有查询接口无认证；`MonitoringService` / `WorkloadTrackingService` / Go `GetTrackingSnapshot` 会发起多次 List/Prometheus 查询（如 `collector/internal/k8s/tracking.go` 逐 RS/Pod/Event 查询；3.0.3.2 P2-1/P2-2 已记录 N+1 与无超时问题）；Java 无速率限制。
- **影响**：未授权用户可消耗 K8s API/Prometheus/Go 资源，放大 DoS 风险。
- **建议**：认证授权后对高开销接口限流/超时/缓存；Go 设置超时（既有 P2-1）；监控批量接口优化（既有 P2-2）。
- **测试状态**：未验证。

### P3（低优先级/文档与配置卫生）

#### P3-1 当前文档仍写“没有认证/DEV_OPERATOR 仅标签”，与后续安全目标不一致
- **证据**：`README.md:146,193`；`docs/architecture.md:83`；`docs/development.md:29,115,186`；`docs/architecture.md:107`（无部署清单）。
- **建议**：认证方案实施后同步更新（本阶段不修改，等待确认）。
- **测试状态**：不适用。

#### P3-2 `.env.example` 缺少认证相关占位且保留旧值
- **证据**：`.env.example:2`（`APP_ENV` 未用）、`7`（`COLLECTOR_HOST=0.0.0.0`）、`16`（`postgresql+psycopg://` 旧前缀）、`22`（`DEV_OPERATOR=local-dev`）；无 `COLLECTOR_SERVICE_TOKEN`/认证配置占位。
- **建议**：更新模板（空占位、无默认凭据）、移除 DEV_OPERATOR、说明生成方式；不提交真实密钥。
- **测试状态**：不适用。

#### P3-3 缺少安全配置说明文档与密钥轮换操作手册
- **证据**：`docs/development.md` 仅有本地启动与 DEV_OPERATOR 说明，无认证/Token/mTLS/密钥轮换文档；`docs/architecture.md` 无安全章节。
- **建议**：认证实现阶段补充安全配置、密钥生成/轮换、故障排查与权限矩阵文档；保留历史报告归档说明。
- **测试状态**：不适用。

---

## 8. 下一阶段实施顺序

> 以下均需用户确认 ADR-002 决策后再实施；本阶段未执行任何代码/Schema/RBAC 变更。

1. **第 0 步：用户确认设计决策与 ADR-002**（见第 9 节）。确认前不进入实现。
2. **Phase 3.0.4-A：Java 对外认证与授权基线**
   - 引入 Spring Security（及选择的 JWT/OIDC 组件），实现统一 `SecurityFilterChain`、401/403 统一信封、`ActorProvider`、角色与 API 权限矩阵；实现方案 B（自包含账号 + PostgreSQL + JWT）或方案 A（外部 OIDC，若用户具备）。
   - 前端增加登录页、令牌管理/刷新、Authorization 拦截器、401 跳转与基于角色的 UI 控制；后端权限为唯一权威。
   - 补充 `spring-security-test` 自动化测试：所有接口未认证 401、角色不足 403、正确角色 200/201、登录失败/过期令牌/越权写。
3. **Phase 3.0.4-B：Go 内部接口与服务间认证**
   - Go 增加 `/internal/v1/**` 认证中间件（`COLLECTOR_SERVICE_TOKEN` 阶段 1，常量时间比较、双 Token 轮换、fail-closed、401）；`/healthz` 最小响应；开发默认 `COLLECTOR_HOST=127.0.0.1`，`.env.example`/文档同步。
   - Java `CollectorClient` 注入 Token（不在日志输出）；Go 写接口增加 `WORKLOAD_NAMESPACE` 护栏；Go/Java 测试补齐。
   - 运行环境确保 Go 使用受限 kubeconfig（`scripts/configure-kubepilot-credentials.sh`）或 in-cluster ServiceAccount，禁止管理员 kubeconfig。
4. **Phase 3.0.4-C：审计身份改造与审计查询授权**
   - 经用户批准后执行 `operation_audits` Schema 变更（新增 `operator_subject`/`operator_issuer`/`operator_display`/`auth_method`，保留 `operator` 兼容）；`DeploymentService.idempotentWrite` 使用 `ActorProvider`，移除 `DEV_OPERATOR`；指纹改用稳定主体；审计查询接口授权与范围过滤；补测试。
   - 发布说明记录历史 `local-dev` 审计不可追溯及旧幂等 key 兼容行为。
5. **Phase 3.0.4-D：生产网络与部署安全（与容器化/K8s 部署一起规划）**
   - 提供 Dockerfile、K8s Deployment/Service/NetworkPolicy/Ingress（仅 Java 对外）或确认部署方式；Go 仅 ClusterIP 内部暴露；Java→Go mTLS（内部 CA/cert-manager 等，需确认 CA 管理方式）；密钥通过 Secret 注入；生产 fail-fast 配置与轮换手册。
6. **Phase 3.0.4-E：文档治理**
   - 按第 6.2 节清单归档/标注 Python 时代文档与 `target.md`（需用户确认），更新 README/docs/architecture.md/docs/development.md、`.env.example`，移除 `DEV_OPERATOR` 说明；保留 3.0.3.2/3.0.3.3 报告作为审计轨迹。
7. **Phase 4（安全基线完成后）：Kafka / Informer 阶段**
   - 按 ADR-001 实现 Go SharedInformer（监听资源范围、初始快照与增量一致性、断线重连、410 Gone relist）、资源事件标准化、Kafka Topic/消息 Schema/分区键/Producer（幂等、acks=all、重试）、Java Consumer（手动 offset、幂等去重、持久化、重试/DLQ、观测）；同步 HTTP 读接口保留过渡；Deployment 写操作保持同步并受保护。
   - 明确 Kafka 不承载 Prometheus CPU/Memory 时序样本，监控查询链路继续独立。
8. **后续契约/监控修复**：既有 3.0.3.2 的 P1-3、P2 系列（PromQL 无 node、错误信封、N+1、超时等）按原报告跟踪，在对应阶段修复；不在本阶段修改。

---

## 9. 需要用户确认的设计决策

1. **身份来源**：采用推荐的 **方案 B（Java 自包含账号 + PostgreSQL + JWT Resource Server）**，还是用户已有/计划部署外部 OIDC/OAuth2（方案 A）？若选 A，请提供 IdP 类型、Issuer/JWKS、Client 信息与网络条件；若选 B，是否批准新增账号/角色相关数据库表及相应迁移。
2. **角色与审计权限**：是否接受 `VIEWER` / `OPERATOR` / `ADMIN` 三个角色？`VIEWER` 是否允许读取审计（推荐不允许，仅 `OPERATOR`/`ADMIN`，或增加独立 `AUDITOR`）？
3. **服务间认证落地节奏**：是否批准阶段 1 采用共享密钥 Bearer Token（`COLLECTOR_SERVICE_TOKEN`，双服务 fail-closed，本地 `.env` 显式配置，Go 开发默认 `127.0.0.1`、容器内网另行设置）？生产 Kubernetes 是否以 mTLS + NetworkPolicy 为目标？mTLS 的 CA/证书管理采用 cert-manager 还是其他方式（当前未安装，需排期）？
4. **Go Deployment 写操作**：是否同意短期保留并加固（Go 服务认证 + `WORKLOAD_NAMESPACE` 护栏 + 受限 kubeconfig + Java 继续作为唯一业务/审计入口），不迁入 Kafka、不删除？未来是否需要评估迁移到 Java/独立写服务？
5. **审计 Schema 与身份字段**：是否批准后续对 `operation_audits` 增加 `operator_subject`、`operator_issuer`、`operator_display`、`auth_method` 字段并保留 `operator` 兼容字段？是否接受历史 `local-dev` 记录不自动改写、旧幂等 key 重放返回 409？
6. **Health 探针策略**：生产 `/api/v1/health/ready` 是否改为最小响应（不暴露数据库/Redis 依赖细节）或仅内部/探针来源可访问？是否允许匿名探针？
7. **本地开发默认值**：是否接受开发环境 Go 默认监听 `127.0.0.1`、本地必须显式配置开发 Token/开发用户（无默认账号/默认密码/无默认放行）？
8. **旧文档归档**：是否同意按第 6.2 节将 Python/FastAPI 时代文档与 `target.md` 标注为历史归档或移入 `docs/archive/`？本阶段未移动/修改任何旧文档。
9. **Kafka 后续设计输入**（ADR-001 第 9 节）：初始 Informer 资源范围（是否含 Event、是否仅 `kubepilot` namespace）、多集群 `cluster_id` 模型、Kafka 部署形态、消息格式（JSON/Avro/Protobuf）、Topic 命名/分区策略；本阶段仅确认边界，不实现。

---

## 10. 本阶段文件修改情况、验收对照与限制

### 10.1 文件修改情况

- 审查开始前工作区：既有 **63 项**未提交变更（53 项删除 + 10 项修改）**全部保留、未覆盖、未还原**；另有上阶段未跟踪报告 `docs/phase-3.0.3.2-architecture-audit-report.md`（1 项）。
- 本阶段新增交付文档（3 个，均为未跟踪新文件）：
  1. `docs/phase-3.0.3.3-security-architecture-review.md`
  2. `docs/architecture-decisions/ADR-001-kubernetes-resource-event-bus.md`
  3. `docs/architecture-decisions/ADR-002-authentication-and-service-security.md`
- 本阶段修改已有文件：**0 个**。
- 本阶段删除/移动文件：**0 个**。
- 业务代码（Java/Go/前端/脚本）、配置、数据库 Schema、Kafka 依赖/Topic、Kubernetes RBAC、旧文档：**均未修改**。
- 测试命令副作用：`server/target/surefire-reports/` 被刷新，`server/target/` 已在 `.gitignore` 中，不影响 Git 跟踪状态。

### 10.2 验收标准对照

| # | 验收标准 | 满足情况与证据 |
|---|---|---|
| 1 | 能明确指出 Java 和 Go 当前所有未受保护的敏感接口 | 第 2.2/2.7（Java 全接口表与权限矩阵）、第 3.1/3.2（Go 全路由无认证，写接口明确） |
| 2 | 能追踪 Deployment 写操作完整调用链 | 第 2.3（9 步链路 + 代码行/类/方法证据） |
| 3 | 能解释如何防止绕过 Java 直接调用 Go 写接口 | 第 3.2（绕过路径与影响）、第 3.4/4.6（Token+mTLS+NetworkPolicy+Go 命名空间护栏+受限 kubeconfig） |
| 4 | 能提出适用于当前项目的认证授权方案，不依赖虚构外部服务 | 第 4.2/4.3（比较 A/B/C，推荐 B+C；明确当前无 IdP，未虚构 OIDC） |
| 5 | 明确真实操作者身份如何进入操作审计 | 第 2.5、第 4.7、ADR-002 第 6 节（ActorProvider → DeploymentService → AuditService；字段/指纹/迁移/测试） |
| 6 | Kafka 事件总线架构与用户确认的方案 A 完全一致 | 第 5 节、`docs/architecture-decisions/ADR-001-kubernetes-resource-event-bus.md` 第 2/4/5/6 节（Go Informer→Producer→Kafka→Java Consumer；Prometheus 独立） |
| 7 | Prometheus CPU/Memory 查询链路保持独立 | 第 5.5、5.3 图、ADR-001 第 6 节（CPU/Memory 不入 Kafka；继续 Prometheus→Java 查询） |
| 8 | 不修改已有业务代码和用户未提交变更 | 第 0 节、10.1（无修改/无删除/无还原；测试只影响被忽略的 `server/target`） |
| 9 | 所有结论有文件路径、类名、方法名或配置项作为证据 | 全文各节均附 `path:line`、类名/方法名/配置键；关键索引见 1.2 |
| 10 | 所有未运行测试明确标记为未验证 | 第 0.3、2.6、3.1、4.8、7、10.3（Go 测试因无 Go 工具链未运行；前端未运行；真实集群未验证；认证方案未实现/未测试） |

### 10.3 局限性与未验证声明

- **未运行 Go 测试**：本环境 `go: command not found`；仓库存在 `collector/internal/server/*_test.go`，但本次未执行，Go 测试结果**未验证**。
- **未运行前端构建/测试**：`frontend/package.json` 无 test 脚本；本次未执行 `npm ci`/`npm run build`，前端行为**未验证**。
- **未连接真实集群/Prometheus/PostgreSQL/Redis**：本阶段为静态代码与配置审查，未进行真实网络暴露验证或动态渗透测试；所有“可被访问”的结论基于监听地址与无认证代码事实。
- **认证/授权/服务间认证/审计改造尚未实现**：本报告与 ADR-002 提出的方案、测试与配置均为设计建议，**未实现、未运行测试、未验证**；现有 Maven 51 个测试通过仅代表当前无认证实现的行为。
- 未对生产部署形态、TLS 证书签发、Kafka 可靠性做运行态验证；ADR-001 的 Topic/Schema/DLQ/幂等设计为后续阶段输入，本阶段未实现。

---

**审查完成。等待用户审查报告并确认第 9 节设计决策与 ADR-002；未获确认前不进入认证代码实现，也不进入 Kafka/Informer 开发阶段。**
