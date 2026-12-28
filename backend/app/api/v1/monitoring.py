import re
from datetime import datetime, timedelta, timezone
from typing import Any

from fastapi import APIRouter, Depends, HTTPException, Query, Request
from starlette.concurrency import run_in_threadpool

from app.integrations.kubernetes.client import call_kubernetes_api, get_kubernetes_api, get_kubernetes_apps_api
from app.integrations.prometheus import PrometheusClient
from app.schemas.common import ApiResponse
from app.schemas.deployment import _quantity_value
from app.schemas.monitoring import (
    ClusterOverview,
    ContainerUsage,
    DeploymentMonitoring,
    DeploymentPodUsage,
    HistoryResult,
    MetricValue,
    NodeMonitoring,
    PodMonitoring,
    Sample,
)
from app.services.monitoring import parse_matrix, parse_vector, quantity, selector, sum_vector
from app.services.workload_tracking import _controller_owner_uid, _label_selector

router = APIRouter(prefix="/monitoring", tags=["monitoring"])


def get_prometheus_client(request: Request) -> PrometheusClient:
    return request.app.state.prometheus


def _mv(value: float | None, unit: str, timestamp: datetime | None = None) -> MetricValue:
    return MetricValue(value=value, unit=unit, sample_time=timestamp)


def _quantity_sum(nodes: list[Any], field: str, resource: str) -> float | None:
    values = []
    for node in nodes:
        raw = getattr(getattr(node, "status", None), field, None) or {}
        if resource in raw:
            try:
                values.append(float(_quantity_value(str(raw[resource]), resource)))
            except (ValueError, OverflowError):
                continue
    return sum(values) if values else None


async def _range(client: PrometheusClient, promql: str, start: datetime, end: datetime, step: int) -> list[Sample]:
    return parse_matrix(await client.query_range(promql, start, end, step))


def _cpu_expr(matcher: str) -> str:
    return f'sum by (node) (rate(container_cpu_usage_seconds_total{{{matcher},container!="",container!="POD",image!=""}}[5m]))'


def _memory_expr(matcher: str) -> str:
    return f'sum by (node) (container_memory_working_set_bytes{{{matcher},container!="",container!="POD",image!=""}})'


def _pod_cpu_expr(matcher: str, grouping: str = "pod,container") -> str:
    return f'sum by ({grouping}) (rate(container_cpu_usage_seconds_total{{{matcher},container!="",container!="POD",image!=""}}[5m]))'


def _pod_memory_expr(matcher: str, grouping: str = "pod,container") -> str:
    return f'sum by ({grouping}) (container_memory_working_set_bytes{{{matcher},container!="",container!="POD",image!=""}})'


def _pod_matcher(namespace: str, names: list[str]) -> str:
    pattern = "^(?:" + "|".join(re.escape(name).replace("\\-", "-") for name in names) + ")$"
    return f'{selector(namespace=namespace)},pod=~{json_quote(pattern)}'


def _prom_points_by_container(result: list[dict[str, Any]]) -> tuple[dict[str, tuple[float, datetime]], datetime | None]:
    containers: dict[str, tuple[float, datetime]] = {}
    stamps = []
    for labels, value, timestamp in parse_vector(result):
        name = labels.get("container")
        if not name or name == "POD":
            continue
        old = containers.get(name)
        containers[name] = (value + (old[0] if old else 0.0), max(timestamp, old[1]) if old else timestamp)
        stamps.append(timestamp)
    return containers, max(stamps) if stamps else None


@router.get("/cluster/overview", response_model=ApiResponse[ClusterOverview])
async def cluster_overview(api=Depends(get_kubernetes_api), prom: PrometheusClient = Depends(get_prometheus_client)):
    nodes_result = await run_in_threadpool(call_kubernetes_api, api.list_node)
    pods_result = await run_in_threadpool(call_kubernetes_api, api.list_pod_for_all_namespaces)
    nodes = nodes_result.items
    pods = pods_result.items
    cpu_usage_result = await prom.query('sum(rate(container_cpu_usage_seconds_total{container!="",container!="POD",image!=""}[5m]))')
    memory_usage_result = await prom.query('sum(container_memory_working_set_bytes{container!="",container!="POD",image!=""})')
    cpu_usage, cpu_time = sum_vector(cpu_usage_result)
    memory_usage, memory_time = sum_vector(memory_usage_result)
    return ApiResponse(data=ClusterOverview(
        node_count=len(nodes),
        ready_node_count=sum(any(c.type == "Ready" and c.status == "True" for c in (node.status.conditions or [])) for node in nodes),
        cpu_capacity=_mv(_quantity_sum(nodes, "capacity", "cpu"), "cores"),
        cpu_allocatable=_mv(_quantity_sum(nodes, "allocatable", "cpu"), "cores"),
        cpu_usage=_mv(cpu_usage, "cores", cpu_time),
        memory_capacity=_mv(_quantity_sum(nodes, "capacity", "memory"), "bytes"),
        memory_allocatable=_mv(_quantity_sum(nodes, "allocatable", "memory"), "bytes"),
        memory_usage=_mv(memory_usage, "bytes", memory_time),
        pod_count=len(pods),
        running_pod_count=sum(getattr(pod.status, "phase", None) == "Running" for pod in pods),
        pending_pod_count=sum(getattr(pod.status, "phase", None) == "Pending" for pod in pods),
    ))


