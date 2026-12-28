import asyncio
import json
from datetime import datetime, timedelta, timezone
from types import SimpleNamespace
from unittest.mock import Mock

import httpx
import pytest
from fastapi.testclient import TestClient
from kubernetes.client.exceptions import ApiException

from app.api.v1.monitoring import (
    _cpu_expr,
    _prom_points_by_container,
    get_prometheus_client,
)
from app.integrations.prometheus import PrometheusClient, PrometheusUnavailable
from app.main import app
from app.services.monitoring import parse_matrix, parse_vector, quantity, selector, sum_vector
from app.schemas.deployment import _quantity_value
from app.integrations.kubernetes.client import get_kubernetes_api, get_kubernetes_apps_api


class FakeRedis:
    async def aclose(self):
        return None


class FakePrometheus:
    def __init__(self):
        self.fail = False
        self.queries = []

    async def close(self):
        return None

    async def query(self, promql, at=None):
        self.queries.append(promql)
        if self.fail:
            raise PrometheusUnavailable
        now = datetime.now(timezone.utc).timestamp()
        if "container_cpu_usage_seconds_total" in promql:
            return [{"metric": {"node": "worker-1", "pod": "web-abc", "container": "app"}, "value": [now, "0.25"]}]
        if "container_memory_working_set_bytes" in promql:
            return [{"metric": {"node": "worker-1", "pod": "web-abc", "container": "app"}, "value": [now, "1048576"]}]
        return []

    async def query_range(self, promql, start, end, step):
        self.queries.append(promql)
        if self.fail:
            raise PrometheusUnavailable
        return [{"metric": {}, "values": [[start.timestamp(), "1.5"], [end.timestamp(), "2.5"]]}]


@pytest.fixture
def api_client(monkeypatch):
    async def create_redis():
        return FakeRedis()

    monkeypatch.setattr("app.main.create_redis", create_redis)
    fake_prom = FakePrometheus()
    monkeypatch.setattr("app.main.PrometheusClient", lambda *args: fake_prom)
    with TestClient(app) as client:
        app.dependency_overrides.clear()
        app.dependency_overrides[get_prometheus_client] = lambda: fake_prom
        yield client, fake_prom
    app.dependency_overrides.clear()


def test_prometheus_client_parses_success_and_empty_and_closes():
    async def run():
        async def handler(request):
            return httpx.Response(200, json={"status": "success", "data": {"resultType": "vector", "result": []}})

        client = PrometheusClient("http://prometheus.local", 0.1, 0.1)
        await client._client.aclose()
        client._client = httpx.AsyncClient(transport=httpx.MockTransport(handler), base_url="http://prometheus.local")
        assert await client.query("up") == []
        await client.close()
        assert client._client.is_closed

    asyncio.run(run())


@pytest.mark.parametrize("response", [
    httpx.Response(503, text="internal host secret"),
    httpx.Response(200, text="not json"),
    httpx.Response(200, json={"status": "error", "error": "secret"}),
    httpx.Response(200, json={"status": "success", "data": {"result": "invalid"}}),
])
def test_prometheus_client_rejects_http_and_invalid_payload(response):
    async def run():
        async def handler(request):
            return response

        client = PrometheusClient("http://prometheus.local")
        await client._client.aclose()
        client._client = httpx.AsyncClient(transport=httpx.MockTransport(handler), base_url="http://prometheus.local")
        with pytest.raises(PrometheusUnavailable):
            await client.query("up")
        await client.close()

    asyncio.run(run())


@pytest.mark.parametrize("error", [httpx.ConnectError("refused"), httpx.ReadTimeout("late")])
def test_prometheus_client_rejects_connection_and_timeout(error):
    async def run():
        async def handler(request):
            raise error

        client = PrometheusClient("http://prometheus.local")
        await client._client.aclose()
        client._client = httpx.AsyncClient(transport=httpx.MockTransport(handler), base_url="http://prometheus.local")
        with pytest.raises(PrometheusUnavailable):
            await client.query("up")
        await client.close()

    asyncio.run(run())


