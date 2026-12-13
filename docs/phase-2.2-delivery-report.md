# KubePilot AI Phase 2.2 交付报告：Kubernetes 调度约束管理

## 1. 实际修改文件及原因

- `backend/app/schemas/deployment.py`：新增调度规则 DTO、Label key/value 校验、Affinity operator/value 约束、preferred weight 与 tolerationSeconds 校验；Deployment 创建、PATCH、详情 DTO 增加 scheduling。
- `backend/app/services/scheduling.py`：实现 Pydantic DTO 与 Kubernetes 原生 NodeSelector、NodeAffinity、PreferredSchedulingTerm、Toleration 的转换，并生成仅修改显式字段的调度补丁。
- `backend/app/services/deployments.py`：创建 Deployment 时转换调度字段；详情时从真实 PodSpec 还原；PATCH 改为仅提交请求字段并带 resourceVersion，保留其他 Pod Template/Deployment 字段。
- `backend/app/api/v1/node_taints.py`：新增只读 Node Taints API。
- `backend/app/schemas/node.py`：新增 Taints 响应 DTO。
- `backend/app/services/kubernetes.py`：使用 CoreV1Api.read_node 转换 Node Taints，不提供写接口。
- `backend/app/main.py`：注册新增 Node Taints 路由，原有 Nodes 路由保持不变。
- `frontend/src/api/operations.ts`：新增真实 Taints API 请求。
- `frontend/src/types/api.ts`：新增调度表达式、Affinity、Toleration、Taints、Deployment scheduling 类型。
- `frontend/src/views/DeploymentsView.vue`：创建、编辑、详情界面新增调度约束表单；以真实 Node Labels/Taints 辅助选择；编辑只提交有变更的 scheduling，支持显式清空并在保存后重新拉取详情。
- `tests/test_scheduling.py`：覆盖 DTO/operator/取值/边界、对象转换、PATCH 保留/清除、审计和 Node Taints API。
- `tests/test_scheduling_kind_integration.py`：新增 opt-in 真实 kind 测试，覆盖 Selector、Required/Preferred Affinity、Toleration、字段 PATCH 保留、真实 Pod 调度、审计和测试资源清理。
- `tests/test_deployments.py`：更新 Phase 2.1 PATCH 单测，使其与字段级 Patch 请求体匹配。
- `README.md`、`docs/architecture.md`、`docs/development.md`：更新 API、调度语义、RBAC 复用及测试步骤/验证事实。

RBAC YAML、审计 Model、数据库迁移、Node 修改权限均未更改。

## 2. 最终 API 文档

既有 Deployment API 均保留：

| 方法 | 路径 | 行为 |
|---|---|---|
| GET | `/api/v1/deployments` | 列表，支持 `namespace`、`name`、`label_selector` |
| GET | `/api/v1/deployments/{namespace}/{name}` | 获取详情，响应 Pod Template 当前 scheduling |
| POST | `/api/v1/deployments` | 创建，接受可选 `scheduling` |
| PATCH | `/api/v1/deployments/{namespace}/{name}` | 仅更新显式提交字段；支持调度字段 |
| GET | `/api/v1/nodes/{name}/taints` | 只读返回指定 Node 当前 Taints |

既有 `GET /api/v1/kubernetes/nodes` 不变。Node Taints API 返回 `data.name` 和 `data.taints[]`，其中元素含 `key`、`value`、`effect`、`time_added`。节点不存在由 Kubernetes 404 映射处理。所有接口沿用 ApiResponse Envelope。

## 3. Schema 示例

