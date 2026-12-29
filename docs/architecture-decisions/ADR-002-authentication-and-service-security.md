# ADR-002：用户认证、角色授权与 Java → Go 服务间安全

- 状态：Proposed（待用户确认设计决策；本阶段不实现代码）
- 日期：2026-12-29
- 阶段：Phase 3.0.3.3 安全基线与架构边界审查
- 相关文档：`docs/phase-3.0.3.2-architecture-audit-report.md`、`docs/phase-3.0.3.3-security-architecture-review.md`、`docs/architecture-decisions/ADR-001-kubernetes-resource-event-bus.md`
- 当前分支/提交：`refactor/go-collector-java-server` / `8bdc928`

## 1. 背景与现状事实

当前代码的安全事实（均有代码/配置证据）：

1. **Java 对外 API 完全无认证与授权**
   - `server/pom.xml:24-52` 仅包含 `spring-boot-starter-web`、`spring-boot-starter-jdbc`、`spring-boot-starter-data-redis`、PostgreSQL 驱动、测试依赖；没有 `spring-boot-starter-security`、`spring-security-oauth2-resource-server` 或任何认证库。
   - 仓库中不存在 `SecurityFilterChain`、`OncePerRequestFilter`、`HandlerInterceptor`、`@PreAuthorize`、`@Secured`、登录接口或用户/角色表（全仓库检索无匹配）。
   - `DeploymentController` 的 `POST/PATCH/DELETE`（`server/src/main/java/com/kubepilot/server/controller/DeploymentController.java:52-78`）只校验 `Idempotency-Key` 长度和请求参数；`DeploymentService.writeNamespaceCheck`（`DeploymentService.java:169-173`）仅做全局 `WORKLOAD_NAMESPACE` 配置比较，不能识别用户身份。
   - 其余 `/api/v1/**`（Kubernetes、Audits、Monitoring、Health）同样没有认证保护（`KubernetesController.java:27-73`、`AuditController.java:29-75`、`MonitoringController.java:27-71`、`HealthController.java:27-64`）。
   - 项目当前不会主动返回 401；`DeploymentService.mapWriteStatus` 中的 401 仅来自透传上游状态（`DeploymentService.java:185-190`）。
2. **Java 审计操作者固定为配置值 `DEV_OPERATOR`**
   - `AppProperties.getDevOperator()` 读取 `DEV_OPERATOR`，默认 `local-dev`（`server/src/main/java/com/kubepilot/server/config/AppProperties.java:39-41`）。
   - `DeploymentService.idempotentWrite` 调用 `auditService.acquire(..., properties.getDevOperator(), ...)`（`DeploymentService.java:86-92`）。
   - `.env.example:22` 写有 `DEV_OPERATOR=local-dev`；`README.md:193` 明确“当前没有用户认证与多租户体系，`DEV_OPERATOR` 仅作为审计标识”。
3. **Go 内部接口完全无认证，默认监听所有网卡**
   - `collector/internal/config/config.go:16-24` 默认 `COLLECTOR_HOST=0.0.0.0`、`COLLECTOR_PORT=8001`。
   - `collector/cmd/collector/main.go:24-29` 直接 `ListenAndServe()`，无 TLS、无认证中间件。
   - `collector/internal/server/server.go:34-169` 所有 `/internal/v1/**` 路由（包括 `POST/PATCH/DELETE deployments`）没有任何认证检查；`/healthz` 与 `/internal/v1/healthz` 同样公开。
4. **Java → Go 无服务身份**
   - `CollectorClient` 构造与请求只设置 `Accept`、`Content-Type` 等头（`server/src/main/java/com/kubepilot/server/client/CollectorClient.java:27-39,61-79`），没有 Token、mTLS 或签名。
   - `AppProperties` 中只有 `COLLECTOR_BASE_URL` 与超时配置（`AppProperties.java:62-72`）；Go 配置只有 Host/Port/Kubeconfig/K8SContext（`collector/internal/config/config.go:9-24`）。
5. **无网络隔离与部署清单**
   - 仓库只有 `deploy/docker-compose.yml`（仅 postgres、redis，且端口发布到宿主机）、`deploy/kind/cluster.yaml`、`deploy/monitoring/*`、`deploy/rbac/kubepilot-api.yaml`；没有 KubePilot 应用自身的 Dockerfile、Kubernetes Deployment/Service/Ingress/NetworkPolicy 或 Helm chart（`docs/architecture.md:107`）。
   - 当前 Java 与 Go 作为宿主机进程运行：Java 默认 `0.0.0.0:8000`（`application.yml:14-16`），Go 默认 `0.0.0.0:8001`，Vite 开发服务器默认 `0.0.0.0:5173` 并代理 `/api` 到 `http://localhost:8000`（`frontend/vite.config.ts:6-14`）。
6. **前端无登录与令牌处理**
   - `frontend/src/api/http.ts:4-8` 的 Axios 实例只有 `baseURL: '/api/v1'`、超时与 `Accept` 头，无 `Authorization` 拦截器。
   - `frontend/src/router/index.ts:9-32` 无路由守卫；`frontend/src/layouts/AppLayout.vue:37` 的账户信息是静态展示。
   - `frontend/package.json:6-10` 没有测试脚本，也没有认证相关依赖。
