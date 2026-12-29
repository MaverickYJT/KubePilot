# 本地开发

## 环境准备

- JDK **21 或更高版本**、Maven 3.6+（Java 服务基于 Spring Boot 3.3.5）。
- Go **1.23+**（Go 采集服务；拉取依赖如遇网络受限可设 `GOPROXY=https://goproxy.cn,direct`）。
- Node.js 与 npm，用于 Vite 前端；`frontend/package-lock.json` 对应使用 `npm ci` 安装依赖。
- Docker Engine/兼容的 Docker CLI 与 Compose 插件，用于本地 PostgreSQL、Redis。
- 可选：kind 和 kubectl，用于创建本地 Kubernetes 集群并检查节点。kind 节点是容器，不是真实物理节点，也不提供真实 GPU。

先在仓库根目录复制配置模板：

```bash
cp .env.example .env
```

编辑 `.env`，设置数据库名、用户、强密码和宿主机端口，并让 `DATABASE_URL` 与这些值保持一致，例如：

```dotenv
POSTGRES_DB=kubepilot
POSTGRES_USER=kubepilot
POSTGRES_PASSWORD=localStrongPass123
POSTGRES_PORT=5432
DATABASE_URL=postgresql+psycopg://kubepilot:localStrongPass123@localhost:5432/kubepilot
```

Compose 默认值仍使用数据库名/用户名 `kubepilot` 和宿主机端口 `5432`；`POSTGRES_PASSWORD` 必须设置。修改数据库名、用户或宿主端口时，也要同步修改 `DATABASE_URL` 的凭据、端口和数据库名。密码若包含 URL 保留字符，需按 URL 规则编码。`.env` 已被 Git 忽略，不要提交真实凭据。

Java 服务兼容 `postgresql+psycopg://`、`postgresql://` 与 `jdbc:postgresql://` 前缀，也可通过 `SPRING_DATASOURCE_URL` 覆盖数据源地址。`REDIS_URL`、`CORS_ORIGINS` 可按需调整；默认 Redis 地址是 `localhost:6379/0`，Vite 来源是 `http://localhost:5173`。Kubernetes 访问配置 `KUBECONFIG`、`K8S_CONTEXT` 由 Go 采集服务读取，Deployment 写入范围 `WORKLOAD_NAMESPACE`（默认 `kubepilot`），审计标签 `DEV_OPERATOR`（默认 `local-dev`）由 Java 服务读取。`.env.example` 不含 Kubernetes token、证书等凭据；不要将 kubeconfig 内容或令牌复制进模板或提交到版本库。

Java 与 Go 服务都会尝试加载当前目录与上级目录的 `.env`（系统环境变量优先级高于 `.env`）。

## 启动本地依赖与建表

以下命令从仓库根目录运行。Compose 仅启动 PostgreSQL 和 Redis：

```bash
docker compose --env-file .env -f deploy/docker-compose.yml up -d
```

检查服务状态与日志：

```bash
docker compose --env-file .env -f deploy/docker-compose.yml ps
docker compose --env-file .env -f deploy/docker-compose.yml logs
```

首次启动 Java 服务前，需要创建审计表。`application.yml` 默认 `spring.sql.init.mode: never`，不会自动执行建表脚本，需手动执行 `server/src/main/resources/schema.sql`：

```bash
docker compose --env-file .env -f deploy/docker-compose.yml exec -T postgres \
  psql -U kubepilot -d kubepilot < server/src/main/resources/schema.sql
```

脚本使用 `CREATE TABLE IF NOT EXISTS operation_audits`，可重复执行。若修改了 `POSTGRES_DB`/`POSTGRES_USER`，请同步替换 `psql` 的 `-U` 与 `-d` 参数。

停止服务但保留数据卷：

```bash
docker compose --env-file .env -f deploy/docker-compose.yml down
```

删除服务和持久化数据卷（会清除本机数据库数据）：

```bash
docker compose --env-file .env -f deploy/docker-compose.yml down -v
```

## 启动 Go 采集服务

