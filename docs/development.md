# 本地开发

## 环境准备

- Python **3.11 或更高版本**（项目在 `pyproject.toml` 中要求 `>=3.11`）。
- Node.js 与 npm，用于 Vite 前端；`frontend/package-lock.json` 对应使用 `npm ci` 安装依赖。
- Docker Engine/兼容的 Docker CLI 与 Compose 插件，用于本地 PostgreSQL、Redis。
- 可选：kind 和 kubectl，用于创建本地 Kubernetes 集群并检查节点。kind 节点是容器，不是真实物理节点，也不提供真实 GPU。

先在仓库根目录复制配置模板：

```bash
cp .env.example .env
```

编辑 `.env`，为 `POSTGRES_PASSWORD` 添加强密码，并把 `DATABASE_URL` 里的密码占位符替换为**同一个密码**，例如：

```dotenv
POSTGRES_PASSWORD=localStrongPass123
DATABASE_URL=postgresql+psycopg://kubepilot:localStrongPass123@localhost:5432/kubepilot
```

密码若包含 URL 保留字符，需按 URL 规则编码。Compose 通过 `${POSTGRES_PASSWORD:?...}` 要求此变量存在；`DATABASE_URL` 是后端 SQLAlchemy 连接 PostgreSQL 的地址。`.env` 已被 Git 忽略，不要提交真实凭据。模板中的 `REDIS_URL`、`CORS_ORIGINS` 和 Kubernetes 配置项可按需调整；默认 Redis 地址是 `localhost:6379/0`，Vite 来源是 `http://localhost:5173`。

## 启动本地依赖

以下命令从仓库根目录运行。Compose 仅启动 PostgreSQL 和 Redis：

```bash
docker compose --env-file .env -f deploy/docker-compose.yml up -d
```

查看服务状态与日志：

```bash
docker compose --env-file .env -f deploy/docker-compose.yml ps
docker compose --env-file .env -f deploy/docker-compose.yml logs
```

停止服务但保留数据卷：

```bash
docker compose --env-file .env -f deploy/docker-compose.yml down
```

删除服务和持久化数据卷（会清除本机数据库数据）：

```bash
docker compose --env-file .env -f deploy/docker-compose.yml down -v
```

## 后端环境、依赖、迁移与启动

从仓库根目录创建虚拟环境并安装项目及测试可选依赖：

```bash
python3.11 -m venv .venv
source .venv/bin/activate
python -m pip install -e ".[test]"
```

激活环境后，在仓库根目录执行 Alembic 迁移和 Uvicorn：

```bash
python -m alembic -c backend/alembic.ini upgrade head
uvicorn app.main:app --app-dir backend --reload
```

从根目录运行可让设置从根目录 `.env` 读取。后端默认监听 `0.0.0.0:8000`，API 前缀为 `/api/v1`。当前 `0001_initial` 迁移为空基线，并不创建业务表。

若本地已有可访问集群，可在 `.env` 设置 `KUBECONFIG`（文件路径）和可选的 `K8S_CONTEXT`。后端才会使用这些设置访问 Kubernetes；未指定时后端按实现先尝试 in-cluster 配置，再回退 kubeconfig。请不要把 kubeconfig 放到前端目录或通过浏览器暴露。

## 前端安装与开发

另开终端，在仓库根目录执行：

```bash
cd frontend
npm ci
npm run dev
```

打开 Vite 输出的地址，默认 `http://localhost:5173`。Vite 把 `/api` 转发到 `http://localhost:8000`，因此后端需同时运行。前端只调用后端 API，不直接连接 Kubernetes，也不读取 kubeconfig。生产构建可用 `npm run build`，预览构建可用 `npm run preview`；仓库当前未提供前端部署服务配置。

## API 手动检查

后端运行并且数据库、Redis 可用时：

```bash
curl -i http://localhost:8000/api/v1/health/live
curl -i http://localhost:8000/api/v1/health/ready
```

当后端能够访问有效 Kubernetes 集群时，还可查询：

```bash
curl -i http://localhost:8000/api/v1/kubernetes/cluster
curl -i http://localhost:8000/api/v1/kubernetes/nodes
curl -i 'http://localhost:8000/api/v1/kubernetes/pods?namespace=default&phase=Running&limit=20'
```

成功响应以 `data` 为主要内容：存活检查返回 `status: ok`；就绪检查返回 PostgreSQL 和 Redis 的逐项状态；集群摘要包含 context、服务端版本和节点计数；节点列表返回 Ready 状态与资源 capacity/allocatable；Pod 响应包含 items、分页 token 和容器状态。若数据库或 Redis 不可达，就绪检查返回 HTTP 503；若 Kubernetes 凭据、权限或集群连接不可用，Kubernetes API 会返回错误。当前无可访问集群时，不要把相应失败解释为 API 自动化测试失败。

## 自动测试命令与覆盖

从仓库根目录激活 `.venv`、安装 `.[test]` 后：

```bash
python -m pytest
```

`tests/test_api.py` 覆盖健康/就绪检查、集群摘要、节点字段、Pod 筛选和分页、请求限制，以及错误响应不泄露底层敏感详情。Kubernetes API 和部分依赖通过 mock 替代；该测试不需要真实集群，也不构成真实 kind 集成验证。前端 `package.json` 当前定义 `dev`、`build`、`preview`，没有单独的前端自动测试脚本。

## kind 集群创建、验证、删除

前置安装并启动 Docker，以及 kind、kubectl。脚本名称分别为 `scripts/kind-create.sh` 与 `scripts/kind-delete.sh`，依赖从**仓库根目录**运行。配置给 control-plane 和两个 worker 添加了用于调度演示的自定义用途标签：`kubepilot.io/workload=system|general|batch`；Kubernetes 自身管理的节点角色标签不在 kind 节点启动参数中注入：

```bash
bash scripts/kind-create.sh
kubectl cluster-info --context kind-kubepilot
kubectl get nodes --context kind-kubepilot -o wide
```

配置应创建一个 control-plane 和两个 worker，最终节点状态以本机 kind/kubectl 实际输出为准。kind 节点均为容器，资源规格受宿主机和容器运行时限制；它不能模拟真实物理节点，也不提供真实 GPU 硬件或 GPU 工作负载验证。该脚本只创建集群，不部署 Kubepilot API、前端或示例工作负载。

需要执行**真实后端—kind 集成验证**时，先创建集群并确认节点 Ready；再确保当前 kubeconfig 含有 `kind-kubepilot` context，并在根目录 `.env` 设置：

```dotenv
KUBECONFIG=本机kubeconfig文件路径
K8S_CONTEXT=kind-kubepilot
```

启动本地依赖、后端和前端后，通过 UI 或上述 `curl` 命令请求 `/api/v1/kubernetes/cluster`、`/nodes`、`/pods`，确认后端能够读到 kind 中的节点和 Pod 数据。可选创建测试 workload 的操作需要单独执行；当前仓库没有为此提供部署清单或自动化脚本。完成后可删除 kind 集群：

```bash
bash scripts/kind-delete.sh
```

**验证状态说明：当前尚未进行真实部署验证，也没有证据表明上述 kind 端到端流程已在目标环境实际跑通。** 文档给出的是可执行的集成验证步骤；自动化 API 测试使用 mock，不能替代运行并记录实际 kind 验证结果。
