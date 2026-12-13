from datetime import datetime
from types import SimpleNamespace
from unittest.mock import Mock

import pytest
from fastapi.testclient import TestClient
from sqlalchemy import create_engine
from sqlalchemy.exc import SQLAlchemyError
from sqlalchemy.orm import Session
from sqlalchemy.pool import StaticPool

from app.core.config import Settings
from app.db.models import OperationAudit
from app.db.session import Base, get_db
from app.integrations.kubernetes.client import KubernetesRequestError, get_kubernetes_apps_api
from app.main import app
from app.schemas.deployment import DeploymentCreate
from app.services.audit import acquire_idempotent_audit, finish_audit, start_audit


@pytest.fixture
def db_session():
    engine = create_engine("sqlite://", connect_args={"check_same_thread": False}, poolclass=StaticPool)
    Base.metadata.create_all(engine)
    with Session(engine) as session:
        yield session
    Base.metadata.drop_all(engine)
    engine.dispose()


@pytest.fixture
def client(db_session, monkeypatch):
    class FakeRedis:
        async def aclose(self):
            pass

    async def create_redis():
        return FakeRedis()

    monkeypatch.setattr("app.main.create_redis", create_redis)
    monkeypatch.setattr("app.api.v1.deployments.get_settings", lambda: Settings(workload_namespace="kubepilot", dev_operator="local-dev"))
    app.dependency_overrides[get_db] = lambda: db_session
    with TestClient(app) as test_client:
        yield test_client
    app.dependency_overrides.clear()


def _deployment(name="api", namespace="kubepilot"):
    container = SimpleNamespace(name="api", image="example:v1", ports=[], resources=SimpleNamespace(requests={}, limits={}))
    return SimpleNamespace(
        metadata=SimpleNamespace(name=name, namespace=namespace, uid="uid", creation_timestamp=datetime(2026, 1, 1), labels={"app": name}, resource_version="42"),
        spec=SimpleNamespace(replicas=2, selector=SimpleNamespace(match_labels={"app": name}), template=SimpleNamespace(metadata=SimpleNamespace(labels={"app": name}), spec=SimpleNamespace(containers=[container]))),
        status=SimpleNamespace(replicas=2, ready_replicas=1, available_replicas=1, updated_replicas=2, conditions=[]),
    )


def test_quantity_validation_accepts_units_and_rejects_negative_or_invalid():
    DeploymentCreate(
        name="api", namespace="kubepilot", container_name="api", image="example:v1",
        requests={"cpu": "500m", "memory": "128Mi"}, limits={"cpu": "1", "memory": "256Mi"},
    )
    for key, value in (("cpu", "-1"), ("memory", "12widgets"), ("cpu", "1Gi")):
        with pytest.raises(ValueError):
            DeploymentCreate(name="api", namespace="kubepilot", container_name="api", image="example:v1", requests={key: value})
    with pytest.raises(ValueError):
        DeploymentCreate(name="api", namespace="kubepilot", container_name="api", image="example:v1", replicas=101)


def test_create_uses_expected_payload_and_audits_namespace(client, db_session, monkeypatch):
    api = Mock()
    api.create_namespaced_deployment.return_value = _deployment()
    monkeypatch.setattr("app.services.deployments.get_kubernetes_apps_api", lambda: api)

    response = client.post("/api/v1/deployments", headers={"Idempotency-Key": "create-api-ok"}, json={"name": "api", "namespace": "kubepilot", "container_name": "api", "image": "example:v1", "requests": {"cpu": "250m"}})

    assert response.status_code == 201
    assert response.json()["data"]["metadata"]["namespace"] == "kubepilot"
    assert api.create_namespaced_deployment.call_args.kwargs["namespace"] == "kubepilot"
    assert db_session.query(OperationAudit).one().status == "SUCCESS"