在另一个终端运行：

```bash
cd collector
GOPROXY=https://goproxy.cn,direct go mod download
go run ./cmd/collector
```

默认监听 `0.0.0.0:8001`（由 `COLLECTOR_HOST`/`COLLECTOR_PORT` 控制），可用 `curl http://127.0.0.1:8001/healthz` 验证。采集服务读取 `KUBECONFIG` 与 `K8S_CONTEXT`：指定了任一项时按 kubeconfig/context 加载，否则先尝试 in-cluster 配置，失败后回退到默认 kubeconfig（如 `~/.kube/config`）。客户端由常驻 Provider 按 kubeconfig 路径、文件修改时间/大小与 context 缓存，配置变化会自动重建；不要把 kubeconfig 放到前端目录或通过浏览器暴露。

## 启动 Java 业务服务

在另一个终端运行：

```bash
cd server
mvn spring-boot:run
```

或打包后运行：

```bash
mvn clean package
java -jar target/kubepilot-server-0.1.0.jar
```

Java 服务默认监听 `0.0.0.0:8000`（由 `APP_HOST`/`APP_PORT` 控制），API 前缀为 `/api/v1`。它通过 `COLLECTOR_BASE_URL`（默认 `http://127.0.0.1:8001`）调用 Go 采集服务，通过 `PROMETHEUS_BASE_URL` 查询 Prometheus。启动顺序建议先 Go 采集服务与本地依赖，再 Java 服务。

### 受限 kind 凭据

项目脚本针对 kind v1.37 提供 Linux 主机访问路径。先确保 kubectl 管理 context 默认 `kind-kubepilot` 可用，再从仓库根目录运行：

```bash
bash scripts/configure-kubepilot-credentials.sh
```

脚本应用 `deploy/rbac/kubepilot-api.yaml`，创建专用 ServiceAccount `kubepilot-system/kubepilot-api`，并用 Kubernetes TokenRequest 生成短期令牌（默认 8h，可通过 `KUBEPILOT_TOKEN_DURATION` 调整）。脚本仅依赖 `kubectl`。输出 kubeconfig 默认为 `$HOME/.kube/kubepilot-api.conf`，父目录权限为 `700`、文件权限为 `600`。脚本最后以该配置运行一组 `kubectl auth can-i` 断言，检查必要读取/写权限与禁止权限。它需要管理 context 有权应用 RBAC 对象并创建 ServiceAccount token。

将以下值提供给 Go 采集服务（可用 shell 环境或受保护的本机配置文件，不要提交凭据）：

```dotenv
KUBECONFIG=/home/你的用户名/.kube/kubepilot-api.conf
K8S_CONTEXT=kubepilot-api
WORKLOAD_NAMESPACE=kubepilot
DEV_OPERATOR=local-dev
```

ClusterRoleBinding 提供 Nodes、Pods、Events、Deployments、ReplicaSets 的集群范围只读 `get/list/watch`；因此具有为跨 namespace 查询所需的集群范围读取权，并非 namespace-scoped read。Deployment `create/patch/update/delete` 仅由 `kubepilot` namespace 的 Role/RoleBinding 允许，因此使用这份 RBAC 时 `WORKLOAD_NAMESPACE` 应保持 `kubepilot`；Java 服务也会拒绝不同于 `WORKLOAD_NAMESPACE` 的写路径。该配置只授权 Kubepilot 采集服务访问目标集群，不会将应用部署进 kind，也不提供用户认证。

默认 TokenRequest token 的有效期为 8h。重跑脚本可轮换本地 kubeconfig，但不会独立即时撤销旧的 TokenRequest token；旧 token 到期前仍可能有效。删除 ServiceAccount 可使该身份令牌失效；删除全部相关 RBAC 绑定可移除其权限。不能把重写 kubeconfig 宣称为撤销令牌。

## 前端安装与开发

另开终端，在仓库根目录执行：

```bash
cd frontend
npm ci
npm run dev
```