7. **项目当前没有身份提供方**
   - 仓库与部署文件中没有 Keycloak、Dex、OAuth2/OIDC Server、LDAP 或类似服务；没有用户表；`APP_ENV=development` 仅出现在 `.env.example:2`，当前 Java 与 Go 代码均未读取 `APP_ENV` 做环境隔离。
   - 本 ADR 不虚构任何已经存在的 OIDC/Keycloak 服务；如果推荐路线涉及外部身份提供方，会明确标注其为“未部署前置条件/可选升级”。

## 2. 目标与安全原则

1. `/api/v1/**` 除明确的存活/就绪探针外，必须认证后才能访问；默认拒绝（deny by default）。
2. 读写分离：只读角色不能执行 Deployment 写操作；写操作要求显式角色 + 命名空间限制 + 幂等 + 审计。
3. 生产环境禁止：匿名写操作、默认放行、固定 `DEV_OPERATOR`、默认口令/默认账号、无认证的服务间调用。
4. 审计必须记录真实认证主体（stable subject），可追溯到签发方、用户名/显示名、角色与认证方式；不得以配置字符串替代身份。
5. Java 是唯一对外 API 与授权决策点；Go 内部接口只能被已认证的内部调用方访问，不能绕过 Java 的校验/审计。
6. 方案必须可实施于当前项目：先本地开发，再 Docker 网络，再未来 Kubernetes 部署；不能仅靠把监听地址改成 `127.0.0.1` 宣称解决。
7. 不依赖未部署的外部服务作为当前唯一可运行方案；同时保留未来接入外部 OIDC 的兼容路径。

## 3. 方案比较

| 方案 | 身份签发方 | 身份验证方 | 优点 | 缺点/适用性 | 当前项目判断 |
|---|---|---|---|---|---|
| A. 外部 OIDC / OAuth2 身份提供方 | 外部 IdP（如企业 SSO、Keycloak、Dex 等，**当前未部署**） | Java Spring Security OAuth2 Resource Server 通过 issuer/JWKS 验证 JWT；前端走 Authorization Code + PKCE | 成熟、支持 SSO/MFA、用户生命周期集中管理；生产最佳实践 | 需要部署/运维或对接外部 IdP；当前仓库无 IdP、无网络/账号资料；本地开发需要额外容器或 mock | 适合有企业 IdP 的长期方案；当前不能作为唯一可立即落地的方案，需用户确认是否具备/计划部署 IdP |
| B. Java 自包含账号 + JWT Resource Server（推荐基线） | Java 内置 `AuthService` 签发短期签名 JWT（RS256/EdDSA）；账号存 PostgreSQL，密码哈希（Argon2id/BCrypt） | Java Spring Security Resource Server 验证 JWT（签名、iss、aud、exp、nbf、roles claim） | 不依赖外部服务，可在当前项目完整实施；复用现有 PostgreSQL；未来可切换外部 OIDC（保持 Resource Server 验证方式与角色映射） | 需要新增账号表/登录接口/前端登录与令牌管理；需要自行实现密码策略、登录限流、密钥轮换；安全责任在项目自身 | **推荐作为当前阶段可实施基线**（需新增数据库表，须用户批准 Schema 变更后实施） |
| C. 开发阶段受控认证适配 | Java 开发配置中的受控开发用户（`.env` 显式配置，无默认账号）签发短时 JWT 或等价认证 | 与 B 相同的 Spring Security 过滤链与 `SecurityContext` | 本地开发简单，不需要真实 IdP 或管理账号库；开发与生产共用权限模型与测试 | 仅限 `APP_ENV=development`；不能在生产启用；必须显式配置，不能默认放行 | **仅作为开发模式**，与 B 共用认证/授权代码路径；生产关闭 |

### 推荐结论

- **当前推荐组合：B（生产/完整基线）+ C（仅本地开发适配）**。两者共用同一套 Spring Security 认证授权链、角色模型、`SecurityContext`、审计身份提取和接口权限矩阵，避免“开发一套、生产一套”的权限差异。
- 如果用户已有或计划立即部署外部 OIDC/OAuth2（方案 A），则保留同一套 Resource Server 与角色映射，只需把令牌签发/验证来源切换为外部 issuer/JWKS，前端改为 OIDC 登录流程；该情况需要用户提供具体 Issuer/JWKS/Client 配置后才能实施，当前不能假设其存在。
- 无论选择 A 还是 B，生产环境都不得保留匿名访问、固定 `DEV_OPERATOR` 或默认开发账号。

## 4. 推荐的身份认证与授权设计

### 4.1 用户身份由谁签发和验证

**推荐方案 B（自包含账号 + JWT Resource Server）时：**

- **签发方**：Java 内的 `AuthService`（新增模块，例如 `com.kubepilot.server.security` / `auth`）为通过账号密码校验的用户签发短期访问 JWT；签发密钥为 RS256 或 EdDSA 非对称密钥，私钥只放在服务端配置/Secret 中，不入库、不入 Git、不写日志。
- **验证方**：同一 Java 服务的 Spring Security OAuth2 Resource Server 验证 JWT 签名与声明；验证逻辑与未来外部 OIDC 兼容（通过 issuer/audience/roles claim 配置）。
- **账号存储**：PostgreSQL 新增受控表（建议 `auth_users`、`auth_user_roles`），密码使用 Argon2id（或 Spring Security 支持的 BCrypt）哈希；无默认账号/默认密码；初始管理员通过一次性受控引导流程创建。
- **JWT 声明**：`sub`（稳定用户 ID，推荐 UUID）、`preferred_username`/`name`（展示名）、`roles`（`VIEWER`/`OPERATOR`/`ADMIN`）、`iss`、`aud`、`iat`、`exp`、`jti`；不放入密码、令牌、集群凭据等敏感信息。
- **令牌生命周期**：访问 JWT 建议 15 分钟；刷新令牌/会话使用 `HttpOnly + Secure + SameSite` Cookie（或短期重新登录），刷新令牌可撤销并轮换；登出/禁用用户后令牌在短 TTL 内失效（可增加 `jti` 黑名单或版本号）。
- **前端**：访问令牌保存在内存（避免长期 localStorage 被 XSS 读取），`http.ts` 统一加 `Authorization: Bearer <token>` 拦截器；401 清理状态并跳转登录页；前端隐藏无权限按钮只是体验优化，后端必须强制校验。是否需要刷新令牌 Cookie 与 CSRF 防护在实现阶段一起设计。