def test_monitoring_parsers_preserve_timestamps_units_and_ignore_invalid_points():
    vector = [{"metric": {"container": "a"}, "value": ["1700000000", "1.25"]}, {"metric": {}, "value": ["bad", "x"]}]
    total, sampled_at = sum_vector(vector)
    assert total == 1.25
    assert sampled_at == datetime.fromtimestamp(1700000000, timezone.utc)
    assert sum_vector([]) == (None, None)
    assert len(parse_vector(vector)) == 1
    matrix = parse_matrix([{"values": [[1700000000, "2"], [1700000030, "3"]]}, {"values": [[1700000000, "4"]]}])
    assert [(item.value, item.timestamp) for item in matrix] == [
        (6.0, datetime.fromtimestamp(1700000000, timezone.utc)),
        (3.0, datetime.fromtimestamp(1700000030, timezone.utc)),
    ]
    assert quantity({"cpu": "250m", "memory": "1Mi"}, "cpu") == 0.25
    assert quantity({"memory": "1Mi"}, "memory") == 1048576
    assert quantity({}, "cpu") is None
    assert _quantity_value("2", "cpu") == 2


def test_promql_labels_are_escaped_and_templates_exclude_empty_containers():
    assert selector(namespace='team"\\prod', pod="web-1") == 'namespace="team\\\"\\\\prod",pod="web-1"'
    expr = _cpu_expr(selector(node='node"\n'))
    assert 'container!=""' in expr and 'container!="POD"' in expr and 'image!=""' in expr
    assert 'node="node\\\"\\n"' in expr


def test_container_aggregation_deduplicates_names_and_keeps_all_label_series():
    result, timestamp = _prom_points_by_container([
        {"metric": {"container": "app", "cpu": "0"}, "value": [1700000000, "0.1"]},
        {"metric": {"container": "app", "cpu": "1"}, "value": [1700000030, "0.2"]},
        {"metric": {"container": "POD"}, "value": [1700000030, "100"]},
        {"metric": {"container": ""}, "value": [1700000030, "100"]},
    ])
    assert result["app"][0] == pytest.approx(0.3)
    assert timestamp == datetime.fromtimestamp(1700000030, timezone.utc)


def _kube_api():
    node = SimpleNamespace(
        metadata=SimpleNamespace(name="worker-1"),
        status=SimpleNamespace(
            conditions=[SimpleNamespace(type="Ready", status="True")],
            capacity={"cpu": "4", "memory": "8Gi"},
            allocatable={"cpu": "3900m", "memory": "7Gi"},
        ),
    )
    container = SimpleNamespace(name="app", resources=SimpleNamespace(requests={"cpu": "100m", "memory": "32Mi"}, limits={"cpu": "500m", "memory": "64Mi"}))
    pod = SimpleNamespace(
        metadata=SimpleNamespace(name="web-abc", namespace="apps", uid="pod-uid"),
        spec=SimpleNamespace(containers=[container]),
        status=SimpleNamespace(phase="Running", container_statuses=[SimpleNamespace(name="app", restart_count=2)]),
    )
    api = Mock()
    api.list_node.return_value.items = [node]
    api.read_node.return_value = node
    api.read_namespaced_pod.return_value = pod
    api.list_pod_for_all_namespaces.return_value.items = [pod]
    return api, pod


def test_monitoring_api_overview_node_and_pod(api_client):
    client, prom = api_client
    api, _ = _kube_api()
    app.dependency_overrides[get_kubernetes_api] = lambda: api

    overview = client.get("/api/v1/monitoring/cluster/overview")
    assert overview.status_code == 200
    data = overview.json()["data"]
    assert data["cpu_capacity"]["value"] == 4
    assert data["cpu_allocatable"]["value"] == pytest.approx(3.9)
    assert data["cpu_usage"]["value"] == 0.25
    assert data["memory_capacity"]["value"] == 8 * 1024**3
    assert data["pod_count"] == data["running_pod_count"] == 1

    node = client.get("/api/v1/monitoring/nodes/worker-1")
    assert node.status_code == 200
    assert node.json()["data"]["cpu_history"][0]["value"] == 1.5

    pod = client.get("/api/v1/monitoring/pods/apps/web-abc")
    assert pod.status_code == 200
    assert pod.json()["data"]["cpu_usage"]["value"] == 0.25
    assert pod.json()["data"]["containers"][0]["memory_requests"] == 32 * 1024**2
    assert pod.json()["data"]["restart_count"] == 2
    assert all("container!=" in query for query in prom.queries)


def test_monitoring_api_empty_metrics_and_terminated_pod(api_client):
    client, prom = api_client
    api, pod = _kube_api()
    prom.query = lambda *args, **kwargs: asyncio.sleep(0, result=[])
    api.read_namespaced_pod.return_value.status.phase = "Succeeded"
    app.dependency_overrides[get_kubernetes_api] = lambda: api
    result = client.get("/api/v1/monitoring/pods/apps/web-abc").json()["data"]
    assert result["terminated"] is True
    assert result["cpu_usage"]["value"] is None
    assert result["memory_usage"]["value"] is None
    assert result["containers"][0]["cpu_usage"]["value"] is None