打开 Vite 输出的地址，默认 `http://localhost:5173`。Vite 把 `/api` 转发到 `http://localhost:8000`，因此 Java 服务需同时运行。前端只调用 Java 服务 API，不直接连接 Kubernetes，也不读取 kubeconfig。生产构建可用 `npm run build`，预览构建可用 `npm run preview`；仓库当前未提供前端部署服务配置。

## 日志

Java 服务使用 Spring Boot 默认日志（SLF4J/Logback）输出到控制台，根级别由 `LOG_LEVEL` 控制（默认 `INFO`）。`GlobalExceptionHandler` 记录未预期异常类别，不输出异常详情、kubeconfig、Token 或证书等敏感信息。Go 采集服务使用标准库 `log` 输出监听地址、启动失败与关闭信息，同样不打印 kubeconfig 内容或凭据。

## API 手动检查

Java 服务运行并且数据库、Redis 可用时：

```bash
curl -i http://localhost:8000/api/v1/health/live
curl -i http://localhost:8000/api/v1/health/ready
```

当 Go 采集服务能够访问有效 Kubernetes 集群且 `KUBECONFIG` 权限足够时，还可查询：

```bash
curl -i http://localhost:8000/api/v1/kubernetes/cluster
curl -i http://localhost:8000/api/v1/kubernetes/nodes
curl -i http://localhost:8000/api/v1/nodes/worker-1/taints
curl -i 'http://localhost:8000/api/v1/kubernetes/pods?namespace=default&phase=Running&limit=20'
curl -i 'http://localhost:8000/api/v1/deployments?namespace=kubepilot'
curl -i http://localhost:8000/api/v1/deployments/kubepilot/example
curl -i http://localhost:8000/api/v1/deployments/kubepilot/example/tracking
curl -i 'http://localhost:8000/api/v1/audits?page=1&page_size=20'
curl -i http://localhost:8000/api/v1/audits/1
```

监控接口（需 Prometheus 可达，宿主机开发时可先端口转发并设置 `PROMETHEUS_BASE_URL=http://127.0.0.1:19090`）：

```bash
kubectl --context kind-kubepilot -n monitoring port-forward svc/prometheus-operated 19090:9090
curl -i http://localhost:8000/api/v1/monitoring/cluster/overview
curl -i http://localhost:8000/api/v1/monitoring/nodes/worker-1
curl -i http://localhost:8000/api/v1/monitoring/pods/kubepilot/example
curl -i http://localhost:8000/api/v1/monitoring/deployments/kubepilot/example
```

Deployment 写 API 为 `POST /api/v1/deployments`、`PATCH /api/v1/deployments/{namespace}/{name}` 和 `DELETE /api/v1/deployments/{namespace}/{name}`；写入只能在 `WORKLOAD_NAMESPACE`（默认 `kubepilot`），每次请求都必须带唯一 `Idempotency-Key`（1..128 字符）。客户端对一次逻辑操作的网络重试必须复用同一 key；不同操作使用新 key。创建请求需包含 `name`、`namespace`、`container_name`、`image`，可带 replicas、`container_port`、labels、CPU/内存 requests/limits 和 `scheduling`。调度配置包含 node_selector、required/preferred node_affinity、tolerations，字段约束及 PATCH 清除规则见[架构说明](architecture.md)。

PATCH 先 GET 详情并复制返回的 `resource_version`；只放入用户实际修改的字段。若 resourceVersion 过期，服务返回 409，客户端不自动重试或覆盖，应重新加载详情并由用户确认。示例需替换为 GET 响应中的最新版本：

```bash
curl -i -X PATCH http://localhost:8000/api/v1/deployments/kubepilot/example \
  -H 'Content-Type: application/json' \
  -H 'Idempotency-Key: 8bc4e7e2-b705-46c6-9b99-72892034f5af' \
  -d '{"resource_version":"GET响应的版本值","scheduling":{"node_selector":{"kubepilot.io/workload":"batch"},"tolerations":[{"key":"dedicated","operator":"Equal","value":"batch","effect":"NoSchedule"}]}}'
```