**如果选择方案 A（外部 OIDC）时：**

- 外部 IdP 签发 JWT；Java 只作为 Resource Server，通过 `AUTH_ISSUER_URI` / JWKS 公钥验证，不接触用户密码。
- 角色从 IdP 的 `roles`/`groups` 声明映射为 `VIEWER`/`OPERATOR`/`ADMIN`；映射表需明确且默认拒绝未知角色。
- 当前没有该类 IdP，实施前必须由用户提供具体 IdP 与配置；不得在代码中写死虚构的 issuer。

### 4.2 Java 如何识别用户身份

1. Servlet 过滤链：Spring Security `SecurityFilterChain` 对所有 `/api/v1/**` 默认 `authenticated()`；仅 `/api/v1/health/live`、`/api/v1/health/ready` 显式放行（见 4.4 和 4.7 的探针策略）。
2. 无有效/缺失/过期 JWT：返回 **401 Unauthorized**，响应仍使用统一信封 `{"code":"unauthorized","message":"Authentication required","data":null,"error":{"code":"unauthorized","message":"Authentication required"}}`（在 `GlobalExceptionHandler` 或 `AuthenticationEntryPoint` 中实现，不能返回默认 HTML 错误页）。
3. 已认证但缺少所需角色：返回 **403 Forbidden**，统一信封 `forbidden`。
4. 通过认证后，从 `SecurityContextHolder.getContext().getAuthentication()` 获取主体；新增 `ActorProvider` 组件统一提取 `Actor`（`subject`、`issuer`、`username`、`roles`、`authMethod`），供业务与审计使用。
5. 禁用 CORS 信任作为安全边界：`AppConfig.corsConfigurer`（`AppConfig.java:30-42`）只影响浏览器跨域行为，不能阻止 curl/服务端请求；生产环境需收紧 `CORS_ORIGINS` 并启用 HTTPS。

### 4.3 角色如何映射到权限

建议三个角色（名称和审计查看范围需用户确认）：

| 角色 | 语义 | 权限范围 |
|---|---|---|
| `VIEWER` | 只读观察者 | Kubernetes 查询、Deployment 读/跟踪、Monitoring 查询；不可读审计详情（推荐，避免泄露请求载荷），不可写 |
| `OPERATOR` | 运维操作者 | 包含 `VIEWER` 权限；可读审计；可在 `WORKLOAD_NAMESPACE` 内创建/修改/删除 Deployment（仍需 `Idempotency-Key`、`resource_version`、审计） |
| `ADMIN` | 管理员 | 包含 `OPERATOR` 权限；未来可管理账号/角色/系统配置；当前无用户管理 API，先保留角色定义 |

权限映射实现建议：

- 使用 Spring Security 授权规则（URL 级 + 方法级 `@PreAuthorize` 双保险）：
  - URL 级：按 HTTP 方法与路径前缀区分读写；默认 `denyAll`，逐项放行。
  - 方法级：在 `DeploymentService.create/patch/delete` 或 Controller 写方法上要求 `hasAnyRole('OPERATOR','ADMIN')`；避免仅靠 Controller 注解，Service 层也强制。
  - 业务层：`writeNamespaceCheck` 保留，且审计主体从 `ActorProvider` 获取；不得从配置读取 operator。
- 角色来源：JWT `roles` claim（方案 B 由 `AuthService` 根据数据库角色写入；方案 A 从 IdP claim 映射）；未知角色忽略并默认无权限；角色变更在下一次令牌签发/刷新后生效（或在每次请求读取用户状态，取决于实现）。
- 组织/命名空间级授权：当前只有一个 `WORKLOAD_NAMESPACE` 白名单（`AppProperties.getWorkloadNamespace`, 默认 `kubepilot`）；本阶段维持该全局策略，后续如需多命名空间授权再设计 RBAC 到 namespace 的映射。

### 4.4 API 权限矩阵（建议目标状态）

| 接口类型 | 是否需要认证 | 建议角色 | 是否涉及写操作 |
|---|---|---|---|
| Kubernetes 查询（`/api/v1/kubernetes/**`、`/api/v1/nodes/**`） | 是 | `VIEWER`、`OPERATOR`、`ADMIN` | 否 |
| Deployment 读（`GET /api/v1/deployments`、`GET .../{ns}/{name}`、`GET .../tracking`） | 是 | `VIEWER`、`OPERATOR`、`ADMIN` | 否 |
| Deployment 写（`POST /api/v1/deployments`、`PATCH`/`DELETE .../{ns}/{name}`） | 是 | `OPERATOR`、`ADMIN`（且命名空间必须为 `WORKLOAD_NAMESPACE`） | 是 |
| 审计查询（`GET /api/v1/audits/**`） | 是 | `OPERATOR`、`ADMIN`（如需独立只读审计角色可增加 `AUDITOR`） | 否 |
| Monitoring 查询（`GET /api/v1/monitoring/**`） | 是 | `VIEWER`、`OPERATOR`、`ADMIN` | 否 |
| Health（`GET /api/v1/health/live`、`GET /api/v1/health/ready`） | 单独评估：探针可匿名但最小化响应并限制内部访问；不返回依赖拓扑细节给公网 | 单独评估（非业务角色；探针来源/网络白名单） | 否 |