def test_monitoring_query_validation_and_fixed_template(api_client):
    client, prom = api_client
    start = datetime.now(timezone.utc) - timedelta(hours=1)
    end = datetime.now(timezone.utc)
    response = client.get("/api/v1/monitoring/query", params={"metric": "arbitrary", "start": start.isoformat(), "end": end.isoformat()})
    assert response.status_code == 422
    response = client.get("/api/v1/monitoring/query", params={"metric": "pod_cpu", "start": start.isoformat(), "end": end.isoformat(), "step": 1})
    assert response.status_code == 422
    response = client.get("/api/v1/monitoring/query", params={"metric": "node_cpu", "start": start.isoformat(), "end": end.isoformat(), "node": 'x"} or vector(1)'})
    assert response.status_code == 200
    assert 'node="x\\\"} or vector(1)"' in prom.queries[-1]
    assert prom.queries[-1].count("{") == 1
    assert client.get("/api/v1/monitoring/query", params={"metric": "node_cpu", "start": start.isoformat(), "end": end.isoformat(), "namespace": "apps"}).status_code == 422


def test_monitoring_api_not_found_and_prometheus_unavailable(api_client):
    client, prom = api_client
    api, _ = _kube_api()
    api.read_node.side_effect = ApiException(status=404)
    app.dependency_overrides[get_kubernetes_api] = lambda: api
    assert client.get("/api/v1/monitoring/nodes/missing").status_code == 404

    api.read_node.side_effect = None
    prom.fail = True
    response = client.get("/api/v1/monitoring/nodes/worker-1")
    assert response.status_code == 503
    assert response.json()["code"] == "prometheus_unavailable"
    assert "prometheus.local" not in response.text


def test_deployment_api_uses_owner_references_and_selector(api_client):
    client, prom = api_client
    deployment = SimpleNamespace(
        metadata=SimpleNamespace(uid="deployment-uid"),
        spec=SimpleNamespace(replicas=1),
        status=SimpleNamespace(replicas=1, ready_replicas=1, available_replicas=1),
    )
    rs = SimpleNamespace(
        metadata=SimpleNamespace(uid="rs-uid", owner_references=[SimpleNamespace(uid="deployment-uid", controller=True)]),
        spec=SimpleNamespace(selector=SimpleNamespace(match_labels={"app": "web"}, match_expressions=[])),
    )
    _, pod = _kube_api()
    pod.metadata.owner_references = [SimpleNamespace(uid="rs-uid", controller=True)]
    rs_api = Mock()
    rs_api.read_namespaced_deployment.return_value = deployment
    rs_api.list_namespaced_replica_set.return_value.items = [rs]
    core_api, _ = _kube_api()
    core_api.list_namespaced_pod.return_value.items = [pod]
    app.dependency_overrides[get_kubernetes_api] = lambda: core_api
    app.dependency_overrides[get_kubernetes_apps_api] = lambda: rs_api

    response = client.get("/api/v1/monitoring/deployments/apps/web")
    assert response.status_code == 200
    assert response.json()["data"]["desired_replicas"] == 1
    assert response.json()["data"]["pods"][0]["pod_name"] == "web-abc"
    assert 'pod=~"^(?:web-abc)$"' in prom.queries[0]


def test_pod_and_deployment_not_found(api_client):
    client, _ = api_client
    core_api, _ = _kube_api()
    core_api.read_namespaced_pod.side_effect = ApiException(status=404)
    app.dependency_overrides[get_kubernetes_api] = lambda: core_api
    assert client.get("/api/v1/monitoring/pods/apps/missing").status_code == 404

    apps_api = Mock()
    apps_api.read_namespaced_deployment.side_effect = ApiException(status=404)
    app.dependency_overrides[get_kubernetes_apps_api] = lambda: apps_api
    assert client.get("/api/v1/monitoring/deployments/apps/missing").status_code == 404


def test_range_query_bounds_sample_count_and_empty_result(api_client):
    client, prom = api_client
    start = datetime.now(timezone.utc) - timedelta(days=8)
    end = datetime.now(timezone.utc)
    assert client.get("/api/v1/monitoring/query", params={"metric": "node_cpu", "start": start.isoformat(), "end": end.isoformat()}).status_code == 422
    start = end - timedelta(hours=1)
    assert client.get("/api/v1/monitoring/query", params={"metric": "node_cpu", "start": start.isoformat(), "end": end.isoformat(), "step": 30}).json()["data"]["samples"]
