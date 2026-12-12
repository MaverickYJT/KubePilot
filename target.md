# KubePilot AI — 第一阶段：工程初始化与基础设施接入

## 1. 项目背景

你正在参与开发一个名为 KubePilot AI 的项目。

KubePilot AI 是一个基于 Kubernetes 的 AI 基础设施管理、资源调度与全链路可观测平台。

项目主要面向 AI 推理服务和 AI 应用运行场景，计划实现：

1. Kubernetes 集群资源统一管理。
2. AI 工作负载部署与调度管理。
3. GPU 资源管理与监控。
4. AI 推理服务性能监测。
5. Agent、RAG、LLM 全链路追踪。
6. Metrics、Logs、Traces 统一可观测。

本阶段只负责工程初始化和基础设施接入，不提前实现后续阶段的复杂业务功能。

## 2. 开发环境

- 操作系统：Linux
- Kubernetes：kind
- Kubernetes 集群：1 个 Control Plane + 2 个 Worker
- 容器运行环境：Docker
- 容器编排：Docker Compose
- AI Coding 工具：Trae

## 3. 技术栈（必须遵守）

### 前端

- Vue 3
- TypeScript
- Vite
- Vue Router
- Pinia
- Element Plus
- ECharts
- Axios

### 后端

- Python 3.11+
- FastAPI
- Pydantic v2
- SQLAlchemy 2.0
- Alembic
- PostgreSQL
- Redis
- Kubernetes Python Client
- pytest

### 基础设施

- Docker
- Docker Compose
- kind
- Kubernetes

不要擅自更换上述技术栈。

## 4. 整体架构要求

采用 Monorepo 结构，前后端分离，后端采用模块化单体架构。

第一阶段开发和运行方式：

- Vue 前端通过 Vite 在 Linux 主机运行。
- FastAPI 后端通过 Uvicorn 在 Linux 主机运行。
- PostgreSQL 和 Redis 通过 Docker Compose 启动。
- Kubernetes 集群通过 kind 创建。
- FastAPI 通过 Kubernetes Python Client 和本机 kubeconfig 连接 kind。

注意：

1. 第一阶段不要将 FastAPI 部署到 kind 集群中。
2. 前端不得直接访问 Kubernetes API。
3. kubeconfig 只允许后端读取，不能暴露给前端。
4. 前后端通过 HTTP API 通信。
5. 不要将 Kubernetes 资源数据全部存入 PostgreSQL，集群资源状态以 Kubernetes API 为准。
6. 不要在没有必要的情况下引入微服务架构。

## 5. 项目目录结构

按照以下结构初始化：

```text

kubepilot-ai/

├── frontend/

│   └── src/

│       ├── api/

│       ├── components/

│       ├── layouts/

│       ├── router/

│       ├── stores/

│       ├── types/

│       └── views/

│

├── backend/

│   ├── app/

│   │   ├── api/

│   │   │   └── v1/

│   │   ├── core/

│   │   ├── models/

│   │   ├── schemas/

│   │   ├── services/

│   │   ├── integrations/

│   │   │   └── kubernetes/

│   │   └── main.py

│   ├── alembic/

│   ├── tests/

│   └── pyproject.toml

│

├── deploy/

│   ├── kind/

│   │   └── cluster.yaml

│   └── docker-compose.yml

│

├── docs/

│   ├── architecture.md

│   └── development.md

│

├── scripts/

├── .env.example

├── .gitignore

└── README.md

```

可以根据实际实现增加必要文件，但不要无理由改变整体模块划分。

## 6. 任务一：初始化 Kubernetes 环境

创建 kind 配置文件：

`deploy/kind/cluster.yaml`

要求：

- 一个 Control Plane。
- 两个 Worker。
- 集群名称：kubepilot。
- 配置合理的节点名称或标签，方便后续进行 Node Selector 和 Affinity 演示。
- 不配置虚假的 GPU 设备。
- 不安装 NVIDIA Device Plugin。

提供集群创建和删除脚本。

创建命令：

```bash

kind create cluster \

--name kubepilot \

--config deploy/kind/cluster.yaml

```

验证：

```bash

kubectl cluster-info --context kind-kubepilot

kubectl get nodes -o wide

kubectl get pods -A

```

要求文档说明 kind 节点是 Docker 容器，不是真实物理服务器。

## 7. 任务二：初始化基础设施

创建 `deploy/docker-compose.yml`。