def test_create_namespace_mismatch_does_not_create_audit(client, db_session):
    response = client.post("/api/v1/deployments", headers={"Idempotency-Key": "create-api-denied"}, json={"name": "api", "namespace": "attacker", "container_name": "api", "image": "example:v1"})
    assert response.status_code == 403
    assert db_session.query(OperationAudit).count() == 0


def test_list_and_detail_convert_sdk_objects_to_dtos(client):
    api = Mock()
    api.list_namespaced_deployment.return_value.items = [_deployment()]
    api.read_namespaced_deployment.return_value = _deployment()
    app.dependency_overrides[get_kubernetes_apps_api] = lambda: api

    listed = client.get("/api/v1/deployments?namespace=kubepilot&name=api&label_selector=app%3Dapi")
    detail = client.get("/api/v1/deployments/kubepilot/api")

    assert listed.status_code == detail.status_code == 200
    summary = listed.json()["data"]["items"][0]
    assert {"uid", "updated_replicas", "created_at", "selector", "conditions"}.issubset(summary)
    assert set(detail.json()["data"]) == {"metadata", "spec", "status", "replicas", "selector", "pod_template", "container_info", "resources", "conditions", "resource_version"}
    api.list_namespaced_deployment.assert_called_once_with(namespace="kubepilot", field_selector="metadata.name=api", label_selector="app=api")
    api.read_namespaced_deployment.assert_called_once_with(name="api", namespace="kubepilot")


def test_patch_delete_use_exact_path_and_write_namespace_lock(client, db_session, monkeypatch):
    api = Mock()
    api.read_namespaced_deployment.return_value = _deployment()
    api.patch_namespaced_deployment.return_value = _deployment()
    monkeypatch.setattr("app.services.deployments.get_kubernetes_apps_api", lambda: api)

    denied = client.patch("/api/v1/deployments/other/api", headers={"Idempotency-Key": "update-denied"}, json={"resource_version": "42", "image": "example:v2"})
    assert denied.status_code == 403
    assert db_session.query(OperationAudit).count() == 0

    response = client.patch("/api/v1/deployments/kubepilot/api", headers={"Idempotency-Key": "update-ok"}, json={"resource_version": "42", "image": "example:v2"})
    assert response.status_code == 200
    api.delete_namespaced_deployment.return_value = None
    response = client.delete("/api/v1/deployments/kubepilot/api", headers={"Idempotency-Key": "delete-ok"})
    assert response.status_code == 200
    assert api.delete_namespaced_deployment.call_args.kwargs == {"name": "api", "namespace": "kubepilot"}


def test_patch_rejects_stale_resource_version_without_overwriting_new_state(client, db_session, monkeypatch):
    api = Mock()
    current = _deployment()
    current.spec.replicas = 5
    current.metadata.resource_version = "43"
    api.read_namespaced_deployment.return_value = current
    monkeypatch.setattr("app.services.deployments.get_kubernetes_apps_api", lambda: api)

    response = client.patch(
        "/api/v1/deployments/kubepilot/api",
        headers={"Idempotency-Key": "stale-update"},
        json={"resource_version": "42", "scheduling": {"tolerations": []}},
    )

    assert response.status_code == 409
    api.patch_namespaced_deployment.assert_not_called()
    assert current.spec.replicas == 5
    assert db_session.query(OperationAudit).one().status == "FAILED"


def test_kubernetes_error_mapping_and_audit_sanitization(client, db_session, monkeypatch):
    api = Mock()
    api.create_namespaced_deployment.side_effect = KubernetesRequestError(409)
    monkeypatch.setattr("app.services.deployments.get_kubernetes_apps_api", lambda: api)

    response = client.post("/api/v1/deployments", headers={"Idempotency-Key": "create-api-conflict"}, json={"name": "api", "namespace": "kubepilot", "container_name": "api", "image": "private-image"})

    assert response.status_code == 409
    assert "private-image" not in response.text
    audit = db_session.query(OperationAudit).one()
    assert audit.status == "FAILED"
    assert audit.error_type == "Conflict"
    assert audit.error_message == "Kubernetes operation failed"