说明：

- 当前实际状态：以上接口**全部无认证**；Deployment 写仅受 Java 命名空间白名单与底层 K8s RBAC 约束，`VIEWER`/`OPERATOR` 无区分。
- `GET /api/v1/health/ready` 当前返回 `dependencies.database.status` 与 `dependencies.redis.status`（`HealthController.java:32-64`），属于依赖拓扑信息；生产建议改为最小 `{"status":"ready|not_ready"}` 或绑定内部管理端口/限制来源；Kubernetes 探针可由 kubelet 访问，不需要业务角色。
- 详细逐接口权限与当前调用链见主报告 `docs/phase-3.0.3.3-security-architecture-review.md` 第 2.7/2.8 节。

## 5. Java → Go 服务间认证设计

### 5.1 威胁模型与不能只改 `127.0.0.1` 的原因

当前威胁：

- 同一局域网内任意主机可访问 `0.0.0.0:8001`，直接调用 Go 的 `POST/PATCH/DELETE /internal/v1/deployments`，绕过 Java `DeploymentValidator`、`writeNamespaceCheck`、`operation_audits` 幂等与审计（`collector/internal/server/server.go:117-150`、`DeploymentService.java:61-167`）。
- 同机其他进程/用户、同 Docker 网络的其他容器、未来同集群其他 Pod 也可能访问 `:8001`。
- Java 调用 Go 无任何凭据，Go 无法区分调用者是 Java、curl 还是其他服务。
- Go 没有 TLS，消息在非回环网络明文传输；服务端也没有请求速率/来源限制。

不能只把 Go 绑定到 `127.0.0.1` 的理由：

1. **Docker 场景**：Java 与 Go 若分属不同容器，各自 loopback 不互通；需要走容器网络。
2. **Kubernetes 场景**：Pod 有独立网络命名空间，必须通过 Service/ClusterIP 网络访问 Go，无法共享 loopback。
3. **同机威胁**：本机任何用户/进程仍可访问 `127.0.0.1:8001`；loopback 不提供调用方身份、不可审计、不能按身份授权。
4. **纵深防御**：网络地址绑定只是降低暴露面，不能替代认证；配置错误或未来部署变化会重新暴露。

### 5.2 可实施的分阶段方案

#### 阶段 1（建议随 Phase 3.0.4 立即实施）：服务间共享密钥 Token + 本地回环 + 命名空间护栏

**协议与实现要点：**

- 生成至少 32 字节（256-bit）高熵随机 Token（例如运维执行 `openssl rand -hex 32`），**不提交 Git**，不写日志，不出现在 URL。
- Java 与 Go 共享配置项（建议命名，需在实现阶段确认）：`COLLECTOR_SERVICE_TOKEN`。
  - 开发：写入本地 `.env`（已被 `.gitignore` 忽略）；`.env.example` 只保留空值/说明，不提供真实默认值。
  - Go 启动时若 Token 为空则**拒绝启动**（fail-closed；开发也需显式配置，不能默认放行）。如确实需要“无认证开发模式”必须显式设置危险开关且仅非生产，建议不提供该开关，直接要求本地生成 Token。
- Java `CollectorClient` 对每个 `/internal/v1/**` 请求附加 `Authorization: Bearer <COLLECTOR_SERVICE_TOKEN>`（或等价的专用内部头）；日志不打印头内容。
- Go 在 `internal/server` 外层增加认证中间件：
  - `/healthz` 保持最小化存活响应（可匿名）用于探针；
  - 其余 `/internal/v1/**`（含 `/internal/v1/healthz` 与读写/跟踪接口）必须携带正确 Token；
  - 使用常量时间比较（`crypto/subtle.ConstantTimeCompare`）避免时序侧信道；
  - 缺失/错误返回 401 JSON 错误（新增内部错误码如 `unauthorized`，保持内部 JSON 契约，不泄露细节）；记录认证失败计数/日志但不记录 Token；
  - 支持轮换：Go 可配置当前 Token 与上一 Token 的短暂双接受窗口，完成切换后移除旧值；Java 侧同步更新。
- Go 写接口额外护栏：读取 `WORKLOAD_NAMESPACE`（与 Java 同名配置，或专用 `COLLECTOR_WORKLOAD_NAMESPACE`），在 `CreateDeployment`/`PatchDeployment`/`DeleteDeployment` 入口校验目标 namespace；不匹配返回 403。不得仅依赖 Java 侧校验。
- 开发环境网络暴露收敛：`COLLECTOR_HOST` 在本地开发默认改为 `127.0.0.1`（`collector/internal/config/config.go:19` 当前默认 `0.0.0.0`；`.env.example:7` 需同步说明）；在 Docker 容器内显式设置 `COLLECTOR_HOST=0.0.0.0` 并依赖内部网络 + Token，不向宿主机发布 8001 端口。
- 测试：Go 单测覆盖无 Token/错误 Token/正确 Token、写接口命名空间拒绝；Java 单测/集成测试断言 `CollectorClient` 发送 Token、缺失令牌配置启动失败。

