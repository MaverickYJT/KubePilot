# KubePilot AI Phase 2.1 交付报告：Deployment 管理与操作审计

## 1. 实际修改文件列表

新增：

- `backend/app/api/v1/deployments.py`
- `backend/app/api/v1/audits.py`
- `backend/app/db/models.py`
- `backend/app/schemas/deployment.py`
- `backend/app/services/deployments.py`
- `backend/app/services/audit.py`
- `backend/migrations/versions/0002_operation_audits.py`
- `backend/migrations/versions/0003_audit_error_metadata.py`
- `deploy/rbac/kubepilot-api.yaml`
- `scripts/configure-kubepilot-credentials.sh`
- `tests/test_deployments.py`
- `tests/test_deployments_phase21.py`
- `tests/test_kind_integration.py`
- `frontend/src/api/operations.ts`
- `frontend/src/views/DeploymentsView.vue`
- `frontend/src/views/AuditsView.vue`

修改：

- `.env.example`、`.gitignore`、`README.md`
- `backend/app/core/config.py`
- `backend/app/integrations/kubernetes/client.py`
- `backend/app/main.py`
- `backend/migrations/env.py`
- `docs/architecture.md`、`docs/development.md`
- `frontend/src/layouts/AppLayout.vue`、`frontend/src/router/index.ts`、`frontend/src/types/api.ts`

工作区内原有第一阶段修复文件保持原状继续存在；本报告不把它们重复归为 Phase 2.1 代码变更。

## 2. 新增 API 列表

所有路径使用 `/api/v1` 前缀，响应遵循既有 `ApiResponse` Envelope。

| 方法 | 路径 | 行为 |
|---|---|---|
| GET | `/deployments` | 列表，支持 `namespace`、`name`、`label_selector` |
| GET | `/deployments/{namespace}/{name}` | 查询 Deployment 详情 |
| POST | `/deployments` | 创建，namespace 必须等于 `WORKLOAD_NAMESPACE`（默认 `kubepilot`） |
| PATCH | `/deployments/{namespace}/{name}` | 更新副本数、镜像、CPU/内存 Requests/Limits |
| DELETE | `/deployments/{namespace}/{name}` | 删除指定 Deployment |
| GET | `/audits` | 审计列表，支持 namespace、resource_type、resource_name、operation、status、start_time、end_time、page、page_size，返回 items/total/page/page_size |
| GET | `/audits/{audit_id}` | 审计详情，只读 |

Deployment 数据经 Pydantic DTO 转换，不直接把 Kubernetes Python Client 对象返回前端。资源配置使用 Kubernetes Quantity 表达式并检查合法性及 Request 不大于 Limit；副本数范围为 0–100。默认 Deployment 策略为 RollingUpdate。创建请求不能提交任意 YAML 或高风险 Pod 配置。

## 3. 数据库表结构和 Migration

新增 PostgreSQL `operation_audits` 表：

| 字段 | 类型/用途 |
|---|---|
| `id` | Integer 主键 |
| `action` | CREATE / UPDATE / DELETE |
| `resource_type` | Deployment 资源类型 |
| `resource_name` | 资源名称 |
| `namespace` | Namespace |
| `operator` | 配置的操作者标签 |
| `request_data` | PostgreSQL JSONB，脱敏后的请求内容 |
| `status` | PENDING / SUCCESS / FAILED |
| `error_type` | 脱敏错误类别 |
| `error_message` | 脱敏错误信息 |
| `created_at` | 创建时间 |
| `finished_at` | 完成时间，可空 |
| `updated_at` | ORM 更新时间 |

Migration 沿用现有 `backend/migrations/` 目录：`0002_operation_audits` 新建表和索引；`0003_audit_error_metadata` 增加 `error_type`、`finished_at`。本次已执行 `alembic upgrade head` 到本地 PostgreSQL，`alembic current` 输出 `0003_audit_error_metadata (head)`。未手工改表结构。

## 4. RBAC 设计及权限验证

本机确认：kind `v0.34.0-alpha+1a24c920705ced`，客户端 kubectl `v1.37.2`，目标 kind API Server `v1.37.0`。RBAC 清单位于 `deploy/rbac/kubepilot-api.yaml`：

