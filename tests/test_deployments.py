from datetime import datetime
from types import SimpleNamespace
from unittest.mock import Mock

import pytest
from fastapi.testclient import TestClient
from sqlalchemy import create_engine
from sqlalchemy.orm import Session
from sqlalchemy.pool import StaticPool

from app.db.models import OperationAudit
from app.db.session import Base, get_db
from app.main import app
from app.schemas.deployment import DeploymentCreate, DeploymentUpdate
from app.services.audit import _sanitize_payload, finish_audit, list_audits, start_audit
from app.services.deployments import update_deployment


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
        async def ping(self):
            return True

        async def aclose(self):
            return None

    async def create_redis():
        return FakeRedis()

    monkeypatch.setattr("app.main.create_redis", create_redis)
    monkeypatch.setattr("app.api.v1.deployments.get_settings", lambda: SimpleNamespace(dev_operator="operator-a", workload_namespace="kubepilot"))
    app.dependency_overrides[get_db] = lambda: db_session
    with TestClient(app) as test_client:
        yield test_client
    app.dependency_overrides.clear()


def _deployment(name="web", namespace="kubepilot"):
    container = SimpleNamespace(name="web", image="nginx:1", ports=[], resources=SimpleNamespace(requests={}, limits={}))
    template = SimpleNamespace(metadata=SimpleNamespace(labels={"app": name}), spec=SimpleNamespace(containers=[container]))
    return SimpleNamespace(
        metadata=SimpleNamespace(name=name, namespace=namespace, uid="uid-1", creation_timestamp=datetime(2026, 1, 1), labels={"app": name}, resource_version="42"),
        spec=SimpleNamespace(replicas=2, selector=SimpleNamespace(match_labels={"app": name}), template=template),
        status=SimpleNamespace(replicas=2, ready_replicas=1, available_replicas=1, updated_replicas=2, conditions=[]),
    )


def test_deployment_schema_validates_quantities_and_replica_limit():
    value = DeploymentCreate(
        name="web", namespace="kubepilot", container_name="web", image="nginx:1",
        requests={"cpu": "500m", "memory": "128Mi"}, limits={"cpu": "1", "memory": "256Mi"},
    )
    assert value.replicas == 1
    with pytest.raises(ValueError):
        DeploymentCreate(name="bad", namespace="kubepilot", container_name="app", image="x", replicas=101)
    with pytest.raises(ValueError):
        DeploymentCreate(name="bad", namespace="kubepilot", container_name="app", image="x", requests={"cpu": "2"}, limits={"cpu": "1"})
    with pytest.raises(ValueError):
        DeploymentCreate(name="bad", namespace="kubepilot", container_name="app", image="x", requests={"memory": "12widgets"})
    with pytest.raises(ValueError):
        DeploymentCreate.model_validate({"name": "x", "namespace": "kubepilot", "container_name": "x", "image": "x", "service_account_name": "sensitive"})


def test_update_schema_only_allows_replica_image_and_quantities():
    update = DeploymentUpdate.model_validate({"resource_version": "42", "image": "new:tag"})
    assert update.model_dump(exclude_unset=True) == {"resource_version": "42", "image": "new:tag"}
    for payload in ({"container_name": "other"}, {"port": 9090}, {"labels": {"team": "x"}}):
        with pytest.raises(ValueError):
            DeploymentUpdate.model_validate({"resource_version": "42", **payload})


def test_update_schema_rejects_null_replicas_and_image():
    for payload in ({"replicas": None}, {"image": None}, {"requests": None}, {"limits": None}):
        with pytest.raises(ValueError):
            DeploymentUpdate.model_validate({"resource_version": "42", **payload})


def test_patch_api_rejects_null_non_clearable_fields_before_audit(client, db_session):
    for payload in ({"replicas": None}, {"image": None}, {"requests": None}, {"limits": None}):
        response = client.patch(
            "/api/v1/deployments/kubepilot/web",
            headers={"Idempotency-Key": f"null-{len(payload)}-{next(iter(payload))}"},
            json={"resource_version": "42", **payload},
        )
        assert response.status_code == 422
    assert db_session.query(OperationAudit).count() == 0


def test_update_schema_preserves_unset_replicas_and_image():
    update = DeploymentUpdate.model_validate({"resource_version": "42", "scheduling": {}})
    assert update.model_fields_set == {"resource_version", "scheduling"}
    assert update.replicas is None
    assert update.image is None


