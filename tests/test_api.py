from datetime import datetime, timezone
from types import SimpleNamespace
from unittest.mock import Mock

import pytest
from fastapi.testclient import TestClient
from kubernetes import config
from kubernetes.client.exceptions import ApiException

from app.db.session import engine
from app.main import app
from app.integrations.kubernetes.client import get_kubernetes_api, get_kubernetes_apps_api, kubernetes_client_provider


class FakeRedis:
    def __init__(self):
        self.ping_error = None

    async def ping(self):
        if self.ping_error:
            raise self.ping_error
        return True

    async def aclose(self):
        return None


@pytest.fixture
def client(monkeypatch):
    async def create_redis():
        return FakeRedis()

    monkeypatch.setattr("app.main.create_redis", create_redis)
    with TestClient(app) as test_client:
        yield test_client
    app.dependency_overrides.clear()


def test_live_and_ready(client, monkeypatch):
    connection = Mock()
    connection.__enter__ = Mock(return_value=connection)
    connection.__exit__ = Mock(return_value=False)
    monkeypatch.setattr(engine, "connect", Mock(return_value=connection))

    assert client.get("/api/v1/health/live").json() == {
        "code": "success",
        "message": "Success",
        "data": {"status": "ok"},
        "error": None,
    }
    response = client.get("/api/v1/health/ready")
    assert response.status_code == 200
    assert response.json()["code"] == "success"
    assert response.json()["message"] == "Success"
    assert response.json()["data"] == {
        "status": "ready",
        "dependencies": {"database": {"status": "ready"}, "redis": {"status": "ready"}},
    }
    connection.execute.assert_called_once()


def test_readiness_reports_each_dependency_without_details(client, monkeypatch):
    from redis.exceptions import RedisError
    from sqlalchemy.exc import SQLAlchemyError

    connection = Mock()
    connection.__enter__ = Mock(return_value=connection)
    connection.__exit__ = Mock(return_value=False)
    connection.execute.side_effect = SQLAlchemyError("password=secret")
    monkeypatch.setattr(engine, "connect", Mock(return_value=connection))
    client.app.state.redis.ping_error = RedisError("token=secret")

    response = client.get("/api/v1/health/ready")
    assert response.status_code == 503
    assert response.json() == {
        "code": "readiness_check_failed",
        "message": "One or more dependencies are unavailable",
        "data": {
            "status": "not_ready",
            "dependencies": {"database": {"status": "error"}, "redis": {"status": "error"}},
        },
    }
    assert "secret" not in response.text


def test_cluster_api(client, monkeypatch):
    api = Mock()
    api.list_node.return_value.items = [
        SimpleNamespace(status=SimpleNamespace(conditions=[SimpleNamespace(type="Ready", status="True")])),
        SimpleNamespace(status=SimpleNamespace(conditions=[SimpleNamespace(type="Ready", status="False")])),
    ]
    app.dependency_overrides[get_kubernetes_api] = lambda: api
    monkeypatch.setattr("app.services.kubernetes.get_kubernetes_version", lambda: "v1.30.0")
    monkeypatch.setattr("app.services.kubernetes.get_kubernetes_context", lambda: "dev-cluster")

    response = client.get("/api/v1/kubernetes/cluster")
    assert response.status_code == 200
    assert response.json()["data"] == {
        "connected": True,
        "current_context": "dev-cluster",
        "server_version": "v1.30.0",
        "node_count": 2,
        "ready_node_count": 1,
    }


def test_nodes_api(client):
    api = Mock()
    node = SimpleNamespace(
        metadata=SimpleNamespace(name="worker-1", labels={"node-role.kubernetes.io/worker": "", "kubepilot.io/workload": "general"}),
        status=SimpleNamespace(
            conditions=[SimpleNamespace(type="Ready", status="True")],
            node_info=SimpleNamespace(kubelet_version="v1.30.0"),
            capacity={"cpu": "4", "memory": "8Gi", "pods": "110"},
            allocatable={"cpu": "3900m", "memory": "7Gi", "pods": "100"},
        ),
    )
    api.list_node.return_value.items = [node]
    app.dependency_overrides[get_kubernetes_api] = lambda: api

    response = client.get("/api/v1/kubernetes/nodes")
    assert response.status_code == 200
    assert response.json()["data"][0]["roles"] == ["worker"]
    assert response.json()["data"][0]["labels"] == {"node-role.kubernetes.io/worker": "", "kubepilot.io/workload": "general"}
    assert response.json()["data"][0]["status"] == "Ready"
    assert response.json()["data"][0]["cpu_capacity"] == "4"
    assert response.json()["data"][0]["cpu_allocatable"] == "3900m"
    assert response.json()["data"][0]["memory_capacity"] == "8Gi"
    assert response.json()["data"][0]["pod_allocatable"] == "100"