**限制：** 明文网络上的 Bearer Token 仍可能被窃听；因此阶段 1 必须配合回环绑定（本地）或受信任内部网络，且是生产 mTLS 之前的过渡基线，不宣称最终形态。

#### 阶段 2（生产 Kubernetes / Docker 网络）：mTLS + NetworkPolicy + 最小权限

- **传输加密与双向身份**：Java → Go 使用 TLS mTLS：
  - 准备内部 CA（未来 Kubernetes 可使用 cert-manager 或企业 PKI 签发；**当前仓库与集群未安装 cert-manager，属于部署前置条件，不得假设已存在**）。
  - Go 提供服务器证书，仅信任该内部 CA；Java 校验 Go 证书的 SAN/DNS（如 `collector.kubepilot-system.svc`）和 CA，不得关闭证书校验（不以 `InsecureSkipVerify` 规避）。
  - Go 要求客户端证书，并校验 Java 客户端证书的 SAN/SPIFFE ID（如 `spiffe://.../ns/kubepilot-system/sa/kubepilot-server` 或约定 CN/SAN）；无有效客户端证书返回 401/403。
  - TLS 最低版本 1.2（建议 1.3）；证书与私钥从 Secret/文件挂载读取，支持轮换；Token 可作为额外纵深防御保留或由 mTLS 替代，需安全评审决定。
- **网络隔离**：
  - Kubernetes：Go 以 ClusterIP Service 暴露（禁止 NodePort/LoadBalancer/Ingress 暴露到集群外）；配置默认拒绝的 NetworkPolicy，仅允许来自 Java Pod（namespace + label）到 Go 8001 的入站流量；Java 出站仅允许所需目标（Go、PostgreSQL、Redis、Prometheus、Kubernetes API 视部署形态）。
  - Docker Compose（未来容器化）：Java 与 Go 放入同一内部 bridge 网络（internal: true 或仅发布 Java 入口端口），不发布 Go 8001 到宿主机；数据库/Redis 也避免不必要地发布到公网。
  - 本地开发：Java/Go 均绑定回环并启用 Token。
- **Kubernetes 身份与 RBAC**：
  - 继续使用受限 ServiceAccount/kubeconfig；`deploy/rbac/kubepilot-api.yaml` 的 Role 仅限 `kubepilot` 命名空间写 Deployment（`deploy/rbac/kubepilot-api.yaml:54-65`），ClusterRole 仅只读（`23-37`）；生产可进一步拆分只读/写入 ServiceAccount（需单独阶段确认 RBAC 变更；本阶段不修改）。
  - Go Pod 使用独立 ServiceAccount，Java Pod 使用自己的 ServiceAccount；最小权限、只读根文件系统/非 root 等容器加固在部署阶段实施。
- **健康探针**：Kubernetes liveness/readiness 访问 `/healthz`（最小响应）或允许 kubelet 来源；业务 `/api/v1/health/*` 是否需要令牌按主报告 4.4 策略确认。

### 5.3 方案对比（服务间认证）

| 机制 | 保护能力 | 部署复杂度 | 适用阶段 | 结论 |
|---|---|---|---|---|
| 仅监听 127.0.0.1 / 仅内部网络 | 降低暴露面，无调用者身份 | 低 | 本地辅助 | **不足够**，不能单独作为认证方案 |
| 共享密钥 Bearer Token（+回环/受信网络） | 认证调用方、可轮换、实现简单 | 低 | 本地开发、Docker 内部、短期过渡 | **阶段 1 推荐**；生产需配合 TLS/mTLS 与网络策略 |
| mTLS（内部 CA + 客户端证书校验） | 双向身份、加密、抗窃听/中间人 | 中-高（CA/证书/轮换） | 生产 Kubernetes/Docker | **阶段 2 生产目标** |
| NetworkPolicy / 容器网络隔离 | 限制可达来源，不提供身份认证 | 中（依赖部署形态） | 所有容器/集群环境 | 必须作为纵深防御与认证叠加 |

## 6. 审计身份改造方案

### 6.1 现状与调用链

当前写操作审计链路：

```text
DeploymentController.create/patch/delete
  → DeploymentService.create/patch/delete
    → DeploymentService.idempotentWrite(...)
      → auditService.acquire(requestId, action, name, namespace,
            properties.getDevOperator(), requestData)   // DeploymentService.java:88-92
        → AuditService.acquire(...)                     // AuditService.java:65-102
          → fingerprint(action, resourceName, namespace, operator, requestData)
          → INSERT operation_audits(operator=配置值, status=PENDING, request_id, fingerprint, ...)
      → CollectorClient.post/patch/delete → Go → Kubernetes
      → auditService.finish(audit, SUCCESS/FAILED/UNKNOWN, ...)
```

证据：

- `DeploymentService.java:90-91` 直接传入 `properties.getDevOperator()`，无 `Authentication`/`Principal` 参数。
- `AppProperties.java:39-41` 默认 `local-dev`；`.env.example:22`、`docs/development.md:115,186`、`docs/architecture.md:83`、`README.md:146` 均说明其只是标签。
- `AuditService.java:65-102` 中 `operator` 是普通字符串参数，直接写入 `operation_audits.operator`（`schema.sql:7`）；指纹包含 `operator`（`AuditService.java:284-291`）。
- `AuditService.toAuditInfo` 返回 `operator`（`AuditService.java:232-247`）；`toStatusInfo` 不返回 operator（`249-263`）。
- 审计查询接口无权限校验，`AuditService.list/getAudit/getRequestStatus` 直接查询数据库（`AuditController.java:29-75`、`AuditService.java:127-174`）。
- 现有测试 `DeploymentServiceTest.java:38` 通过 mock `properties.getDevOperator()` 固定返回 `local-dev`。