def test_success_audit_commit_failure_is_logged_and_swallowed(db_session, caplog):
    audit = OperationAudit(action="CREATE", resource_type="deployment", resource_name="api", namespace="kubepilot", operator="local-dev", status="PENDING", request_data={})
    db_session.add(audit)
    db_session.commit()
    db_session.commit = Mock(side_effect=SQLAlchemyError("private database details"))
    finish_audit(db_session, audit, status="SUCCESS")
    assert "Unable to persist deployment audit status" in caplog.text
    assert "private database details" not in caplog.text


def test_idempotent_audit_replays_success_without_second_kubernetes_write(client, db_session, monkeypatch):
    api = Mock()
    api.create_namespaced_deployment.return_value = _deployment()
    monkeypatch.setattr("app.services.deployments.get_kubernetes_apps_api", lambda: api)
    payload = {"name": "api", "namespace": "kubepilot", "container_name": "api", "image": "example:v1"}
    headers = {"Idempotency-Key": "same-create"}

    first = client.post("/api/v1/deployments", headers=headers, json=payload)
    second = client.post("/api/v1/deployments", headers=headers, json=payload)

    assert first.status_code == second.status_code == 201
    assert first.json()["data"] == second.json()["data"]
    api.create_namespaced_deployment.assert_called_once()
    audit = db_session.query(OperationAudit).one()
    assert audit.status == "SUCCESS"
    assert audit.result_data == first.json()["data"]


def test_same_request_id_concurrent_api_calls_execute_one_write(client, db_session, monkeypatch):
    from concurrent.futures import ThreadPoolExecutor
    from threading import Event

    entered = Event()
    release = Event()
    api = Mock()
    def create_once(**kwargs):
        entered.set()
        assert release.wait(timeout=5)
        return _deployment()
    api.create_namespaced_deployment.side_effect = create_once
    monkeypatch.setattr("app.services.deployments.get_kubernetes_apps_api", lambda: api)
    payload = {"name": "api", "namespace": "kubepilot", "container_name": "api", "image": "example:v1"}
    headers = {"Idempotency-Key": "parallel-same-request"}

    with ThreadPoolExecutor(max_workers=1) as executor:
        first_future = executor.submit(client.post, "/api/v1/deployments", headers=headers, json=payload)
        assert entered.wait(timeout=5)
        second = client.post("/api/v1/deployments", headers=headers, json=payload)
        release.set()
        first = first_future.result(timeout=5)

    assert first.status_code == 201
    assert second.status_code == 409
    api.create_namespaced_deployment.assert_called_once()
    assert db_session.query(OperationAudit).one().status == "SUCCESS"


def test_idempotency_key_reuse_with_different_request_conflicts(client, db_session, monkeypatch):
    api = Mock()
    api.create_namespaced_deployment.return_value = _deployment()
    monkeypatch.setattr("app.services.deployments.get_kubernetes_apps_api", lambda: api)
    headers = {"Idempotency-Key": "key-reuse"}
    first = client.post("/api/v1/deployments", headers=headers, json={"name": "api", "namespace": "kubepilot", "container_name": "api", "image": "example:v1"})
    second = client.post("/api/v1/deployments", headers=headers, json={"name": "api", "namespace": "kubepilot", "container_name": "api", "image": "example:v2"})
    assert first.status_code == 201
    assert second.status_code == 409
    api.create_namespaced_deployment.assert_called_once()
    assert db_session.query(OperationAudit).one().status == "SUCCESS"