def test_node_labels_empty_is_supported(client):
    api = Mock()
    node = SimpleNamespace(
        metadata=SimpleNamespace(name="worker-2", labels=None),
        status=SimpleNamespace(conditions=[], node_info=None, capacity=None, allocatable=None),
    )
    api.list_node.return_value.items = [node]
    app.dependency_overrides[get_kubernetes_api] = lambda: api

    response = client.get("/api/v1/kubernetes/nodes")

    assert response.status_code == 200
    assert response.json()["data"][0]["labels"] == {}


def test_pods_filters_and_pagination(client):
    api = Mock()
    pod = SimpleNamespace(
        metadata=SimpleNamespace(name="demo", namespace="apps", creation_timestamp=datetime(2024, 1, 1, tzinfo=timezone.utc)),
        spec=SimpleNamespace(node_name="worker-1", containers=[
            SimpleNamespace(name="web", image="nginx:1.27"),
            SimpleNamespace(name="sidecar", image="busybox:1.36"),
        ]),
        status=SimpleNamespace(phase="Running", pod_ip="10.0.0.2", container_statuses=[
            SimpleNamespace(name="web", state=SimpleNamespace(running=SimpleNamespace()), restart_count=2, ready=True),
        ]),
    )
    api.list_pod_for_all_namespaces.return_value = SimpleNamespace(
        items=[pod], metadata=SimpleNamespace(_continue="next-page")
    )
    api.list_namespaced_pod.return_value = SimpleNamespace(
        items=[], metadata=SimpleNamespace(_continue=None)
    )
    app.dependency_overrides[get_kubernetes_api] = lambda: api

    response = client.get("/api/v1/kubernetes/pods?node_name=worker-1&phase=Running&limit=5&continue_token=cursor")
    assert response.status_code == 200
    assert response.json()["data"]["items"][0]["namespace"] == "apps"
    assert response.json()["data"]["items"][0]["containers"] == [
        {"name": "web", "image": "nginx:1.27", "state": "running", "restart_count": 2, "ready": True},
        {"name": "sidecar", "image": "busybox:1.36", "state": None, "restart_count": 0, "ready": False},
    ]
    assert response.json()["data"]["continue_token"] == "next-page"
    api.list_pod_for_all_namespaces.assert_called_once_with(
        field_selector="spec.nodeName=worker-1,status.phase=Running",
        limit=5,
        _continue="cursor",
    )
    client.get("/api/v1/kubernetes/pods?namespace=apps")
    api.list_namespaced_pod.assert_called_once_with(
        namespace="apps",
        field_selector=None,
        limit=100,
        _continue=None,
    )
    invalid_response = client.get("/api/v1/kubernetes/pods?limit=501")
    assert invalid_response.status_code == 422
    assert invalid_response.json() == {
        "code": "validation_error",
        "message": "Invalid request parameters",
        "data": None,
        "error": {"code": "validation_error", "message": "Invalid request parameters"},
    }


def test_workload_tracking_api_returns_owner_linked_resources(client):
    deployment = SimpleNamespace(
        metadata=SimpleNamespace(uid="deployment-uid"),
        spec=SimpleNamespace(replicas=1, selector=SimpleNamespace(match_labels={"app": "demo"}, match_expressions=[])),
        status=SimpleNamespace(replicas=1, ready_replicas=0, available_replicas=0),
    )
    replica_set = SimpleNamespace(
        metadata=SimpleNamespace(name="demo-rs", uid="rs-uid", owner_references=[SimpleNamespace(uid="deployment-uid", controller=True)], creation_timestamp=datetime(2026, 1, 1, tzinfo=timezone.utc), deletion_timestamp=None),
        spec=SimpleNamespace(replicas=1, selector=SimpleNamespace(match_labels={"app": "demo"}, match_expressions=[])),
        status=SimpleNamespace(replicas=1, ready_replicas=0, available_replicas=0),
    )
    pod = SimpleNamespace(
        metadata=SimpleNamespace(name="demo-pod", namespace="kubepilot", uid="pod-uid", owner_references=[SimpleNamespace(uid="rs-uid", controller=True)], creation_timestamp=datetime(2026, 1, 1, tzinfo=timezone.utc), deletion_timestamp=None),
        spec=SimpleNamespace(containers=[SimpleNamespace(name="app", image="example:v1", resources=SimpleNamespace(requests={"cpu": "100m"}))], node_name=None, node_selector={}, affinity=None, tolerations=[]),
        status=SimpleNamespace(phase="Pending", conditions=[], container_statuses=[], start_time=None),
    )
    apps_api = Mock()
    apps_api.read_namespaced_deployment.return_value = deployment
    apps_api.list_namespaced_replica_set.return_value.items = [replica_set]
    core_api = Mock()
    core_api.list_namespaced_pod.return_value.items = [pod]
    core_api.list_namespaced_event.return_value.items = []
    core_api.list_node.return_value.items = []
    app.dependency_overrides[get_kubernetes_apps_api] = lambda: apps_api
    app.dependency_overrides[get_kubernetes_api] = lambda: core_api

    response = client.get("/api/v1/deployments/kubepilot/demo/tracking")

    assert response.status_code == 200
    payload = response.json()["data"]
    assert payload["desired_replicas"] == 1
    assert payload["replica_sets"][0]["pods"][0]["phase"] == "Pending"
    assert payload["replica_sets"][0]["pods"][0]["diagnoses"][0]["code"] == "pending_not_proven_unschedulable"


