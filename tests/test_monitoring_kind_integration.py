import os
from datetime import datetime, timedelta, timezone

import pytest
from fastapi.testclient import TestClient

from app.core.config import get_settings
from app.integrations.kubernetes.client import get_kubernetes_api
from app.integrations.prometheus import PrometheusClient
from app.main import app


@pytest.mark.skipif(
    os.getenv("KUBEPILOT_PROMETHEUS_INTEGRATION") != "1",
    reason="set KUBEPILOT_PROMETHEUS_INTEGRATION=1 and PROMETHEUS_BASE_URL to run against kind",
)
def test_monitoring_api_against_kind_prometheus(monkeypatch):
    class FakeRedis:
        async def aclose(self):
            return None

    async def create_redis():
        return FakeRedis()

    monkeypatch.setattr("app.main.create_redis", create_redis)
    settings = get_settings()
    monkeypatch.setattr("app.main.PrometheusClient", lambda *args: PrometheusClient(settings.prometheus_base_url, settings.prometheus_connect_timeout, settings.prometheus_read_timeout))
    api = get_kubernetes_api()
    nodes = api.list_node().items
    assert nodes
    node_name = nodes[0].metadata.name

    with TestClient(app) as client:
        overview = client.get("/api/v1/monitoring/cluster/overview")
        assert overview.status_code == 200, overview.text
        overview_data = overview.json()["data"]
        assert overview_data["node_count"] >= 1
        assert overview_data["cpu_capacity"]["value"] is not None
        assert overview_data["memory_capacity"]["value"] is not None

        node = client.get(f"/api/v1/monitoring/nodes/{node_name}")
        assert node.status_code == 200, node.text
        node_data = node.json()["data"]
        assert node_data["node_name"] == node_name
        assert node_data["cpu_capacity"]["value"] is not None
        assert node_data["memory_capacity"]["value"] is not None
        assert node_data["cpu_usage"]["value"] is not None
        assert node_data["memory_usage"]["value"] is not None

        history = client.get(
            "/api/v1/monitoring/query",
            params={
                "metric": "node_cpu",
                "node": node_name,
                "start": (datetime.now(timezone.utc) - timedelta(minutes=10)).isoformat(),
                "end": datetime.now(timezone.utc).isoformat(),
                "step": 30,
            },
        )
        assert history.status_code == 200, history.text
        assert history.json()["data"]["unit"] == "cores"
        assert history.json()["data"]["samples"]