第一阶段只启动：

- PostgreSQL
- Redis

要求：

1. PostgreSQL 使用持久化 Volume。
2. Redis 使用合理的持久化或开发环境配置。
3. 配置健康检查。
4. 数据库用户名、密码和端口通过环境变量配置。
5. 提供 `.env.example`。
6. 不要将真实密码提交到 Git。
7. 提供基础设施启动和停止命令。

默认服务端口：

- PostgreSQL：5432
- Redis：6379

不要在第一阶段提前启动 Prometheus、Jaeger、Grafana 等服务。

## 8. 任务三：初始化 FastAPI 后端

实现模块化的 FastAPI 项目。

要求：

### 8.1 基础配置

使用 Pydantic Settings 管理配置。

至少包括：

- APP\_NAME
- APP\_ENV
- APP\_HOST
- APP\_PORT
- DATABASE\_URL
- REDIS\_URL
- KUBECONFIG
- K8S\_CONTEXT
- CORS\_ORIGINS

提供 `.env.example`。

### 8.2 数据库

使用 SQLAlchemy 2.0。

要求：

- 初始化数据库连接。
- 实现 Session 管理。
- 配置 Alembic。
- 提供数据库连接检查。
- 不要提前设计复杂业务表。

### 8.3 Redis

实现 Redis 连接初始化和健康检查。

### 8.4 健康检查 API

实现：

```http

GET /api/v1/health/live

GET /api/v1/health/ready

```

live 用于检查应用进程是否正常。

ready 用于检查数据库、Redis 等必要依赖是否可用。

检查结果需要包含具体依赖的状态，不能只返回一个固定的 success。

### 8.5 API 规范

统一 API 路由前缀：

`/api/v1`

统一响应结构，至少包括：

- code
- message
- data

合理使用 HTTP 状态码，不要把所有业务错误都包装成 HTTP 200。

## 9. 任务四：实现 Kubernetes 接入模块

这是第一阶段最重要的功能。

在：

`backend/app/integrations/kubernetes/`

实现 Kubernetes 客户端封装。

要求：

1. 使用 Kubernetes Python Client。
2. 通过 kubeconfig 连接本机 kind 集群。
3. 支持指定 K8S\_CONTEXT。
4. 连接失败时返回清晰的错误信息。
5. 不要在每个 API 中重复初始化 Kubernetes 客户端。
6. 通过独立 Service 封装 Kubernetes API 操作。
7. 预留后续多集群接入的扩展空间，但本阶段只连接一个集群。
8. 不要把 kubeconfig 内容、Token、证书等敏感信息写入日志。

需要实现以下只读 API：

### 9.1 集群连接状态

```http

GET /api/v1/kubernetes/cluster

```

返回：

- 集群连接状态
- 当前 Context
- Kubernetes Server Version
- 节点总数
- Ready 节点数量

### 9.2 Node 查询

```http

GET /api/v1/kubernetes/nodes

```

返回：

- 节点名称
- 节点状态
- 节点角色
- Kubernetes 版本
- CPU Capacity
- CPU Allocatable
- Memory Capacity
- Memory Allocatable
- Pod Capacity
- Pod Allocatable
- 节点 Labels

注意：

Capacity 和 Allocatable 是 Kubernetes 声明的资源数量，不代表实时资源使用量。不要将两者混淆。

### 9.3 Pod 查询

```http

GET /api/v1/kubernetes/pods

```

支持：

- namespace 筛选
- node\_name 筛选
- phase 筛选
- 分页或合理的结果限制

返回：

- Pod 名称
- Namespace
- 所属 Node
- Pod Phase
- Pod IP
- 创建时间
- 容器状态
- 容器重启次数
- 容器镜像

注意区分 Pod Phase 和容器状态，不能把 Running、CrashLoopBackOff 等概念混为一谈。

本阶段只实现查询，不实现 Deployment 创建、删除和更新。

## 10. 任务五：初始化 Vue 前端

使用 Vue 3 + TypeScript + Vite。

集成：

- Vue Router
- Pinia
- Element Plus
- Axios
- ECharts

实现基础管理控制台。

页面至少包括：

### 10.1 总览页面

显示：

- Kubernetes 集群连接状态
- Node 总数
- Ready Node 数量
- Pod 总数
- Running Pod 数量
- PostgreSQL 连接状态
- Redis 连接状态

### 10.2 节点管理页面

展示 Node 列表：