### 6.2 目标改造

1. **身份来源**：`DeploymentService.idempotentWrite` 不再读取 `AppProperties.getDevOperator()`；改为从 `ActorProvider` 获取当前认证主体 `Actor`。若未认证或无法获取主体，直接拒绝（Controller 层应已被安全过滤链拦截返回 401；Service 层再防御性抛出 401/403，绝不回退到默认值）。
2. **删除/废弃 `DEV_OPERATOR`**：实现阶段移除 `AppProperties.getDevOperator()` 及 `.env.example` / README / docs 中的配置说明；生产若仍存在该变量不参与身份，且安全默认不因它放行。
3. **审计数据字段（建议 Schema 变更，需用户确认；本阶段不改 Schema）**：
   - 在 `operation_audits` 增加：`operator_subject VARCHAR(255)`（稳定 subject，如 UUID 或 `issuer|sub`）、`operator_issuer VARCHAR(255)`、`operator_display VARCHAR(255)`、`auth_method VARCHAR(32)`（`jwt`/`oidc`/`dev` 等）；保留现有 `operator` 字段作为兼容/展示（可存 username 或 subject），历史记录标注为 legacy 配置标签。
   - `request_data` 继续脱敏（`AuditService.sanitize`，`AuditService.java:370-389`）。
4. **幂等指纹**：当前指纹包含 `operator` 字符串（`AuditService.java:284-291`）。改造后应使用稳定、不可变的认证主体标识（建议 `operator_subject` 或 `issuer + sub`）参与指纹；不要把角色列表放进指纹（同一用户角色变更不应改变同一请求的幂等语义）。注意：切换后历史 `local-dev` 记录与新身份指纹不匹配，旧 key 重放将返回 409，这是可接受的兼容行为，需在发布说明中写明，不自动改写历史审计。
5. **审计查询授权**：`/api/v1/audits/**` 要求 `OPERATOR`/`ADMIN`（或确认后的 `AUDITOR` 角色）；可进一步实现按 namespace/操作者范围的查询策略；至少不能匿名读取全部审计与请求载荷。`getRequestStatus` 也需认证，后续可加操作者归属校验（同一幂等 key 只对归属者或管理员可见）。
6. **审计写入与异常**：保留现有 `PENDING → SUCCESS/FAILED/UNKNOWN` 状态机与数据库唯一约束幂等（`AuditService.java:65-125`、`schema.sql:18`）；身份提取失败时应在 `acquire` 之前拒绝，不产生无主审计；审计完成写入失败仍按现有 503 提示人工核验（`DeploymentService.java:142-165`）。
7. **登录/授权事件审计（可选增强）**：后续可增加认证失败、越权 403、账号管理等安全审计事件；当前只审计 Deployment 写操作，不声称已有安全事件审计。

### 6.3 验收检查

- 任意匿名请求调用 Deployment 写接口 → 401，且不会调用 Go、不会写入 `operation_audits`。
- 以 `VIEWER` 身份调用 Deployment 写接口 → 403，不产生写操作。
- 以 `OPERATOR` 身份写 `WORKLOAD_NAMESPACE` → 成功，`operation_audits.operator_subject`/`operator` 记录真实主体（不是 `local-dev`），`request_data` 已脱敏。
- 同一 `Idempotency-Key` 同一用户重试 → 返回缓存结果；另一用户使用同一 key → 指纹不同返回 409。
- 审计查询匿名 → 401；`VIEWER` → 403（若采用最小权限）；`OPERATOR`/`ADMIN` → 200。

## 7. 开发模式与生产模式的区别

| 项目 | 开发模式（`APP_ENV=development`，本地） | 生产模式（`APP_ENV=production`，未来部署） |
|---|---|---|
| 身份来源 | 方案 C：显式配置的受控开发用户（如 `.env` 中 `DEV_AUTH_USERS` 列出用户名/强密码/角色）或本地测试账号；由 Java dev auth adapter 签发短时 JWT；同一 Spring Security 验证链 | 方案 B：PostgreSQL `auth_users` + Argon2id/BCrypt 哈希 + `AuthService` 签发 JWT；或方案 A：外部 OIDC IdP 签发 JWT（需用户确认并配置） |
| 默认账号/默认密码 | 无默认账号、无默认密码；不配置则无法登录（接口仍 401） | 严禁默认账号/默认密码；管理员通过一次性受控引导流程创建；首次登录强制改密（建议） |
| 匿名访问 | **不允许**；所有业务 API 需要认证（health 探针除外，遵循最小响应） | **不允许**；默认拒绝 |
| `DEV_OPERATOR` | 不再作为审计身份；不参与鉴权 | 禁止存在/禁止使用；审计只认真实认证主体 |
| 登录入口 | `POST /api/v1/auth/login`（或明确命名的 dev 登录端点），仅开发 profile 启用；严格校验配置 | 方案 B 的登录接口或方案 A 的 OIDC 回调；开发登录端点禁用 |
| 令牌签名密钥 | 本地生成的开发密钥/随机密钥，仅存 `.env`（已被 Git 忽略）；不提交 | K8s Secret/受控密钥管理，RS256/EdDSA 私钥；支持 key id 轮换；不入库/不入日志/不入镜像 |
| 前端 | 本地登录页 + Bearer Token；Vite 代理仅本地 | HTTPS 终止；登录页/SSO；严格 CORS_ORIGINS；安全响应头；不允许将开发服务器暴露生产 |
| Go 服务监听 | 默认 `COLLECTOR_HOST=127.0.0.1`（需显式改配置才对外）；Token 仍必须配置 | 容器内 `0.0.0.0` 仅集群内部 Service + NetworkPolicy；mTLS（阶段 2）+ Token 纵深防御；不暴露 NodePort/Ingress |
| Java → Go | `COLLECTOR_BASE_URL=http://127.0.0.1:8001` + `COLLECTOR_SERVICE_TOKEN` | 内部 Service DNS + mTLS（阶段 2）；Token 可选保留；仅 Java Pod 可访问 Go 端口 |
| 配置校验 | 缺 Token/认证配置时明确报错，不静默放行 | 启动时 fail-fast：缺少认证配置、使用开发开关、启用 dev 登录端点、存在默认密钥/默认口令均拒绝启动 |
| 数据库/凭据 | 本地 `.env`；`POSTGRES_PASSWORD` 占位需替换；不提交 | Secret 注入；数据库最小权限账号；轮换策略；备份与审计权限分离 |