def test_kubernetes_error_does_not_expose_details(client):
    api = Mock()
    http_response = SimpleNamespace(
        status=403, reason="permission denied", data="token=secret", getheaders=lambda: {}
    )
    api.list_node.side_effect = ApiException(http_resp=http_response)
    app.dependency_overrides[get_kubernetes_api] = lambda: api

    response = client.get("/api/v1/kubernetes/nodes")
    assert response.status_code == 403
    assert response.json()["code"] == "kubernetes_error"
    assert response.json()["message"] == "Kubernetes API request failed"
    assert response.json()["data"] is None
    assert response.json()["error"] == {
        "code": "kubernetes_error",
        "message": "Kubernetes API request failed",
    }
    assert "secret" not in response.text


def test_unreachable_kubernetes_api_returns_502_without_details(client):
    api = Mock()
    api.list_node.side_effect = ApiException(status=None, reason="connection refused token=secret")
    app.dependency_overrides[get_kubernetes_api] = lambda: api

    response = client.get("/api/v1/kubernetes/nodes")

    assert response.status_code == 502
    assert response.json()["code"] == "kubernetes_error"
    assert response.json()["error"]["code"] == "kubernetes_error"
    assert "secret" not in response.text
    assert "Traceback" not in response.text


def test_kubernetes_context_failure_returns_503_without_details(client, monkeypatch):
    api = Mock()
    api.list_node.return_value.items = []
    app.dependency_overrides[get_kubernetes_api] = lambda: api
    monkeypatch.setattr(
        "app.integrations.kubernetes.client.get_settings",
        lambda: SimpleNamespace(kubeconfig=None, k8s_context=None),
    )
    monkeypatch.setattr(
        "app.integrations.kubernetes.client.config.list_kube_config_contexts",
        Mock(side_effect=config.ConfigException("token=secret")),
    )

    response = client.get("/api/v1/kubernetes/cluster")

    assert response.status_code == 503
    assert response.json()["code"] == "kubernetes_unavailable"
    assert response.json()["error"]["code"] == "kubernetes_unavailable"
    assert "secret" not in response.text
    assert "Traceback" not in response.text


def test_kubernetes_version_request_failure_returns_502_without_details(client, monkeypatch):
    api = Mock()
    api.list_node.return_value.items = []
    app.dependency_overrides[get_kubernetes_api] = lambda: api
    monkeypatch.setattr("app.services.kubernetes.get_kubernetes_context", lambda: "dev-cluster")
    monkeypatch.setattr(
        "app.integrations.kubernetes.client.client.VersionApi",
        lambda: SimpleNamespace(get_code=Mock(side_effect=ApiException(status=None, reason="offline token=secret"))),
    )

    response = client.get("/api/v1/kubernetes/cluster")

    assert response.status_code == 502
    assert response.json()["code"] == "kubernetes_error"
    assert response.json()["error"]["code"] == "kubernetes_error"
    assert "secret" not in response.text
    assert "Traceback" not in response.text


def test_kubernetes_client_initialization_failure_returns_503(client, monkeypatch):
    monkeypatch.setattr(
        "app.integrations.kubernetes.client.get_settings",
        lambda: SimpleNamespace(kubeconfig=None, k8s_context=None),
    )
    monkeypatch.setattr(
        "app.integrations.kubernetes.client.config.load_incluster_config",
        Mock(side_effect=config.ConfigException("token=secret")),
    )
    monkeypatch.setattr(
        "app.integrations.kubernetes.client.config.load_kube_config",
        Mock(side_effect=config.ConfigException("password=secret")),
    )
    kubernetes_client_provider.clear()
    try:
        response = client.get("/api/v1/kubernetes/nodes")
    finally:
        kubernetes_client_provider.clear()

    assert response.status_code == 503
    assert response.json() == {
        "code": "kubernetes_unavailable",
        "message": "Kubernetes client could not be initialized",
        "data": None,
        "error": {
            "code": "kubernetes_unavailable",
            "message": "Kubernetes client could not be initialized",
        },
    }
    assert "secret" not in response.text