- 节点名称
- 状态
- CPU Capacity / Allocatable
- Memory Capacity / Allocatable
- Pod Capacity
- Kubernetes 版本

### 10.3 Pod 管理页面

展示 Pod 列表：

- Pod 名称
- Namespace
- 所属 Node
- Phase
- Pod IP
- 容器镜像
- 重启次数
- 创建时间

支持 Namespace 和 Phase 筛选。

### 10.4 页面要求

- 使用 Element Plus 组件。
- 页面布局采用常见的云平台管理控制台风格。
- 使用统一的 API 请求封装。
- 统一处理 API 错误和加载状态。
- 不允许直接在页面中写死 Kubernetes 节点和 Pod 数据。
- 前端数据必须来自真实后端 API。

本阶段不需要追求复杂视觉效果，优先保证页面简洁、清晰、可用。

## 11. 任务六：测试

至少完成以下测试：

### 后端测试

1. FastAPI 应用启动测试。
2. Health API 测试。
3. 数据库连接检查测试。
4. Redis 连接检查测试。
5. Kubernetes 客户端初始化测试。
6. Node 查询接口测试。
7. Pod 查询接口测试。
8. Kubernetes 不可用时的异常处理测试。

涉及 Kubernetes 的单元测试应考虑 Mock，另外必须保留真实 kind 集群的集成验证。

### 集成验收

完成以下实际操作：

1. 创建 kind 集群。
2. 启动 PostgreSQL 和 Redis。
3. 启动 FastAPI。
4. 启动 Vue 前端。
5. 页面成功显示真实 Node。
6. 页面成功显示真实 Pod。
7. 能够看到 PostgreSQL、Redis 和 Kubernetes 的连接状态。
8. 关闭 Kubernetes 集群后，页面能够正确显示连接异常，而不是展示伪造的正常数据。

## 12. 代码质量要求

1. 保持模块职责清晰。
2. 避免将全部业务逻辑写进 main.py。
3. API 层只负责参数接收、校验和响应。
4. Service 层负责业务处理。
5. Integrations 层负责外部系统接入。
6. Schema 层负责请求和响应模型。
7. 配置统一管理。
8. 不要随意引入不必要的依赖。
9. 不要为了减少代码量而牺牲可维护性。
10. 所有关键接口都要有异常处理和日志。
11. 不要将异常堆栈、密码或 kubeconfig 内容返回给前端。
12. 不要留下没有实现却返回成功的接口。
13. 不要使用 Mock 数据冒充真实 Kubernetes 数据。

## 13. 明确禁止的事项

第一阶段不要实现：

- 自研 Kubernetes Scheduler。
- GPU 真实设备监控。
- NVIDIA Device Plugin 安装。
- Prometheus 指标采集。
- OpenTelemetry 链路追踪。
- Agent 和 RAG。
- LLM 推理服务。
- 多集群管理。
- 多租户和 RBAC 管理。
- Kafka、复杂消息队列。
- 微服务拆分。

这些功能将在后续阶段逐步实现。

## 14. 执行方式

请按照以下步骤工作：

第一步：检查当前工作区，确认是否已有项目文件。如果已有文件，先分析，不要直接覆盖。

第二步：输出详细的实施计划，包括：

- 目录结构
- 依赖选型
- 模块职责
- 启动方式
- 关键 API 设计
- 测试方案

第三步：开始编码，按照模块逐步实现。

第四步：执行依赖安装、代码检查和自动化测试。

第五步：提供完整的本地启动和验证步骤。

不要只输出代码片段，需要实际创建和修改项目文件。

如果某个命令因当前环境缺少依赖无法执行，请明确指出，不要声称已经测试成功。

## 15. 最终交付要求

完成后请输出：

1. 实际创建的目录结构。
2. 已实现功能清单。
3. 主要技术实现说明。
4. 关键 API 列表及响应示例。
5. 数据库和 Redis 配置说明。
6. kind 集群创建步骤。
7. 前后端启动命令。
8. 自动化测试结果。
9. 真实集群集成测试结果。
10. 尚未实现的问题和已知限制。
11. 下一阶段建议。

特别注意：必须区分已经实现、已经测试、仅完成代码但未验证这三种状态。

本阶段最终验收标准：

**在 Linux 主机上运行 KubePilot AI，能够通过 FastAPI 连接真实 kind 集群，并在 Vue 管理控制台展示真实的 Kubernetes Node 和 Pod 信息。**