- ServiceAccount：`kubepilot-system/kubepilot-api`。
- ClusterRole/ClusterRoleBinding：对 Nodes、Pods、Events、Deployments、ReplicaSets 授予集群范围只读 `get/list/watch`；另只读 `/version` 非资源 URL。该集群范围读取是跨 Namespace 查询的必要条件，明确不是 namespace-scoped read。
- Role/RoleBinding：仅在 `kubepilot` Namespace 授予 Deployments `create/patch/update/delete`。不赋予集群级 Kubernetes 资源写权限。
- Linux 主机 FastAPI 使用独立 kubeconfig，不使用开发者的高权限 kubeconfig执行 Deployment 写操作。脚本 `scripts/configure-kubepilot-credentials.sh` 通过 TokenRequest 生成默认 8 小时短期令牌，并写入用户私有目录（父目录 700、文件 600）。实际文件位于用户 home，不在仓库中。轮换通过重跑脚本生成新 token；单纯覆盖文件不会即时撤销旧 TokenRequest token。可等待过期，或删除 ServiceAccount 使身份令牌失效；删除绑定可移除权限。
- `DEV_OPERATOR=local-dev` 是开发环境标识，不是真实用户认证；当前没有登录认证系统。

清单已应用到 `kind-kubepilot`。使用新身份 kubeconfig 执行的 11 项 `kubectl auth can-i` 验证结果：

| 操作 | Namespace | 结果 |
|---|---|---|
| get deployments | kubepilot | yes |
| create deployments | kubepilot | yes |
| update deployments | kubepilot | yes |
| delete deployments | kubepilot | yes |
| get pods | kubepilot | yes |
| get replicasets | kubepilot | yes |
| get events | kubepilot | yes |
| get nodes | 集群级 | yes |
| delete nodes | 集群级 | no |
| create clusterroles.rbac.authorization.k8s.io | 集群级 | no |
| update deployments | default | no |

另外真实 API 调用尝试在 `default` 创建 Deployment，收到 HTTP 403。脚本创建凭据及权限断言全部完成。`lab-calico`、`lab-cilium` 未被修改。

## 5. Deployment 创建、更新、删除的真实 API 响应

真实集成使用受限身份对独立前缀 `kp-phase21-` 测试资源操作，随后已删除测试 Deployment。响应摘录来自真实运行命令，不含令牌：

- 创建：HTTP 201，返回 `{"name":"kp-phase21-db042b2b","namespace":"kubepilot"}`。
- 冲突创建（错误操作审计）：HTTP 409，错误消息 `Kubernetes API request failed`。
- 更新：HTTP 200，响应字段 `replicas=2`、镜像 `registry.k8s.io/pause:3.9`、requests `cpu=100m,memory=24Mi`、limits `cpu=200m,memory=48Mi`。
- 删除：HTTP 200，响应 `{"deleted":true}`。
- 同一资源的审计查询：HTTP 200，返回 4 条记录，状态含 3 条 SUCCESS 和 1 条 FAILED。

真实集成 pytest 也检查了 Kubernetes 创建 Pod、更新副本/镜像/资源、删除和四条对应成功/失败审计记录；完成后清理本次测试资源。

## 6. 操作审计执行流程

1. Pydantic Schema 完成输入校验，Namespace 写入边界检查通过后才创建审计。
2. 写操作先插入并提交 PENDING 审计记录。
3. Service 调用 Kubernetes 原生 Deployment API。
4. 操作成功后写 SUCCESS；失败后写 FAILED、错误类别和固定脱敏错误文案。
5. 客户端仅获得通用错误，不透传 Kubernetes 原始异常、凭据或内部 endpoint。请求 payload 对疑似敏感字段做递归脱敏。
6. 审计接口只读，普通业务 API 无修改/删除审计记录的路由。
7. PostgreSQL 与 Kubernetes 没有跨系统事务。若 Kubernetes 操作成功但审计完成状态提交失败，日志记录 audit ID、资源名和错误类型，审计可能留在 PENDING。需根据日志、请求 payload、集群 Deployment 实态人工核对，再通过受控数据库维护流程修正；不能把 PENDING 等同失败或自动重放。

## 7. 前端页面实现情况

新增 Deployment 管理页和操作审计页，加入 Vue Router 和侧栏导航。Deployment 页面真实调用 API，支持 namespace/name/label selector 筛选、刷新、创建、详情、资源/镜像/副本更新、删除二次确认和错误提示。审计页面支持 namespace、resource type/name、operation/status、时间范围筛选和服务端分页，可查看详情。未使用假数据。

