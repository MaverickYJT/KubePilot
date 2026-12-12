# Kubepilot

Kubepilot 是一个用于查看 Kubernetes 集群状态的前后端项目。当前实现包含 Vue 3 控制台、FastAPI 后端、PostgreSQL/Redis 本地 Compose 依赖，以及用于本地演练的 kind 集群配置。前端只通过同源 `/api/v1` 请求后端；集群访问由后端使用其运行环境中的 kubeconfig 或集群内身份完成，浏览器不读取或暴露 kubeconfig。

> 当前尚未进行真实 Kubernetes 集群部署验证。自动化 API 测试使用模拟 Kubernetes API；kind 配置和脚本已经提供，但不能据此推断应用已部署到 kind。

## 已实现

- 健康检查：`GET /api/v1/health/live` 与 `GET /api/v1/health/ready`（数据库、Redis 连通状态）。
- Kubernetes 集群摘要：`GET /api/v1/kubernetes/cluster`，返回当前 context、服务端版本、节点数和 Ready 节点数。
- 节点列表：`GET /api/v1/kubernetes/nodes`，包含状态、角色、kubelet 版本、capacity 与 allocatable 资源。
- Pod 列表：`GET /api/v1/kubernetes/pods`，支持 namespace、node_name、phase、limit 和 continue_token 筛选/分页，并返回 Pod 与容器状态信息。
- Vue 控制台中的总览、节点和 Pod 页面，数据经后端 API 获取。
- PostgreSQL、Redis 的本地 Docker Compose 配置；kind 三节点（控制面 + 两个 worker）创建/删除脚本。

## 限制与非目标

- kind 节点是容器，不是真实物理节点；kind 不提供真实 GPU 硬件或 GPU 验证。
- 当前没有 Kubernetes 应用部署清单/Helm chart，也没有把 Kubepilot 后端或前端部署进 kind 的脚本。kind 脚本只管理集群本身。
- 目前 API 以集群只读查询为主；没有工作负载创建/修改/删除、认证与多租户、集群配置管理等功能。
- PostgreSQL/Redis 已接入连接与健康检查，当前初始 Alembic 迁移为空基线，没有业务数据表。
- 尚无真实集群端到端部署验证；测试覆盖的是 API 行为及 mock 数据，不代表真实 Kubernetes 连接已验证。

## 本地快速开始

需要 Python 3.11 或更高版本、Node.js（建议使用当前受支持的 LTS 版本及其 npm）、Docker Compose；若需要 kind 演练，还需安装 kind 与 kubectl。详细步骤见 [本地开发](docs/development.md)。

```bash
cp .env.example .env
```

编辑 `.env`：将 `POSTGRES_PASSWORD` 设置为本地强密码，并把 `DATABASE_URL` 中的密码替换为同一密码。然后启动数据库和 Redis：

```bash
docker compose --env-file .env -f deploy/docker-compose.yml up -d
```

在仓库根目录创建 Python 环境并安装后端及测试依赖：

```bash
python3.11 -m venv .venv
source .venv/bin/activate
python -m pip install -e ".[test]"
python -m alembic -c backend/alembic.ini upgrade head
uvicorn app.main:app --app-dir backend --reload
```

另开终端启动前端：

```bash
cd frontend
npm ci
npm run dev
```

打开 Vite 输出的本地地址（默认 `http://localhost:5173`）。Vite 将 `/api` 代理到 `http://localhost:8000`。

停止 Compose 服务：

```bash
docker compose --env-file .env -f deploy/docker-compose.yml down
```

此命令保留 PostgreSQL 和 Redis 数据卷；要一并删除本地数据，可在确认不再需要数据后运行 `docker compose --env-file .env -f deploy/docker-compose.yml down -v`。

## 自动测试

在仓库根目录、激活 Python 虚拟环境并安装 `.[test]` 后运行：

```bash
python -m pytest
```

测试细节、手动 API 检查和 kind 验证流程见 [本地开发](docs/development.md)。

## 文档

- [架构说明](docs/architecture.md)：组件边界、请求路径、API 和当前实现范围。
- [本地开发](docs/development.md)：环境准备、配置、启动/停止、测试和 kind 集成验证步骤。