PATCH 中不传 `scheduling` 表示不修改调度配置；要显式清除时传对应空值，例如 `{"scheduling":{"node_selector":{}}}`、`{"scheduling":{"tolerations":[]}}` 或 `{"scheduling":null}` 清除全部三类调度约束。`replicas`、`image`、`requests`、`limits` 显式 null 会返回 HTTP 422。读取 `GET /api/v1/deployments/{namespace}/{name}` 可查看调度字段和 `resource_version`。跨 namespace Deployment/Pod 等只读查询需要相应的集群范围 RBAC，写入权限仍限目标 namespace。

成功响应以 `data` 为主要内容：存活检查返回 `status: ok`；就绪检查返回 PostgreSQL 和 Redis 的逐项状态；集群摘要包含 context、服务端版本和节点计数；节点列表返回 Ready 状态与资源 capacity/allocatable；Pod 响应包含 items、分页 token 和容器状态。审计列表可使用 `namespace`、`resource_type`、`resource_name`、`operation`、`status`、`start_time`、`end_time`、`page`、`page_size` 过滤/分页。若数据库或 Redis 不可达，就绪检查返回 HTTP 503；若 Kubernetes 凭据、权限或集群连接不可用，Kubernetes API 会返回错误。当前无可访问集群时，不要把相应失败解释为 API 自动化测试失败。

写请求的幂等流程：Java 服务先以数据库唯一约束提交 `PENDING` 和请求指纹，再调用 Go 采集服务写 Kubernetes。相同 key、相同操作者/资源/操作/请求内容的 SUCCESS 重试返回已保存结果，不再调用采集服务；相同 key 的内容不同返回 409；PENDING、FAILED、UNKNOWN 均拒绝重放。网络错误可能发生在 Kubernetes 提交之后，因此标记 UNKNOWN；完成状态数据库提交失败时仍可能留在 PENDING。此时对同一 key 重试只返回 409，不会重放；根据审计与当前集群状态人工核验。该机制不能构成 Kubernetes 与数据库的 exactly-once 分布式事务。`DEV_OPERATOR`（默认 `local-dev`）只是标签，不是认证。

## 自动测试命令与覆盖

Go 采集服务单元/HTTP 测试（使用 fake clientset，不依赖真实集群）：

```bash
cd collector
GOPROXY=https://goproxy.cn,direct go test ./...
```

Java 服务测试（使用 H2 与 MockMvc/Mock，不依赖真实 PostgreSQL/Redis/集群）：

```bash
cd server
mvn test
```

- `DeploymentValidatorTest`：Deployment 创建/PATCH 参数与调度约束校验。
- `DeploymentServiceTest`、`AuditServiceTest`：审计生命周期、幂等指纹与命名空间写保护。
- `MonitoringServiceTest`、`PrometheusClientTest`：PromQL 选择器转义、指标聚合与 Prometheus 异常处理。
- `WorkloadTrackingServiceTest`：ReplicaSet/Pod 关联与诊断。
- `ApiContractWebMvcTest`：控制器路径、状态码与统一响应契约。
- Go `internal/server/*_test.go`：`/internal/v1` 路由、Deployment 乐观锁/Patch 与 Tracking 快照。

前端 `package.json` 当前定义 `dev`、`build`、`preview`，没有单独的前端自动测试脚本。当前仓库不包含自动化的真实 kind 集成测试；需要真实验证时，按上文启动 kind、受限凭据与两个服务后，通过 `curl` 或界面观察集群数据与操作结果。历史阶段的 kind 验证记录见 `docs/phase-1-delivery-report.md`、`docs/phase-2.1-delivery-report.md`、`docs/phase-2.2-delivery-report.md`（均为当时 Python 版本的历史记录）。

## Prometheus 监控基础设施