### 7.1 开发环境如何测试认证流程（未来实施后执行；本阶段未实施）

1. 在 `.env` 配置开发用户（示例仅说明，不含真实默认值）：
   ```dotenv
   APP_ENV=development
   DEV_AUTH_USERS=viewer:REPLACE_WITH_STRONG_PASSWORD:VIEWER,operator:REPLACE_WITH_STRONG_PASSWORD:OPERATOR
   AUTH_JWT_SIGNING_KEY=REPLACE_WITH_LOCALLY_GENERATED_KEY
   COLLECTOR_SERVICE_TOKEN=REPLACE_WITH_OPENSSL_RAND_HEX_32
   COLLECTOR_HOST=127.0.0.1
   ```
   （实际配置名称/格式在实现前由安全评审确认；`.env.example` 只保留占位符，不提供可用默认凭据。）
2. 启动 Go（读取同一 `COLLECTOR_SERVICE_TOKEN`，默认只监听 `127.0.0.1:8001`）与 Java。
3. 负向测试：
   - 不带 Token 调用 `GET /api/v1/kubernetes/cluster` → 401。
   - 不带 Token 调用 `POST /api/v1/deployments` → 401，且 Go 未被调用、审计表无新增。
   - 用 `VIEWER` 令牌调用 Deployment 写接口 → 403。
   - 直接用 curl 调用 `POST http://127.0.0.1:8001/internal/v1/deployments` 不带 `Authorization` → 401；带错误 Token → 401；带正确 Token 但 namespace 非 `kubepilot` → 403。
4. 正向测试：
   - `POST /api/v1/auth/login`（或 dev 登录端点）获取 `VIEWER`/`OPERATOR` 令牌。
   - `OPERATOR` 带 `Idempotency-Key` 创建/更新/删除 `kubepilot` 命名空间 Deployment → 成功；`GET /api/v1/audits` 显示真实操作者（不是 `local-dev`）。
   - `VIEWER` 调用只读接口 → 200；调用审计接口按角色策略返回 200 或 403。
5. 自动化测试（后续阶段补充，本阶段未运行）：
   - Java：`spring-security-test` + MockMvc 覆盖 401/403/校验/审计身份/幂等；Go 测试覆盖 Token 校验、缺失 Token 启动失败、写命名空间护栏；更新现有 `ApiContractWebMvcTest`（当前 `standaloneSetup` 不经过安全过滤链，`ApiContractWebMvcTest.java:57-65`）。
   - 标记：上述测试**当前不存在**，仅在方案中列出。

## 8. 生产环境密钥、Token 与配置管理

1. **绝不提交真实密钥**：`.env` 已在 `.gitignore`；`.env.example` 只保留占位符；`DEV_OPERATOR` 移除；不得在镜像、ConfigMap、代码、日志、错误响应中放入 Token/密码/私钥/kubeconfig。
2. **Kubernetes Secret**：未来部署时使用 Secret 挂载或环境变量注入（启用静态加密与 RBAC 限制读取）；JWT 私钥、`COLLECTOR_SERVICE_TOKEN`、数据库密码、Kubernetes 凭据分别管理；不为方便把所有密钥塞进同一个 ConfigMap。
3. **Kubernetes 集群凭据**：Go 优先使用 in-cluster ServiceAccount（`collector/internal/k8s/service.go:68-102` 当前已支持），避免挂载管理员 kubeconfig；本地/远程演练继续使用 `scripts/configure-kubepilot-credentials.sh` 生成的 8 小时 TokenRequest 短期令牌（`scripts/configure-kubepilot-credentials.sh:6-14,49-59`），不提交 kubeconfig。
4. **密钥轮换**：
   - JWT 签名密钥：使用 `kid` 支持多公钥并存，旧密钥在最长令牌有效期后退役。
   - `COLLECTOR_SERVICE_TOKEN`：支持双 Token 接受窗口（Go 接受当前+上一 Token），先切换调用方再移除旧值。
   - mTLS 证书：内部 CA 签发短周期证书并自动轮换（实现阶段选择 cert-manager 或运维脚本，不得假设当前已有）。
   - 数据库密码/kubeconfig Token 定期轮换；旧 Token 失效策略记录清楚（当前 TokenRequest 令牌到期前不能单独即时撤销，`docs/development.md:120`）。