```json
{
  "namespace": "kubepilot",
  "name": "worker-task",
  "replicas": 1,
  "container_name": "worker",
  "image": "registry.k8s.io/pause:3.10",
  "scheduling": {
    "node_selector": {
      "kubepilot.io/workload": "general"
    },
    "node_affinity": {
      "required": [
        {
          "match_expressions": [
            {
              "key": "kubernetes.io/hostname",
              "operator": "In",
              "values": ["kubepilot-worker"]
            }
          ]
        }
      ],
      "preferred": [
        {
          "weight": 80,
          "preference": {
            "match_expressions": [
              {
                "key": "kubernetes.io/os",
                "operator": "In",
                "values": ["linux"]
              }
            ]
          }
        }
      ]
    },
    "tolerations": [
      {
        "key": "dedicated",
        "operator": "Equal",
        "value": "batch",
        "effect": "NoSchedule"
      }
    ]
  }
}
```

Operator 支持 `In`、`NotIn`、`Exists`、`DoesNotExist`、`Gt`、`Lt`。In/NotIn 要求至少一个值；Exists/DoesNotExist 不接收值；Gt/Lt 要求单个整数。Preferred weight 限定 1–100。Toleration operator 只接受 Equal/Exists；effect 可为空或 NoSchedule、PreferNoSchedule、NoExecute；tolerationSeconds 非负且仅适用于 NoExecute。Node 的 match_fields 校验限制为 Kubernetes 支持的 `metadata.name`，不接受 Gt/Lt。

PATCH 不提交 scheduling 时保持全部调度配置；提交对象中的未设置子字段同样保持原值；显式空 node_selector、空 tolerations、空 required/preferred 列表可清除各自字段；`node_affinity: null` 清除亲和性；顶层 `scheduling: null` 清除 Selector、Affinity 和 Tolerations。战略合并列表的 Tolerations 清空通过 replace 标记避免残留旧值。

## 4. Kubernetes 对象转换与更新保护

`scheduling_to_pod_spec` 将 Schema 转成 Kubernetes Python Client 对象；`scheduling_from_pod_spec` 将读取到的 NodeSelector/Affinity/Tolerations 还原为输出 DTO。Pod Affinity、Anti-Affinity、TopologySpreadConstraints 等未实现。

更新过程先读取当前 Deployment 以获取 container name 和 `resourceVersion`，然后构建只包含显式变更的 Strategic Merge Patch：副本数只更新 Deployment spec replicas；镜像/资源只修改目标容器；调度字段逐项进入 Pod Template spec。请求不提交的字段不被回写。resourceVersion 作为并发写前置条件，冲突保留为 Kubernetes 冲突响应，不自动重试。现有 labels、annotations、selector、其他容器配置、资源、未提交调度约束不被完整对象覆盖。

## 5. RBAC 权限检查

未修改 `deploy/rbac/kubepilot-api.yaml`。现有 RBAC 对 Nodes 已有集群级 `get/list/watch`；Node Taints 是 Node 对象读取的一部分，不需新增权限。没有增加 Node update/patch/delete；Deployment 写范围仍为 kubepilot Namespace。

实际在当前 kind 用受限 kubeconfig复核：

- `kubectl --kubeconfig ~/.kube/kubepilot-api.conf auth can-i get nodes` → `yes`
- `... auth can-i patch nodes` → `no`
- Phase 2.1 RBAC 实测 `patch deployments -n kubepilot` → `yes`，`patch deployments -n default` → `no`

## 6. 审计流程

调度字段随 Deployment 请求 Schema 校验后进入 Phase 2.1 现有 `_audited` 流程：提交 PENDING 审计记录，调用 Kubernetes Deployment API，然后提交 SUCCESS 或 FAILED。请求数据使用既有敏感字段脱敏，无新表/迁移。数据库与 Kubernetes 操作不构成分布式事务；审计完成状态提交失败可能留下 PENDING，需按 Phase 2.1 文档人工核验，不自动重放。

## 7. pytest 实际结果

最终执行 `./.venv/bin/pytest -q`：**44 passed, 2 skipped, 1 warning**。两个 skip 是 opt-in 的 Phase 2.1 和 Phase 2.2 kind 集成场景（全量命令未设置各自启用变量）；唯一 warning 是 Starlette TestClient 使用 httpx 的弃用提醒。

## 8. 真实 kind 集成结果