def test_update_deployment_preserves_fields_not_in_update():
    app_api = Mock()
    current = _deployment()
    app_api.read_namespaced_deployment.return_value = current
    app_api.patch_namespaced_deployment.return_value = current

    result = update_deployment("web", "kubepilot", DeploymentUpdate(resource_version="42", image="new:tag"), app_api)

    assert result.spec.pod_template.containers[0].image == "nginx:1"
    patch = app_api.patch_namespaced_deployment.call_args.kwargs["body"]
    assert patch["metadata"]["resourceVersion"] == "42"
    assert patch["spec"] == {"template": {"spec": {"containers": [{"name": "web", "image": "new:tag"}]}}}
    assert current.spec.replicas == 2
    assert current.metadata.labels == {"app": "web"}
    assert current.spec.selector.match_labels == {"app": "web"}


def test_audit_payload_redacts_sensitive_fields():
    payload = _sanitize_payload({"image": "app:tag", "nested": {"token": "secret", "password_hash": "private"}})
    assert payload == {"image": "app:tag", "nested": {"token": "[REDACTED]", "password_hash": "[REDACTED]"}}


def test_audit_lifecycle_and_filters(db_session):
    audit = start_audit(db_session, action="CREATE", resource_name="web", namespace="kubepilot", operator="local-dev", request_data={"image": "nginx"})
    assert audit.status == "PENDING"
    finish_audit(db_session, audit, status="SUCCESS")

    result = list_audits(db_session, resource_type="deployment", resource_name="web", operation="CREATE", status="SUCCESS")
    assert result.total == 1
    assert result.items[0].namespace == "kubepilot"
    assert result.items[0].request_payload == {"image": "nginx"}
    assert result.items[0].finished_at is not None


def test_create_api_audits_success(client, db_session, monkeypatch):
    api = Mock()
    api.create_namespaced_deployment.return_value = _deployment()
    monkeypatch.setattr("app.services.deployments.get_kubernetes_apps_api", lambda: api)

    response = client.post("/api/v1/deployments", headers={"Idempotency-Key": "create-web-1"}, json={"name": "web", "namespace": "kubepilot", "container_name": "web", "image": "nginx:1", "replicas": 2})

    assert response.status_code == 201
    assert response.json()["data"]["metadata"]["name"] == "web"
    assert "spec" in response.json()["data"]
    audit = db_session.query(OperationAudit).one()
    assert (audit.action, audit.status, audit.operator) == ("CREATE", "SUCCESS", "operator-a")
    assert audit.request_data["image"] == "nginx:1"


def test_create_rejects_foreign_namespace_before_audit(client, db_session):
    response = client.post("/api/v1/deployments", headers={"Idempotency-Key": "create-web-other"}, json={"name": "web", "namespace": "other", "container_name": "web", "image": "nginx:1"})
    assert response.status_code == 403
    assert db_session.query(OperationAudit).count() == 0


def test_failed_write_is_audited_and_response_is_sanitized(client, db_session, monkeypatch):
    from app.integrations.kubernetes.client import KubernetesRequestError

    api = Mock()
    api.create_namespaced_deployment.side_effect = KubernetesRequestError(503)
    monkeypatch.setattr("app.services.deployments.get_kubernetes_apps_api", lambda: api)

    response = client.post("/api/v1/deployments", headers={"Idempotency-Key": "create-web-fail"}, json={"name": "web", "namespace": "kubepilot", "container_name": "web", "image": "nginx:1"})

    assert response.status_code == 503
    assert "secret" not in response.text
    assert response.json()["error"]["code"] == "http_error"
    audit = db_session.query(OperationAudit).one()
    assert audit.status == "FAILED"
    assert audit.error_type == "KubernetesError"
    assert audit.error_message == "Kubernetes operation failed"


def test_audit_list_api_has_exact_filters_and_pagination_shape(client, db_session):
    for index in range(3):
        db_session.add(OperationAudit(
            action="CREATE", resource_type="deployment", resource_name=f"web-{index}", namespace="kubepilot",
            operator="local-dev", status="SUCCESS", request_data={"index": index},
            created_at=datetime(2026, 1, index + 1), finished_at=datetime(2026, 1, index + 2),
            updated_at=datetime(2026, 1, index + 2),
        ))
    db_session.commit()

    response = client.get("/api/v1/audits?resource_type=deployment&operation=CREATE&status=SUCCESS&page=2&page_size=1&start_time=2026-01-01T00:00:00&end_time=2026-01-04T00:00:00")

    assert response.status_code == 200
    result = response.json()["data"]
    assert result["total"] == 3
    assert (result["page"], result["page_size"], len(result["items"])) == (2, 1, 1)
    audit = result["items"][0]
    assert set(audit) == {"id", "resource_type", "resource_name", "namespace", "operator", "status", "request_payload", "operation", "error_type", "error_message", "created_at", "finished_at"}
    detail = client.get(f"/api/v1/audits/{audit['id']}")
    assert detail.status_code == 200
    assert detail.json()["data"]["namespace"] == "kubepilot"