Phase 3.0.1-B 的部署目标是 `kind-kubepilot` 三节点集群。需安装 Docker、kind、kubectl、Helm 3，并确认 context 指向 `kind-kubepilot`、三台 Node Ready、StorageClass `standard` 可用。部署固定 Chart `kube-prometheus-stack` `75.15.1`（OCI digest `sha256:7ef48bde0c3b7fce65a71d92d61f67620063c149498f8fb192cfec75492ec7b8`）、Prometheus `v3.5.0`、Operator/config-reloader `v0.83.0` 和 kube-state-metrics `2.16.0`。Chart values、静态 cAdvisor scrape job 和最小权限 RBAC 分别见 `deploy/monitoring/kube-prometheus-stack-values.yaml`、`deploy/monitoring/cadvisor-scrape.yaml`、`deploy/monitoring/rbac.yaml`。

组件选择：保留 Operator 管理 Prometheus/ServiceMonitor CR、Prometheus 和 kube-state-metrics；Grafana、Alertmanager、Node Exporter、Windows exporter、默认规则及 CoreDNS/API Server/Controller Manager/Scheduler/kube-proxy/etcd 抓取全部关闭。容器 CPU/Memory 来自 cAdvisor，集群对象状态来自 kube-state-metrics。默认 kubelet ServiceMonitor、Operator kubelet endpoint 发现均关闭，防止与 3 个显式 cAdvisor jobs 重复。

### 部署步骤

先确认集群和 CA 文件：

```bash
kubectl config current-context
kubectl get nodes -o wide
kubectl get storageclass standard
```

三个 CA 公有证书需由已验证的 Phase 3.0.1-A.1 环境安全交付到本机，不复制私钥或 Token；默认路径为 `/tmp/kubelet-control-plane-ca.crt`、`/tmp/kubelet-worker-ca.crt`、`/tmp/kubelet-worker2-ca.crt`。每份 CA 必须能验证对应 Node 当前 serving certificate；DNS SAN 必须匹配 node 名：

```bash
for spec in \
  'kubepilot-control-plane /tmp/kubelet-control-plane-ca.crt' \
  'kubepilot-worker /tmp/kubelet-worker-ca.crt' \
  'kubepilot-worker2 /tmp/kubelet-worker2-ca.crt'; do
  set -- $spec
  docker cp "$1:/var/lib/kubelet/pki/kubelet.crt" "/tmp/$1-kubelet.crt"
  openssl verify -CAfile "$2" "/tmp/$1-kubelet.crt"
  openssl x509 -in "/tmp/$1-kubelet.crt" -noout -ext subjectAltName
done
```

仅在验证完成后创建 monitoring namespace、Secret 和已审阅 RBAC：

```bash
kubectl create namespace monitoring
kubectl -n monitoring create secret generic kubelet-cadvisor-tls \
  --from-file=control-plane-ca.crt=/tmp/kubelet-control-plane-ca.crt \
  --from-file=worker-ca.crt=/tmp/kubelet-worker-ca.crt \
  --from-file=worker2-ca.crt=/tmp/kubelet-worker2-ca.crt
kubectl -n monitoring create secret generic kubelet-cadvisor-scrape \
  --from-file=additional-scrape-configs.yaml=deploy/monitoring/cadvisor-scrape.yaml
kubectl apply -f deploy/monitoring/rbac.yaml
```

RBAC 中 Prometheus ServiceAccount 只获准 `get nodes/metrics`，用于 kubelet webhook authorization；该身份因此能读取所有 Node 的 kubelet metrics。kube-state-metrics 只读 Nodes、Pods、Deployments 的 list/watch。Prometheus 服务发现权限限定于 `monitoring` Namespace；Operator 集群级访问仅用于读取 Namespaces、Nodes 和 StorageClasses，其余管理操作限制于 `monitoring` Namespace。不要给组件管理员 kubeconfig，也不要把临时 Token 或证书内容写入 values、yaml 或 Git。

本集群容器网络不能访问 `registry.k8s.io` 使用的 Google Artifact Registry 后端，所以在 kind 部署前将已固定版本的公开镜像预加载到当前 kind 节点；若镜像已可由节点拉取，可跳过：