@router.get("/nodes/{node_name}", response_model=ApiResponse[NodeMonitoring])
async def node_monitoring(node_name: str, api=Depends(get_kubernetes_api), prom: PrometheusClient = Depends(get_prometheus_client)):
    node = await run_in_threadpool(call_kubernetes_api, api.read_node, name=node_name)
    matcher = selector(node=node_name)
    now = datetime.now(timezone.utc)
    start = now - timedelta(hours=1)
    cpu = sum_vector(await prom.query(_cpu_expr(matcher)))
    memory = sum_vector(await prom.query(_memory_expr(matcher)))
    cpu_history = await _range(prom, _cpu_expr(matcher), start, now, 30)
    memory_history = await _range(prom, _memory_expr(matcher), start, now, 30)
    return ApiResponse(data=NodeMonitoring(
        node_name=node_name,
        cpu_usage=_mv(cpu[0], "cores", cpu[1]),
        cpu_capacity=_mv(_quantity_sum([node], "capacity", "cpu"), "cores"),
        cpu_allocatable=_mv(_quantity_sum([node], "allocatable", "cpu"), "cores"),
        memory_usage=_mv(memory[0], "bytes", memory[1]),
        memory_capacity=_mv(_quantity_sum([node], "capacity", "memory"), "bytes"),
        memory_allocatable=_mv(_quantity_sum([node], "allocatable", "memory"), "bytes"),
        cpu_history=cpu_history,
        memory_history=memory_history,
    ))


@router.get("/pods/{namespace}/{pod_name}", response_model=ApiResponse[PodMonitoring])
async def pod_monitoring(namespace: str, pod_name: str, api=Depends(get_kubernetes_api), prom: PrometheusClient = Depends(get_prometheus_client)):
    pod = await run_in_threadpool(call_kubernetes_api, api.read_namespaced_pod, name=pod_name, namespace=namespace)
    matcher = selector(namespace=namespace, pod=pod_name)
    phase = getattr(pod.status, "phase", None)
    terminated = phase in {"Succeeded", "Failed"}
    cpu_map: dict[str, tuple[float, datetime]] = {}
    memory_map: dict[str, tuple[float, datetime]] = {}
    if not terminated:
        cpu_map, _ = _prom_points_by_container(await prom.query(_pod_cpu_expr(matcher)))
        memory_map, _ = _prom_points_by_container(await prom.query(_pod_memory_expr(matcher)))
    spec_containers = {container.name: container for container in (pod.spec.containers or [])}
    status_containers = {item.name: item for item in (getattr(pod.status, "container_statuses", None) or [])}
    names = sorted(spec_containers)
    containers = []
    sample_times = []
    for name in names:
        spec = spec_containers.get(name)
        resources = getattr(spec, "resources", None) if spec else None
        requests = getattr(resources, "requests", None) or {}
        limits = getattr(resources, "limits", None) or {}
        cpu_value = cpu_map.get(name)
        memory_value = memory_map.get(name)
        if cpu_value:
            sample_times.append(cpu_value[1])
        if memory_value:
            sample_times.append(memory_value[1])
        containers.append(ContainerUsage(
            container_name=name,
            cpu_usage=_mv(cpu_value[0] if cpu_value else None, "cores", cpu_value[1] if cpu_value else None),
            memory_usage=_mv(memory_value[0] if memory_value else None, "bytes", memory_value[1] if memory_value else None),
            cpu_requests=quantity(requests, "cpu"),
            cpu_limits=quantity(limits, "cpu"),
            memory_requests=quantity(requests, "memory"),
            memory_limits=quantity(limits, "memory"),
        ))
    return ApiResponse(data=PodMonitoring(
        namespace=namespace,
        pod_name=pod_name,
        phase=phase,
        terminated=terminated,
        cpu_usage=_mv(sum((item[0] for item in cpu_map.values()), 0.0) if cpu_map else None, "cores", max(sample_times) if sample_times else None),
        memory_usage=_mv(sum((item[0] for item in memory_map.values()), 0.0) if memory_map else None, "bytes", max(sample_times) if sample_times else None),
        containers=containers,
        restart_count=sum(getattr(item, "restart_count", 0) or 0 for item in status_containers.values()),
        sample_time=max(sample_times) if sample_times else None,
    ))


