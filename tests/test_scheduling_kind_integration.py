import os
import time
from uuid import uuid4

import pytest
from fastapi.testclient import TestClient
from kubernetes import client as kube_client

from app.core.config import get_settings
from app.integrations.kubernetes.client import get_kubernetes_api, get_kubernetes_apps_api
from app.main import app
from app.schemas.deployment import Scheduling


@pytest.mark.skipif(os.getenv("KUBEPILOT_KIND_SCHEDULING_INTEGRATION") != "1", reason="set KUBEPILOT_KIND_SCHEDULING_INTEGRATION=1 to run scheduling checks against kind")
def test_restricted_kind_scheduling_constraints_lifecycle(monkeypatch):
    settings = get_settings()
    assert settings.k8s_context == "kubepilot-api"
    assert settings.workload_namespace == "kubepilot"

    class FakeRedis:
        async def aclose(self):
            return None

    async def create_redis():
        return FakeRedis()

    monkeypatch.setattr("app.main.create_redis", create_redis)
    prefix = f"kp-phase22-{uuid4().hex[:8]}"
    workloads = [
        {
            "name": f"{prefix}-selector",
            "scheduling": {"node_selector": {"kubepilot.io/workload": "general"}},
            "expected_node": "kubepilot-worker",
        },
        {
            "name": f"{prefix}-required",
            "scheduling": {"node_affinity": {"required": [{"match_expressions": [{"key": "kubernetes.io/hostname", "operator": "In", "values": ["kubepilot-worker2"]}]}]}},
            "expected_node": "kubepilot-worker2",
        },
        {
            "name": f"{prefix}-preferred",
            "scheduling": {"node_affinity": {"preferred": [{"weight": 90, "preference": {"match_expressions": [{"key": "kubepilot.io/workload", "operator": "In", "values": ["batch"]}]}}]}},
            "expected_node": None,
        },
        {
            "name": f"{prefix}-toleration",
            "scheduling": {
                "node_selector": {"kubepilot.io/workload": "system"},
                "tolerations": [{"key": "node-role.kubernetes.io/control-plane", "operator": "Exists", "value": "", "effect": "NoSchedule"}],
            },
            "expected_node": "kubepilot-control-plane",
        },
    ]
    created = []
    core_api = get_kubernetes_api()
    apps_api = get_kubernetes_apps_api()

    with TestClient(app) as http:
        try:
            nodes = http.get("/api/v1/kubernetes/nodes")
            assert nodes.status_code == 200, nodes.text
            node_map = {node["name"]: node for node in nodes.json()["data"]}
            assert node_map["kubepilot-worker"]["labels"]["kubepilot.io/workload"] == "general"
            taints = http.get("/api/v1/nodes/kubepilot-control-plane/taints")
            assert taints.status_code == 200, taints.text
            assert any(item["key"] == "node-role.kubernetes.io/control-plane" and item["effect"] == "NoSchedule" for item in taints.json()["data"]["taints"])

            for workload in workloads:
                payload = {
                    "name": workload["name"],
                    "namespace": "kubepilot",
                    "replicas": 1,
                    "container_name": "pause",
                    "image": "registry.k8s.io/pause:3.10",
                    "scheduling": workload["scheduling"],
                }
                response = http.post("/api/v1/deployments", json=payload)
                assert response.status_code == 201, response.text
                created.append(workload["name"])
                detail = http.get(f"/api/v1/deployments/kubepilot/{workload['name']}")
                assert detail.status_code == 200, detail.text
                saved = apps_api.read_namespaced_deployment(name=workload["name"], namespace="kubepilot")
                actual_selector = saved.spec.template.spec.node_selector or {}
                assert actual_selector == workload["scheduling"].get("node_selector", {})
                assert detail.json()["data"]["pod_template"]["scheduling"]["node_selector"] == workload["scheduling"].get("node_selector", {})
                expected_scheduling = Scheduling.model_validate(workload["scheduling"]).model_dump(mode="json")
                assert detail.json()["data"]["pod_template"]["scheduling"] == expected_scheduling
                assert saved.spec.template.spec.affinity is not None or "node_affinity" not in workload["scheduling"]

            selector_name = workloads[0]["name"]
            selector_patch = http.patch(f"/api/v1/deployments/kubepilot/{selector_name}", json={"scheduling": {"tolerations": []}})
            assert selector_patch.status_code == 200, selector_patch.text
            selector_after_patch = apps_api.read_namespaced_deployment(name=selector_name, namespace="kubepilot")
            assert selector_after_patch.spec.template.spec.node_selector == {"kubepilot.io/workload": "general"}
            assert selector_after_patch.spec.template.spec.tolerations in (None, [])

            required_name = workloads[1]["name"]
            patch = http.patch(f"/api/v1/deployments/kubepilot/{required_name}", json={"scheduling": {"node_selector": {"kubepilot.io/workload": "batch"}}})
            assert patch.status_code == 200, patch.text
            after_patch = apps_api.read_namespaced_deployment(name=required_name, namespace="kubepilot")
            assert after_patch.spec.template.spec.node_selector == {"kubepilot.io/workload": "batch"}
            assert after_patch.spec.template.spec.affinity.node_affinity.required_during_scheduling_ignored_during_execution.node_selector_terms[0].match_expressions[0].values == ["kubepilot-worker2"]

            deadline = time.monotonic() + 120
            scheduled = {}
            while time.monotonic() < deadline:
                for workload in workloads:
                    if workload["name"] in scheduled:
                        continue
                    pods = core_api.list_namespaced_pod(namespace="kubepilot", label_selector=f"app={workload['name']}").items
                    if pods and pods[0].spec.node_name:
                        scheduled[workload["name"]] = pods[0].spec.node_name
                if len(scheduled) == len(workloads):
                    break
                time.sleep(2)
            assert set(scheduled) == {item["name"] for item in workloads}, "Not all test Pods reached a Node"
            assert scheduled[workloads[0]["name"]] == "kubepilot-worker"
            assert scheduled[workloads[2]["name"]] in {"kubepilot-worker", "kubepilot-worker2", "kubepilot-control-plane"}
            assert scheduled[workloads[3]["name"]] == "kubepilot-control-plane"

            audits = http.get("/api/v1/audits", params={"namespace": "kubepilot", "resource_type": "deployment", "page": 1, "page_size": 100})
            assert audits.status_code == 200, audits.text
            names = {item["resource_name"] for item in audits.json()["data"]["items"]}
            assert set(created).issubset(names)
        finally:
            for name in created:
                try:
                    current = apps_api.read_namespaced_deployment(name=name, namespace="kubepilot")
                except kube_client.exceptions.ApiException as exc:
                    if exc.status == 404:
                        continue
                    raise
                apps_api.delete_namespaced_deployment(name=name, namespace="kubepilot", body=kube_client.V1DeleteOptions())
                deadline = time.monotonic() + 30
                while time.monotonic() < deadline:
                    remaining = core_api.list_namespaced_pod(namespace="kubepilot", label_selector=f"app={name}").items
                    if not remaining:
                        break
                    time.sleep(1)