```bash
docker pull quay.io/prometheus-operator/prometheus-operator:v0.83.0
docker pull quay.io/prometheus/prometheus:v3.5.0
docker pull quay.io/prometheus-operator/prometheus-config-reloader:v0.83.0
docker pull docker.io/bitnamilegacy/kube-state-metrics:2.16.0
kind load docker-image \
  quay.io/prometheus-operator/prometheus-operator:v0.83.0 \
  quay.io/prometheus/prometheus:v3.5.0 \
  quay.io/prometheus-operator/prometheus-config-reloader:v0.83.0 \
  docker.io/bitnamilegacy/kube-state-metrics:2.16.0 \
  --name kubepilot
```

该 kube-state-metrics 镜像是 Bitnami legacy 镜像，版本为 2.16.0；其镜像已下架维护，因此后续应规划迁移到可访问且受支持的上游镜像仓库。当前 kind 集群不能从 `registry.k8s.io` 拉取时，不要在 values 中把版本随意改成 `latest`。

用固定 Chart 版本安装或更新：

```bash
helm upgrade --install kube-prometheus-stack \
  oci://ghcr.io/prometheus-community/charts/kube-prometheus-stack \
  --version 75.15.1 \
  --namespace monitoring \
  -f deploy/monitoring/kube-prometheus-stack-values.yaml \
  --wait --timeout 10m
```

验证发布与持久卷：

```bash
helm list -n monitoring
kubectl get pods,svc,pvc -n monitoring -o wide
kubectl get prometheus,servicemonitors -n monitoring
kubectl auth can-i get nodes --subresource=metrics \
  --as=system:serviceaccount:monitoring:prometheus \
  --as-group=system:serviceaccounts \
  --as-group=system:serviceaccounts:monitoring \
  --as-group=system:authenticated
```

Prometheus service 应为 `ClusterIP`（不创建 NodePort），唯一 PVC 应为 `Bound`，当前 StorageClass `standard` 使用 local-path，容量 10 GiB。Prometheus 数据保留 7 天；本地路径 PVC 可跨 Pod 重启保留，但 kind/local-path 不是备份或高可用方案。避免删除 PVC；helm uninstall / 删除 namespace 会有数据丢失风险。需验证重启持久化时，只删除 Prometheus Pod，不删除 PVC：

```bash
kubectl delete pod -n monitoring prometheus-kube-prometheus-stack-prometheus-0
kubectl wait --for=condition=Ready pod/prometheus-kube-prometheus-stack-prometheus-0 \
  -n monitoring --timeout=180s
```

通过本地端口转发执行查询（不要对外暴露 NodePort）：

```bash
kubectl port-forward -n monitoring svc/kube-prometheus-stack-prometheus 19090:9090
curl -fsS 'http://127.0.0.1:19090/api/v1/targets'
```

常用 PromQL（实际 labels 包含 cAdvisor 的 `node`、`namespace`、`pod`、`container`，以及 kube-state-metrics 的 `node`、`resource`、`unit`、`namespace`、`deployment`、`phase`）：

```promql
rate(container_cpu_usage_seconds_total{container!="",image!=""}[5m])
container_memory_working_set_bytes{container!="",image!=""}
kube_node_status_capacity
kube_node_status_allocatable
kube_node_status_condition
kube_pod_status_phase
kube_deployment_spec_replicas
kube_deployment_status_replicas_available
kube_pod_container_status_restarts_total
count by (node) (container_cpu_usage_seconds_total{container!="",image!=""})
```

### 故障排查