async def _deployment_pods(namespace: str, deployment_name: str, apps_api: Any, core_api: Any):
    deployment = await run_in_threadpool(call_kubernetes_api, apps_api.read_namespaced_deployment, name=deployment_name, namespace=namespace)
    uid = getattr(deployment.metadata, "uid", None)
    rs_result = await run_in_threadpool(call_kubernetes_api, apps_api.list_namespaced_replica_set, namespace=namespace)
    replica_sets = [rs for rs in rs_result.items if uid and _controller_owner_uid(rs) == uid]
    pods: list[Any] = []
    seen: set[str] = set()
    for replica_set in replica_sets:
        rs_uid = getattr(replica_set.metadata, "uid", None)
        label_selector = _label_selector(getattr(getattr(replica_set, "spec", None), "selector", None))
        if not rs_uid or not label_selector:
            continue
        result = await run_in_threadpool(call_kubernetes_api, core_api.list_namespaced_pod, namespace=namespace, label_selector=label_selector)
        for pod in result.items:
            pod_uid = getattr(pod.metadata, "uid", None)
            if _controller_owner_uid(pod) == rs_uid and pod_uid and pod_uid not in seen:
                pods.append(pod)
                seen.add(pod_uid)
    return deployment, pods


@router.get("/deployments/{namespace}/{deployment_name}", response_model=ApiResponse[DeploymentMonitoring])
async def deployment_monitoring(namespace: str, deployment_name: str, apps_api=Depends(get_kubernetes_apps_api), api=Depends(get_kubernetes_api), prom: PrometheusClient = Depends(get_prometheus_client)):
    deployment, pods = await _deployment_pods(namespace, deployment_name, apps_api, api)
    pod_names = sorted({pod.metadata.name for pod in pods})
    cpu_map: dict[str, tuple[float, datetime]] = {}
    memory_map: dict[str, tuple[float, datetime]] = {}
    if pod_names:
        matcher = _pod_matcher(namespace, pod_names)
        cpu_map, _ = _prom_points_by_pod(await prom.query(_pod_cpu_expr(matcher, "pod")))
        memory_map, _ = _prom_points_by_pod(await prom.query(_pod_memory_expr(matcher, "pod")))
    pod_usage = [DeploymentPodUsage(
        pod_name=pod.metadata.name,
        phase=getattr(pod.status, "phase", None) or "Unknown",
        cpu_usage=_mv(cpu_map[pod.metadata.name][0], "cores", cpu_map[pod.metadata.name][1]) if pod.metadata.name in cpu_map else _mv(None, "cores"),
        memory_usage=_mv(memory_map[pod.metadata.name][0], "bytes", memory_map[pod.metadata.name][1]) if pod.metadata.name in memory_map else _mv(None, "bytes"),
    ) for pod in pods]
    now = datetime.now(timezone.utc)
    start = now - timedelta(hours=1)
    cpu_history = memory_history = []
    if pod_names:
        cpu_history = await _range(prom, _pod_cpu_expr(matcher, "pod"), start, now, 30)
        memory_history = await _range(prom, _pod_memory_expr(matcher, "pod"), start, now, 30)
    status = getattr(deployment, "status", None)
    cpu_values = [value[0] for value in cpu_map.values()]
    memory_values = [value[0] for value in memory_map.values()]
    cpu_time = max((value[1] for value in cpu_map.values()), default=None)
    memory_time = max((value[1] for value in memory_map.values()), default=None)
    return ApiResponse(data=DeploymentMonitoring(
        namespace=namespace,
        deployment_name=deployment_name,
        desired_replicas=getattr(deployment.spec, "replicas", None) or 0,
        current_replicas=getattr(status, "replicas", None) or 0,
        ready_replicas=getattr(status, "ready_replicas", None) or 0,
        available_replicas=getattr(status, "available_replicas", None) or 0,
        cpu_usage=_mv(sum(cpu_values) if cpu_values else None, "cores", cpu_time),
        memory_usage=_mv(sum(memory_values) if memory_values else None, "bytes", memory_time),
        pods=pod_usage,
        cpu_history=cpu_history,
        memory_history=memory_history,
    ))