def test_idempotent_request_id_is_unique_under_concurrent_acquisition(tmp_path):
    from concurrent.futures import ThreadPoolExecutor

    from sqlalchemy.orm import Session

    engine = create_engine(f"sqlite:///{tmp_path / 'idempotency.db'}", connect_args={"check_same_thread": False})
    Base.metadata.create_all(engine)
    def acquire():
        with Session(engine) as session:
            return acquire_idempotent_audit(
                session, request_id="race-key", action="DELETE", resource_name="api", namespace="kubepilot", operator="local-dev", request_data={}
            )[0].id

    with ThreadPoolExecutor(max_workers=2) as executor:
        identifiers = list(executor.map(lambda _: acquire(), range(2)))
    with Session(engine) as session:
        assert identifiers[0] == identifiers[1]
        assert session.query(OperationAudit).filter_by(request_id="race-key").count() == 1
    Base.metadata.drop_all(engine)
    engine.dispose()


def test_failed_idempotent_request_is_not_replayed_by_api(client, db_session, monkeypatch):
    api = Mock()
    api.create_namespaced_deployment.side_effect = KubernetesRequestError(403)
    monkeypatch.setattr("app.services.deployments.get_kubernetes_apps_api", lambda: api)
    payload = {"name": "api", "namespace": "kubepilot", "container_name": "api", "image": "example:v1"}
    headers = {"Idempotency-Key": "failed-once"}

    first = client.post("/api/v1/deployments", headers=headers, json=payload)
    retry = client.post("/api/v1/deployments", headers=headers, json=payload)

    assert first.status_code == 403
    assert retry.status_code == 409
    api.create_namespaced_deployment.assert_called_once()
    assert db_session.query(OperationAudit).one().status == "FAILED"


def test_pending_and_failed_idempotency_requests_are_never_replayed(db_session):
    pending, acquired = acquire_idempotent_audit(
        db_session, request_id="pending-key", action="UPDATE", resource_name="api", namespace="kubepilot", operator="local-dev", request_data={"image": "v2"}
    )
    assert acquired
    duplicate, acquired = acquire_idempotent_audit(
        db_session, request_id="pending-key", action="UPDATE", resource_name="api", namespace="kubepilot", operator="local-dev", request_data={"image": "v2"}
    )
    assert duplicate.id == pending.id and not acquired and duplicate.status == "PENDING"
    finish_audit(db_session, pending, status="FAILED", error_type="KubernetesError")
    duplicate, acquired = acquire_idempotent_audit(
        db_session, request_id="pending-key", action="UPDATE", resource_name="api", namespace="kubepilot", operator="local-dev", request_data={"image": "v2"}
    )
    assert duplicate.status == "FAILED" and not acquired


def test_successful_kubernetes_write_with_lost_response_is_marked_unknown_and_not_replayed(client, db_session, monkeypatch):
    api = Mock()
    api.create_namespaced_deployment.side_effect = KubernetesRequestError(502, outcome_unknown=True)
    monkeypatch.setattr("app.services.deployments.get_kubernetes_apps_api", lambda: api)
    payload = {"name": "api", "namespace": "kubepilot", "container_name": "api", "image": "example:v1"}
    headers = {"Idempotency-Key": "lost-response"}

    first = client.post("/api/v1/deployments", headers=headers, json=payload)
    retry = client.post("/api/v1/deployments", headers=headers, json=payload)

    assert first.status_code == 503
    assert retry.status_code == 409
    api.create_namespaced_deployment.assert_called_once()
    audit = db_session.query(OperationAudit).one()
    assert audit.status == "UNKNOWN"
    assert audit.error_type == "OutcomeUnknown"
    assert audit.error_message == "Kubernetes operation outcome is unknown"
    status = client.get("/api/v1/audits/request-status", params={"request_id": "lost-response"})
    assert status.status_code == 200
    assert status.json()["data"]["status"] == "UNKNOWN"
    assert status.json()["data"]["resource_name"] == "api"
    assert status.json()["data"]["result_data"] is None