- **kubelet target DOWN / x509 错误**：核实该 target `node`、静态 Node IP、`server_name` 和专属 CA 成对匹配；重新用 `docker cp` 导出当前 `kubelet.crt` 并运行 `openssl verify`/检查 DNS SAN。CA 只从已验证证书签发链获取，不关闭 TLS 校验，不修改 kubelet 配置。
- **kubelet 403**：检查 `kubepilot-monitoring-prometheus-kubelet` ClusterRoleBinding 是否指向 `monitoring/prometheus`，以及 `nodes/metrics get`；不要使用管理员 kubeconfig 绕过 RBAC。
- **kube-state-metrics target DOWN 或指标缺失**：检查 Service/Endpoint、ServiceMonitor 的 `release=kube-prometheus-stack` label 与 Namespace selector，并逐项确认专用身份权限：

  ```bash
  kubectl auth can-i list nodes --as=system:serviceaccount:monitoring:kube-state-metrics --as-group=system:serviceaccounts --as-group=system:serviceaccounts:monitoring --as-group=system:authenticated
  kubectl auth can-i watch pods --as=system:serviceaccount:monitoring:kube-state-metrics --as-group=system:serviceaccounts --as-group=system:serviceaccounts:monitoring --as-group=system:authenticated
  kubectl auth can-i list deployments.apps --as=system:serviceaccount:monitoring:kube-state-metrics --as-group=system:serviceaccounts --as-group=system:serviceaccounts:monitoring --as-group=system:authenticated
  ```

  当前采集只启用 nodes/pods/deployments。
- **ImagePullBackOff**：检查节点 registry 网络；kind 离线/网络受限情况下，先从可访问 registry 拉取固定镜像，再 `kind load docker-image ... --name kubepilot`。禁止切换 `latest`。
- **PVC Pending**：检查 `kubectl get storageclass standard`、local-path-provisioner Pod 和 PVC events；kind 当前 StorageClass 使用 WaitForFirstConsumer，需有可调度 Prometheus Pod。
- **目标重复**：确认 values 仍设置 `kubelet.enabled: false`、Operator `kubeletService.enabled: false` 和 `kubeletEndpointsEnabled: false`；Prometheus targets 中每节点仅出现一个 `kubelet-cadvisor*` job。
- **版本/配置核查**：运行 `helm get values kube-prometheus-stack -n monitoring`、`kubectl get prometheus -n monitoring -o yaml` 和 `kubectl logs -n monitoring deploy/kube-prometheus-stack-operator`。

目标 IP 和 CA 证书绑定当前 kind 集群节点；kind 集群重建、Node IP 变化或证书轮换后，应重新核实 SAN/CA/IP 并更新 Secret 与 scrape Secret，然后通过 Helm upgrade 更新，不得复用旧证书材料。

## kind 集群创建、验证、删除

前置安装并启动 Docker，以及 kind、kubectl。脚本名称分别为 `scripts/kind-create.sh` 与 `scripts/kind-delete.sh`，依赖从**仓库根目录**运行。配置给 control-plane 和两个 worker 添加了用于调度演示的自定义用途标签：`kubepilot.io/workload=system|general|batch`；Kubernetes 自身管理的节点角色标签不在 kind 节点启动参数中注入：

```bash
bash scripts/kind-create.sh
kubectl cluster-info --context kind-kubepilot
kubectl get nodes --context kind-kubepilot -o wide
```

配置应创建一个 control-plane 和两个 worker，最终节点状态以本机 kind/kubectl 实际输出为准。kind 节点均为容器，资源规格受宿主机和容器运行时限制；它不能模拟真实物理节点，也不提供真实 GPU 硬件或 GPU 工作负载验证。该脚本只创建集群，不部署 Kubepilot API、前端或示例工作负载。

需要执行**真实服务—kind 集成验证**时，先创建集群并确认节点 Ready；再确保当前 kubeconfig 含有 `kind-kubepilot` context，并在根目录 `.env` 设置：

```dotenv
KUBECONFIG=本机kubeconfig文件路径
K8S_CONTEXT=kind-kubepilot
```

启动本地依赖、Go 采集服务、Java 服务和前端后，通过 UI 或上述 `curl` 命令请求 `/api/v1/kubernetes/cluster`、`/nodes`、`/pods`，确认服务能够读到 kind 中的节点和 Pod 数据。可选创建测试 workload 的操作需要单独执行；当前仓库没有为此提供部署清单或自动化脚本。完成后可删除 kind 集群：

```bash
bash scripts/kind-delete.sh
```