5. **配置 fail-fast**：`APP_ENV` 当前仅在 `.env.example:2`，代码未使用；实现阶段必须让生产 profile 校验认证/服务 Token/密钥是否配置，缺失即拒绝启动；禁止开发登录端点在非开发环境注册。
6. **传输与边界**：生产入口必须 HTTPS（TLS 终止在 Ingress/网关或应用），内部 Java→Go 阶段 2 使用 mTLS；不要将 Go 内部端口、Prometheus、PostgreSQL、Redis 直接暴露公网；Kubernetes 使用 NetworkPolicy；健康检查与 metrics 与管理面分离或限制访问。
7. **最小权限**：数据库账号区分应用账号与迁移/管理账号；审计查询与写操作权限分离；Go 使用受限 ServiceAccount（当前 `deploy/rbac/kubepilot-api.yaml`：读集群范围、仅 `kubepilot` 命名空间写），不得以管理员 kubeconfig 运行。

## 9. 实施顺序与前置条件

1. **用户确认本 ADR 的关键决策**（见下图/主报告第 9 节）：选择方案 B（自包含账号）还是 A（外部 OIDC，如已有 IdP）；角色与审计访问权限；服务间认证阶段 1 Token 是否立即实施；审计 Schema 变更批准。
2. **Phase 3.0.4-A（Java 认证授权基线）**：引入 Spring Security 依赖，新增认证/授权过滤链、`ActorProvider`、401/403 统一信封、登录接口（按确认方案）、角色权限矩阵、前端登录与令牌拦截器、审计身份改造（含用户确认后的 Schema 迁移）、测试。
3. **Phase 3.0.4-B（Go 内部安全与服务间认证）**：Go 认证中间件、Token 校验、fail-closed 配置、写接口命名空间护栏、本地默认回环监听；Java `CollectorClient` 携带服务 Token；补齐 Go/Java 测试。
4. **Phase 3.0.4-C（生产网络与 mTLS）**：在确定容器/部署形态后，增加 Docker 内部网络/Kubernetes Deployment/Service/NetworkPolicy，配置 mTLS 与密钥轮换；在此之前不得宣称生产可部署。
5. **之后**才进入 Kafka/Informer 阶段（ADR-001）；安全基线是 Kafka 阶段前置条件。

## 10. 需要用户确认的设计决策

1. **身份来源**：采用推荐的 **方案 B（Java 自包含账号 + JWT Resource Server）**，还是已有/计划部署外部 OIDC（方案 A）？若选 A，请提供 IdP 类型与 Issuer/JWKS/Client 信息；若选 B，是否批准新增账号相关数据库表。
2. **角色模型**：是否接受 `VIEWER` / `OPERATOR` / `ADMIN` 三个角色？审计查询允许哪些角色（`VIEWER` 是否可读审计，还是仅 `OPERATOR`/`ADMIN`/独立 `AUDITOR`）？
3. **服务间认证**：是否批准阶段 1 采用共享密钥 Bearer Token（`COLLECTOR_SERVICE_TOKEN`，fail-closed、开发 `.env` 显式配置、Go 默认回环监听）？生产 K8s 是否以 mTLS + NetworkPolicy 为目标，mTLS 的 CA/证书管理方式（cert-manager 或其他）何时引入？
4. **Go Deployment 写操作**：是否同意短期保留并加固（服务认证 + 命名空间护栏 + 受限 kubeconfig），不迁移到 Kafka/不删除；未来是否考虑迁移到 Java/独立写服务？
5. **审计身份改造**：是否批准后续对 `operation_audits` 增加 `operator_subject`/`operator_issuer`/`operator_display`/`auth_method` 字段并保留 `operator` 兼容？是否接受历史 `local-dev` 记录不自动改写、旧幂等 key 重放返回 409？
6. **Health 暴露策略**：生产 `/api/v1/health/ready` 是否改为最小响应或仅内部访问？是否允许匿名探针？
7. **开发默认值**：是否接受开发环境 Go 默认监听 `127.0.0.1`、本地 `.env` 必须显式配置开发 Token/开发用户（无默认账号/默认密码）？
8. **旧文档归档**：是否同意后续将 Python/FastAPI 时代文档（含 `target.md` 与 Phase 1/2 报告）标注归档或移动，并在本阶段只保留修改清单？

## 11. 后果与风险

- **正面**：默认拒绝、读写角色隔离、真实审计主体、服务间认证与网络隔离形成完整安全基线，不依赖虚构的外部服务；方案 B 可立即落地，未来可切换外部 OIDC。
- **代价/风险**：
  - 方案 B 引入账号表、登录流程与自定义认证实现，需谨慎实现密码哈希、登录限流、令牌刷新/撤销与密钥轮换；安全评审和测试必须充分。
  - 服务间 Token 若缺少 TLS，在非回环网络仍有被窃听风险；必须按阶段 1 限制网络并在阶段 2 升级 mTLS。
  - 需要修改数据库 Schema（新增表/列）和前端（登录页、路由守卫、Authorization 头），并同步更新现有测试；本阶段均未执行，需后续阶段实施。
  - `operation_audits` 历史记录的 `operator` 为 `local-dev`/配置标签，无法事后映射到真实用户；应在迁移说明中明确。
- **未验证声明**：本 ADR 中的认证方案、服务间认证与审计改造均为设计建议，尚未实现、尚未运行测试；现有 Maven 测试全部通过仅代表现有无认证实现的行为（见主报告第 0/10 节），不代表安全方案已验证。
