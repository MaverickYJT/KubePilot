import json
import os
import time
from uuid import uuid4

import pytest
from fastapi.testclient import TestClient
from kubernetes import client as kube_client

from app.core.config import get_settings
from app.integrations.kubernetes.client import get_kubernetes_api, get_kubernetes_apps_api
from app.main import app


@pytest.mark.skipif(os.getenv("KUBEPILOT_KIND_PHASE23_INTEGRATION") != "1", reason="set KUBEPILOT_KIND_PHASE23_INTEGRATION=1 to run Phase 2.3 acceptance against kind")
def test_restricted_kind_workload_tracking_and_diagnosis(monkeypatch):
    settings = get_settings()
    assert settings.k8s_context == "kubepilot-api"
    assert settings.workload_namespace == "kubepilot"

    class FakeRedis:
        async def aclose(self):
            return None

    async def create_redis():
        return FakeRedis()

    monkeypatch.setattr("app.main.create_redis", create_redis)
    prefix = f"kp-phase23-{uuid4().hex[:8]}"
    names = {
        "normal": f"{prefix}-normal",
        "rollout": f"{prefix}-rollout",
        "selector": f"{prefix}-selector",
        "affinity": f"{prefix}-affinity",
        "taint": f"{prefix}-taint",
        "pending": f"{prefix}-pending",
    }
    created: list[str] = []
    core_api = get_kubernetes_api()
    apps_api = get_kubernetes_apps_api()

    def deployment_body(name: str, *, image="registry.k8s.io/pause:3.10", scheduling=None):
        body = {
            "namespace": "kubepilot",
            "name": name,
            "replicas": 1,
            "container_name": "pause",
            "image": image,
            "requests": {"cpu": "10m", "memory": "8Mi"},
        }
        if scheduling is not None:
            body["scheduling"] = scheduling
        return body

    def create(http: TestClient, key: str, body: dict):
        name = body["name"]
        created.append(name)
        response = http.post("/api/v1/deployments", headers={"Idempotency-Key": f"{name}-{key}"}, json=body)
        assert response.status_code == 201, response.text
        return response.json()["data"]

    def wait_tracking(http: TestClient, name: str, predicate, timeout=120):
        deadline = time.monotonic() + timeout
        last = None
        while time.monotonic() < deadline:
            response = http.get(f"/api/v1/deployments/kubepilot/{name}/tracking")
            assert response.status_code == 200, response.text
            last = response.json()["data"]
            if predicate(last):
                return last
            time.sleep(2)
        raise AssertionError(f"Tracking condition not reached for {name}; last={last}")

    with TestClient(app) as http:
        try:
            normal = create(http, "create", deployment_body(names["normal"]))
            normal_track = wait_tracking(
                http,
                names["normal"],
                lambda result: any(pod["uid"] and pod["phase"] in {"Running", "Succeeded"} for rs in result["replica_sets"] for pod in rs["pods"]),
            )
            normal_rs = next(rs for rs in normal_track["replica_sets"] if rs["pods"])
            normal_pod = normal_rs["pods"][0]
            rs_objects = apps_api.list_namespaced_replica_set(namespace="kubepilot", label_selector=f"app={names['normal']}").items
            pod_objects = core_api.list_namespaced_pod(namespace="kubepilot", label_selector=f"app={names['normal']}").items
            assert any(rs.metadata.uid == normal_rs["uid"] and any(owner.uid == normal["metadata"]["uid"] for owner in (rs.metadata.owner_references or [])) for rs in rs_objects)
            assert any(pod.metadata.uid == normal_pod["uid"] and any(owner.uid == normal_rs["uid"] for owner in (pod.metadata.owner_references or [])) for pod in pod_objects)

            rollout = create(http, "create", deployment_body(names["rollout"]))
            update = None
            for attempt in range(3):
                rollout_detail = http.get(f"/api/v1/deployments/kubepilot/{names['rollout']}").json()["data"]
                update = http.patch(
                    f"/api/v1/deployments/kubepilot/{names['rollout']}",
                    headers={"Idempotency-Key": f"{names['rollout']}-update-{attempt}"},
                    json={"resource_version": rollout_detail["resource_version"], "image": f"registry.k8s.io/pause:phase23-{attempt}"},
                )
                if update.status_code != 409:
                    break
            assert update is not None and update.status_code == 200, update.text if update else "Update was not attempted"
            rollout_track = wait_tracking(http, names["rollout"], lambda result: len(result["replica_sets"]) >= 2)
            assert {rs["uid"] for rs in rollout_track["replica_sets"]}.__len__() >= 2

            create(http, "create", deployment_body(names["selector"], scheduling={"node_selector": {"kubepilot.io/phase23-never": "true"}}))
            selector_track = wait_tracking(
                http,
                names["selector"],
                lambda result: any(pod["scheduled_condition"] and pod["scheduled_condition"]["status"] == "False" and any(event["reason"] == "FailedScheduling" for event in pod["events"]) for rs in result["replica_sets"] for pod in rs["pods"]),
            )

            create(http, "create", deployment_body(names["affinity"], scheduling={"node_affinity": {"required": [{"match_expressions": [{"key": "kubernetes.io/hostname", "operator": "In", "values": [f"{prefix}-no-such-node"]}]}]}}))
            affinity_track = wait_tracking(
                http,
                names["affinity"],
                lambda result: any(pod["scheduled_condition"] and pod["scheduled_condition"]["status"] == "False" and any(event["reason"] == "FailedScheduling" for event in pod["events"]) for rs in result["replica_sets"] for pod in rs["pods"]),
            )

            nodes = core_api.list_node().items
            tainted_node = next((node for node in nodes if any(taint.effect == "NoSchedule" for taint in (node.spec.taints or []))), None)
            if tainted_node is None:
                pytest.skip("kind cluster has no existing NoSchedule taint; test did not alter cluster Nodes")
            taint_key = next(taint.key for taint in tainted_node.spec.taints if taint.effect == "NoSchedule")
            create(http, "create", deployment_body(names["taint"], scheduling={"node_affinity": {"required": [{"match_expressions": [{"key": "kubernetes.io/hostname", "operator": "In", "values": [tainted_node.metadata.name]}]}]}}))
            taint_track = wait_tracking(
                http,
                names["taint"],
                lambda result: any(pod["scheduled_condition"] and pod["scheduled_condition"]["status"] == "False" and any(event["reason"] == "FailedScheduling" for event in pod["events"]) for rs in result["replica_sets"] for pod in rs["pods"]),
            )

            create(http, "create", deployment_body(names["pending"]))
            pending_detail = http.get(f"/api/v1/deployments/kubepilot/{names['pending']}").json()["data"]
            patched = None
            for _ in range(3):
                current = apps_api.read_namespaced_deployment(name=names["pending"], namespace="kubepilot")
                try:
                    patched = apps_api.patch_namespaced_deployment(
                        name=names["pending"],
                        namespace="kubepilot",
                        body={"metadata": {"resourceVersion": current.metadata.resource_version}, "spec": {"template": {"spec": {"schedulerName": f"{prefix}-no-scheduler"}}}},
                    )
                    break
                except kube_client.exceptions.ApiException as exc:
                    if exc.status != 409:
                        raise
            assert patched is not None and patched.metadata.uid == pending_detail["metadata"]["uid"]
            pending_track = wait_tracking(
                http,
                names["pending"],
                lambda result: any(pod["phase"] == "Pending" and not any(event["reason"] == "FailedScheduling" for event in pod["events"]) for rs in result["replica_sets"] for pod in rs["pods"]),
            )

            assert any(item["code"] == "failed_scheduling" for rs in selector_track["replica_sets"] for pod in rs["pods"] for item in pod["diagnoses"])
            affinity_pod = next(pod for rs in affinity_track["replica_sets"] for pod in rs["pods"] if pod["scheduled_condition"] and pod["scheduled_condition"]["status"] == "False")
            assert any(item["code"] in {"failed_scheduling", "no_node_matches_scheduling_constraints"} for item in affinity_pod["diagnoses"])
            taint_pod = next(pod for rs in taint_track["replica_sets"] for pod in rs["pods"] if pod["scheduled_condition"] and pod["scheduled_condition"]["status"] == "False")
            assert any(item["code"] in {"failed_scheduling", "no_node_matches_scheduling_constraints"} for item in taint_pod["diagnoses"])
            assert any(taint_key in evidence for item in taint_pod["diagnoses"] for evidence in item["evidence"])
            pending_pod = next(pod for rs in pending_track["replica_sets"] for pod in rs["pods"] if pod["phase"] == "Pending")
            assert all(item["code"] != "failed_scheduling" for item in pending_pod["diagnoses"])

            for workload_name, tracking in ((names["selector"], selector_track), (names["affinity"], affinity_track), (names["taint"], taint_track)):
                for replica_set in tracking["replica_sets"]:
                    for pod in replica_set["pods"]:
                        live_events = core_api.list_namespaced_event(namespace="kubepilot", field_selector=f"involvedObject.uid={pod['uid']}", limit=200).items
                        live_uids = {event.metadata.uid for event in live_events if event.involved_object.uid == pod["uid"]}
                        assert all(event["uid"] in live_uids for event in pod["events"])
                        assert pod["replica_set_name"] == replica_set["name"]
                assert workload_name == tracking["name"]
            selector_pod = next(pod for rs in selector_track["replica_sets"] for pod in rs["pods"] if pod["events"])
            failed_event = next(event for event in selector_pod["events"] if event["reason"] == "FailedScheduling")
            failed_diagnosis = next(item for item in selector_pod["diagnoses"] if item["code"] == "failed_scheduling")
            assert failed_event["uid"]
            assert selector_pod["uid"] in {item.metadata.uid for item in core_api.list_namespaced_pod(namespace="kubepilot", label_selector=f"app={names['selector']}").items}
            assert failed_event["message"] in failed_diagnosis["evidence"]
            assert [event["last_timestamp"] for event in selector_pod["events"] if event["last_timestamp"]] == sorted([event["last_timestamp"] for event in selector_pod["events"] if event["last_timestamp"]], reverse=True)

            normal_pod_object = next(pod for pod in pod_objects if pod.metadata.uid == normal_pod["uid"])
            assert any(owner.uid == normal_rs["uid"] for owner in normal_pod_object.metadata.owner_references)
            evidence = {
                "created_resources": created,
                "normal_chain": {"deployment_uid": normal["metadata"]["uid"], "replica_set_uid": normal_rs["uid"], "pod_uid": normal_pod["uid"]},
                "rollout_replica_sets": [{"name": item["name"], "uid": item["uid"]} for item in rollout_track["replica_sets"]],
                "scenarios": {
                    "selector": [{"pod_uid": pod["uid"], "phase": pod["phase"], "scheduled": pod["scheduled_condition"], "events": pod["events"], "diagnoses": pod["diagnoses"]} for rs in selector_track["replica_sets"] for pod in rs["pods"]],
                    "affinity": [{"pod_uid": pod["uid"], "phase": pod["phase"], "scheduled": pod["scheduled_condition"], "events": pod["events"], "diagnoses": pod["diagnoses"]} for rs in affinity_track["replica_sets"] for pod in rs["pods"]],
                    "taint": [{"pod_uid": pod["uid"], "phase": pod["phase"], "scheduled": pod["scheduled_condition"], "events": pod["events"], "diagnoses": pod["diagnoses"]} for rs in taint_track["replica_sets"] for pod in rs["pods"]],
                    "pending_without_failed_scheduling": {"pod_uid": pending_pod["uid"], "phase": pending_pod["phase"], "scheduled": pending_pod["scheduled_condition"], "events": pending_pod["events"], "diagnoses": pending_pod["diagnoses"]},
                    "normal_events": {"pod_uid": normal_pod["uid"], "events": normal_pod["events"]},
                },
            }
            print(f"PHASE23_EVIDENCE={json.dumps(evidence, default=str, sort_keys=True)}")
        finally:
            for name in created:
                try:
                    apps_api.read_namespaced_deployment(name=name, namespace="kubepilot")
                except kube_client.exceptions.ApiException as exc:
                    if exc.status == 404:
                        continue
                    raise
                apps_api.delete_namespaced_deployment(name=name, namespace="kubepilot", body=kube_client.V1DeleteOptions())
                deadline = time.monotonic() + 60
                while time.monotonic() < deadline:
                    remaining = core_api.list_namespaced_pod(namespace="kubepilot", label_selector=f"app={name}").items
                    if not remaining:
                        break
                    time.sleep(1)
