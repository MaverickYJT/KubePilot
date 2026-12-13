import os
import time
from uuid import uuid4

import pytest
from fastapi.testclient import TestClient

from app.core.config import get_settings
from app.integrations.kubernetes.client import get_kubernetes_api
from app.main import app


@pytest.mark.skipif(os.getenv("KUBEPILOT_KIND_INTEGRATION") != "1", reason="set KUBEPILOT_KIND_INTEGRATION=1 to run against kind")
def test_restricted_kind_deployment_audit_lifecycle(monkeypatch):
    settings = get_settings()
    assert settings.k8s_context == "kubepilot-api"
    assert settings.workload_namespace == "kubepilot"

    class FakeRedis:
        async def aclose(self):
            return None

    async def create_redis():
        return FakeRedis()

    monkeypatch.setattr("app.main.create_redis", create_redis)
    name = f"kp-phase21-{uuid4().hex[:10]}"
    image = "registry.k8s.io/pause:3.10"
    created = False

    with TestClient(app) as client:
        try:
            response = client.post("/api/v1/deployments", headers={"Idempotency-Key": f"{name}-create"}, json={
                "namespace": "kubepilot",
                "name": name,
                "replicas": 1,
                "container_name": "pause",
                "image": image,
                "requests": {"cpu": "50m", "memory": "16Mi"},
                "limits": {"cpu": "100m", "memory": "32Mi"},
            })
            assert response.status_code == 201, response.text
            created = True

            conflict = client.post("/api/v1/deployments", headers={"Idempotency-Key": f"{name}-conflict"}, json={
                "namespace": "kubepilot",
                "name": name,
                "replicas": 1,
                "container_name": "pause",
                "image": image,
            })
            assert conflict.status_code == 409, conflict.text

            current = client.get(f"/api/v1/deployments/kubepilot/{name}").json()["data"]
            updated = client.patch(f"/api/v1/deployments/kubepilot/{name}", headers={"Idempotency-Key": f"{name}-update"}, json={
                "resource_version": current["resource_version"],
                "replicas": 2,
                "image": "registry.k8s.io/pause:3.9",
                "requests": {"cpu": "100m", "memory": "24Mi"},
                "limits": {"cpu": "200m", "memory": "48Mi"},
            })
            assert updated.status_code == 200, updated.text
            detail = updated.json()["data"]
            assert detail["spec"]["replicas"] == 2
            assert detail["container_info"][0]["image"] == "registry.k8s.io/pause:3.9"
            assert detail["resources"]["requests"] == {"cpu": "100m", "memory": "24Mi"}
            assert detail["resources"]["limits"] == {"cpu": "200m", "memory": "48Mi"}

            api = get_kubernetes_api()
            deadline = time.monotonic() + 60
            pod_found = False
            while time.monotonic() < deadline:
                pods = api.list_namespaced_pod(namespace="kubepilot", label_selector=f"app={name}").items
                if pods:
                    pod_found = True
                    break
                time.sleep(2)
            assert pod_found, "Kubernetes did not create a Pod for the test Deployment"

            deleted = client.delete(f"/api/v1/deployments/kubepilot/{name}", headers={"Idempotency-Key": f"{name}-delete"})
            assert deleted.status_code == 200, deleted.text
            created = False

            audits = client.get(
                "/api/v1/audits",
                params={"namespace": "kubepilot", "resource_type": "deployment", "resource_name": name, "page": 1, "page_size": 20},
            )
            assert audits.status_code == 200, audits.text
            records = audits.json()["data"]["items"]
            assert [record["status"] for record in records].count("FAILED") == 1
            assert [record["status"] for record in records].count("SUCCESS") == 3
        finally:
            if created:
                cleanup = client.delete(f"/api/v1/deployments/kubepilot/{name}", headers={"Idempotency-Key": f"{name}-cleanup"})
                assert cleanup.status_code in {200, 404}