def test_idempotent_audit_finish_database_error_leaves_pending_and_blocks_replay(client, db_session, monkeypatch):
    api = Mock()
    api.create_namespaced_deployment.return_value = _deployment()
    monkeypatch.setattr("app.services.deployments.get_kubernetes_apps_api", lambda: api)
    original_commit = db_session.commit
    commits = {"count": 0}
    def fail_finish_commit():
        commits["count"] += 1
        if commits["count"] == 1:
            return original_commit()
        raise SQLAlchemyError("db unavailable")
    db_session.commit = Mock(side_effect=fail_finish_commit)
    payload = {"name": "api", "namespace": "kubepilot", "container_name": "api", "image": "example:v1"}
    headers = {"Idempotency-Key": "audit-db-failure"}
    response = client.post("/api/v1/deployments", headers=headers, json=payload)
    db_session.commit = original_commit
    audit = db_session.query(OperationAudit).one()
    retry = client.post("/api/v1/deployments", headers=headers, json=payload)
    assert response.status_code == 503
    assert audit.status == "PENDING"
    assert retry.status_code == 409
    api.create_namespaced_deployment.assert_called_once()
    status = client.get("/api/v1/audits/request-status", params={"request_id": "audit-db-failure"})
    assert status.status_code == 200
    assert status.json()["data"]["status"] == "PENDING"
    assert status.json()["data"]["result_data"] is None


def test_request_status_api_returns_success_result_and_unknown_states(client, db_session, monkeypatch):
    api = Mock()
    api.create_namespaced_deployment.return_value = _deployment()
    monkeypatch.setattr("app.services.deployments.get_kubernetes_apps_api", lambda: api)
    payload = {"name": "api", "namespace": "kubepilot", "container_name": "api", "image": "example:v1"}
    response = client.post("/api/v1/deployments", headers={"Idempotency-Key": "status-success"}, json=payload)
    assert response.status_code == 201

    status = client.get("/api/v1/audits/request-status", params={"request_id": "status-success"})
    assert status.status_code == 200
    assert status.json()["data"]["status"] == "SUCCESS"
    assert status.json()["data"]["result_data"] == response.json()["data"]
    assert "request_fingerprint" not in status.json()["data"]
    assert "request_payload" not in status.json()["data"]

    unknown = OperationAudit(
        action="CREATE", resource_type="deployment", resource_name="api", namespace="kubepilot",
        operator="local-dev", status="UNKNOWN", request_data={}, request_id="status-unknown",
        request_fingerprint="fingerprint", error_type="OutcomeUnknown", error_message="Kubernetes operation outcome is unknown",
    )
    db_session.add(unknown)
    db_session.commit()
    unknown_status = client.get("/api/v1/audits/request-status", params={"request_id": "status-unknown"})
    assert unknown_status.status_code == 200
    assert unknown_status.json()["data"]["status"] == "UNKNOWN"
    assert unknown_status.json()["data"]["result_data"] is None
    assert unknown_status.json()["data"]["error_type"] == "OutcomeUnknown"


def test_request_status_api_reports_pending_and_unknown_requests(client, db_session):
    for request_id, status in (("status-pending", "PENDING"), ("status-failed", "FAILED")):
        db_session.add(OperationAudit(
            action="UPDATE", resource_type="deployment", resource_name="api", namespace="kubepilot",
            operator="local-dev", status=status, request_data={"image": "v2"}, request_id=request_id,
            request_fingerprint="fingerprint",
        ))
    db_session.commit()

    for request_id, expected in (("status-pending", "PENDING"), ("status-failed", "FAILED")):
        response = client.get("/api/v1/audits/request-status", params={"request_id": request_id})
        assert response.status_code == 200
        assert response.json()["data"]["status"] == expected

    assert client.get("/api/v1/audits/request-status", params={"request_id": "missing"}).status_code == 404
    assert client.get("/api/v1/audits/request-status").status_code == 422


def test_pending_audit_committed_before_call(db_session):
    record = start_audit(db_session, action="CREATE", resource_name="api", namespace="kubepilot", operator="local-dev", request_data={})
    assert record.status == "PENDING"
    finish_audit(db_session, record, status="SUCCESS")
    assert record.finished_at is not None