def json_quote(value: str) -> str:
    import json
    return json.dumps(value, ensure_ascii=True)


def _prom_points_by_pod(result: list[dict[str, Any]]) -> tuple[dict[str, tuple[float, datetime]], datetime | None]:
    pods: dict[str, tuple[float, datetime]] = {}
    stamps = []
    for labels, value, timestamp in parse_vector(result):
        name = labels.get("pod")
        if not name:
            continue
        old = pods.get(name)
        pods[name] = (value + (old[0] if old else 0.0), max(timestamp, old[1]) if old else timestamp)
        stamps.append(timestamp)
    return pods, max(stamps) if stamps else None


_METRICS = {
    "node_cpu": ("cores", lambda p: _cpu_expr(p), "node"),
    "node_memory": ("bytes", lambda p: _memory_expr(p), "node"),
    "pod_cpu": ("cores", lambda p: _pod_cpu_expr(p, "pod"), "pod"),
    "pod_memory": ("bytes", lambda p: _pod_memory_expr(p, "pod"), "pod"),
    "deployment_cpu": ("cores", lambda p: _pod_cpu_expr(p, "pod"), "deployment"),
    "deployment_memory": ("bytes", lambda p: _pod_memory_expr(p, "pod"), "deployment"),
}


@router.get("/query", response_model=ApiResponse[HistoryResult])
async def monitoring_query(
    metric: str,
    start: datetime,
    end: datetime,
    step: int = Query(30, ge=30, le=3600),
    namespace: str | None = Query(None, min_length=1, max_length=63),
    node: str | None = Query(None, min_length=1, max_length=253),
    pod: str | None = Query(None, min_length=1, max_length=253),
    deployment: str | None = Query(None, min_length=1, max_length=253),
    api=Depends(get_kubernetes_api),
    apps_api=Depends(get_kubernetes_apps_api),
    prom: PrometheusClient = Depends(get_prometheus_client),
):
    if metric not in _METRICS:
        raise HTTPException(status_code=422, detail="Unsupported metric type")
    if start.tzinfo is None or end.tzinfo is None or end <= start:
        raise HTTPException(status_code=422, detail="start and end must be timezone-aware and ordered")
    duration = (end - start).total_seconds()
    if end > datetime.now(timezone.utc) + timedelta(minutes=1):
        raise HTTPException(status_code=422, detail="end cannot be in the future")
    if duration > 7 * 24 * 3600 or duration < step or (duration // step) + 1 > 10000:
        raise HTTPException(status_code=422, detail="Time range or sample count exceeds the allowed limit")
    unit, expression, target = _METRICS[metric]
    labels: dict[str, str] = {}
    if namespace:
        labels["namespace"] = namespace
    if target == "node":
        if node:
            labels["node"] = node
        if namespace or pod or deployment:
            raise HTTPException(status_code=422, detail="This metric only accepts the node filter")
    elif target == "pod":
        if not namespace or not pod or node or deployment:
            raise HTTPException(status_code=422, detail="Pod metrics require namespace and pod only")
        labels["namespace"] = namespace
        labels["pod"] = pod
    else:
        if not namespace or not deployment or node or pod:
            raise HTTPException(status_code=422, detail="Deployment metrics require namespace and deployment only")
        labels["namespace"] = namespace
        _, owned_pods = await _deployment_pods(namespace, deployment, apps_api, api)
        names = sorted({item.metadata.name for item in owned_pods})
        if not names:
            raise HTTPException(status_code=404, detail="Deployment has no current owned Pods")
        matcher = _pod_matcher(namespace, names)
        samples = await _range(prom, expression(matcher), start, end, step)
        return ApiResponse(data=HistoryResult(metric=metric, unit=unit, start=start, end=end, step_seconds=step, samples=samples[:10000]))
    samples = await _range(prom, expression(selector(**labels)), start, end, step)
    return ApiResponse(data=HistoryResult(metric=metric, unit=unit, start=start, end=end, step_seconds=step, samples=samples[:10000]))