实际命令：

```bash
KUBEPILOT_KIND_SCHEDULING_INTEGRATION=1 \
KUBECONFIG="$HOME/.kube/kubepilot-api.conf" \
K8S_CONTEXT=kubepilot-api \
WORKLOAD_NAMESPACE=kubepilot \
DEV_OPERATOR=local-dev \
./.venv/bin/pytest -q tests/test_scheduling_kind_integration.py
```

结果：**1 passed, 1 warning in 5.23s**。

测试使用受限 ServiceAccount 身份，对 Node Labels/Taints 执行真实读取；创建带 Node Selector、Required Affinity、Preferred Affinity 和 Toleration 的 Deployment；通过 API 和 Apps API 回读 Pod Template；更改已有 Deployment 的 Node Selector，同时确认未提交的 Required Affinity 保留；等待 Pod 实际分配 Node；检查审计记录。当前集群的 Node Label 为 `kubepilot.io/workload=system|general|batch`；control-plane 有 `node-role.kubernetes.io/control-plane:NoSchedule`。Required selector 与 Toleration 的 Pod 被放到预期 Node；preferred 规则按软约束验证为已调度但不要求必须选择偏好节点。

测试清理仅删除本次创建的 `kp-phase22-*` Deployment，并等待 Pod 清理。测试后 `kubectl --context kind-kubepilot get deployments,pods -n kubepilot -o wide` 返回 `No resources found in kubepilot namespace.` 没有更改其他 Namespace 或 `lab-calico`、`lab-cilium` 集群资源。

## 9. npm run build 实际结果

在 `frontend/` 执行 `npm run build`：TypeScript 检查与 Vite 构建成功。JS chunk 约 **1,677.69 kB**（gzip 553.01 kB），高于默认 500 kB 建议阈值；构建成功但保留该 warning。

## 10. 状态区分

| 范围 | 已实现 | 自动化测试 | 真实环境验证 |
|---|---|---|---|
| Selector/Affinity/Tolerations Schema 与转换 | 是 | 是，Mock/原生对象转换 | 是，kind API 对象回读 |
| 部署更新字段保留 | 是，字段级 Patch + resourceVersion | 是，单元/API 测试 | 是，调度配置更新后未提交 Required Affinity 保留 |
| Node Taints API | 是，只读 | 是，Mock API 测试 | 是，受限身份读取 kind control-plane Taints |
| 调度行为 | 由原生 Kubernetes Scheduler | opt-in 集成测试 | 是，Pod 实际分配到 Node；preferred 不验证强制命中 |
| RBAC | 未修改 | 权限声明沿用 Phase 2.1 | 是，受限凭据 can-i 读取 Node，不能 patch Node |
| 前端 | 是，真实 API 和 Node 辅助数据 | TypeScript/Vite build | 构建通过；未执行浏览器 DOM/Console 测试 |

## 11. 已知问题和遗留风险

- 当前无登录认证，审计 operator 仍是配置标识，不代表真实用户身份。
- 集群级只读权限仍覆盖 RBAC 列出的资源，用于现有跨 Namespace 查询。
- affinity/toleration 表单输入最终由服务端 Schema 和 Kubernetes API 双重校验；前端基础字段规则不能取代 API 校验。
- Preferred affinity 是软偏好，Pod 调度落点不保证命中偏好节点。部署/更新 API 成功不代表 Pod 一定 Ready。
- 没有调度预览、Pending/FailedScheduling 原因诊断、事件归因或自动修复。
- 浏览器真实 DOM/Console 未自动化验证；Vite JS chunk 大于默认阈值。
- Starlette/httpx 弃用 warning 仍在。
- kind 节点为容器，不验证生产物理集群或 GPU 行为。

## 12. 是否建议进入下一阶段

**Phase 2.2 验收功能、单元/API 测试、前端构建和真实 kind 调度集成均已完成。** 建议先进行代码审查，再由用户决定后续阶段；本次不会自动进入下一阶段。