## 8. pytest 实际结果

执行 `./.venv/bin/pytest -q`：**35 passed, 1 skipped, 1 warning**。唯一 skip 是通过环境变量单独启用的真实 kind 集成测试；单元/API 测试使用 Mock/SQLite 覆盖 Schema/Quantity、转换、CRUD、审计生命周期、敏感字段脱敏、Kubernetes 失败和最终审计提交失败。唯一 warning 是 Starlette TestClient 使用 httpx 的弃用提醒。

启用真实测试命令：

```bash
KUBEPILOT_KIND_INTEGRATION=1 \
KUBECONFIG="$HOME/.kube/kubepilot-api.conf" \
K8S_CONTEXT=kubepilot-api \
WORKLOAD_NAMESPACE=kubepilot \
DEV_OPERATOR=local-dev \
./.venv/bin/pytest -q -s tests/test_kind_integration.py
```

结果：**1 passed, 1 warning**。

## 9. npm run build 实际结果

在 `frontend/` 执行 `npm run build`：`vue-tsc -b` 与 Vite 构建成功。Vite 报告 JS chunk 约 1,657.71 kB（gzip 约 549.49 kB），超过默认 500 kB 建议阈值；构建不因此失败。

## 10. 真实 kind 集成测试结果

已在 `kubepilot` kind 集群使用 ServiceAccount 专用 kubeconfig 实际执行：

1. 受限身份的 RBAC can-i 读取 Deployment 通过。
2. 创建独立测试 Deployment 成功。
3. 验证关联 Pod 实际生成。
4. 更新副本数成功。
5. 更新镜像成功。
6. 更新 CPU/Memory requests/limits 成功。
7. 删除本次创建的 Deployment 成功。
8. 审计 API 返回本次资源对应审计记录。
9. 尝试在 `default` Namespace 创建 Deployment 返回 403；delete Node/create ClusterRole 权限检查为 no。
10. 对重复创建的冲突写请求返回 409，且存在 FAILED 审计记录。

清理仅涉及本次创建的 `kp-phase21-*` Deployment；没有删除、重置或改动 `lab-calico`、`lab-cilium` 或非本次创建的 Deployment。kind 内没有 Kubepilot 应用部署。

## 11. 状态区分

| 范围 | 已实现 | 自动化测试 | 真实环境验证 |
|---|---|---|---|
| Deployment CRUD、DTO、校验、审计 | 是 | 是，Mock/SQLite | 是，kind v1.37.0 受限身份 |
| RBAC 最小权限 | 是 | 脚本语法检查 | 是，清单应用 + 11 项 can-i + 跨 namespace 403 |
| 审计 Migration | 是 | 静态 SQL 生成 | 是，PostgreSQL upgrade 到 head |
| 前端页面/API 客户端 | 是 | TypeScript/Vite build | 构建验证；未进行浏览器 DOM/Console 自动化检查 |
| 真实 Deployment 集成测试 | 是 | 可显式执行 | 1 passed，含创建 Pod、更新、删除、成功/失败审计和清理 |

## 12. 遗留问题

- 当前没有用户登录或身份认证，`local-dev` 不能作为可信真实 operator，也没有用户级授权边界。
- RBAC 的集群级只读权限覆盖列明资源，跨 Namespace 查询会暴露该范围数据；如后续不再需要跨 Namespace 查询，应缩小权限。
- TokenRequest token 默认 8 小时；开发者需自行轮换。脚本更新 kubeconfig 不即时撤销旧 token。
- PostgreSQL/Redis 仍为开发 Compose 配置；Redis 无认证不适合作为不可信网络的生产服务。
- 前端构建 JS chunk 大于 Vite 默认阈值；尚未执行浏览器真实渲染、DOM/Console 验收。
- Starlette/httpx 弃用提示仍存在。
- 本阶段未实现调度约束、调度失败分析、GPU、Metrics、认证或 Phase 2.2 内容。

## 13. 是否建议进入 Phase 2.2

**建议：Phase 2.1 验收项已实现，自动化测试、PostgreSQL 迁移、RBAC 权限验证及真实 kind Deployment 生命周期/审计集成均有实际结果。** 建议先进行代码审查，并确认后续阶段需求；当前报告不自动启动 Phase 2.2，等待用户指令。
