from datetime import datetime
from types import SimpleNamespace
from unittest.mock import Mock

import pytest
from fastapi.testclient import TestClient
from kubernetes import client as kube_client
from sqlalchemy import create_engine
from sqlalchemy.orm import Session
from sqlalchemy.pool import StaticPool

from app.db.models import OperationAudit
from app.db.session import Base, get_db
from app.integrations.kubernetes.client import KubernetesRequestError, get_kubernetes_api
from app.main import app
from app.schemas.deployment import (
    DeploymentCreate,
    DeploymentUpdate,
    NodeSelectorRequirement,
    Scheduling,
    Toleration,
)
from app.services.deployments import _deployment_body, update_deployment
from app.services.scheduling import scheduling_from_pod_spec, scheduling_patch, scheduling_to_pod_spec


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
    async def create_redis():
        class FakeRedis:
            async def aclose(self):
                pass
        return FakeRedis()

    monkeypatch.setattr("app.main.create_redis", create_redis)
    monkeypatch.setattr("app.api.v1.deployments.get_settings", lambda: SimpleNamespace(dev_operator="operator-a", workload_namespace="kubepilot"))
    app.dependency_overrides[get_db] = lambda: db_session
    with TestClient(app) as test_client:
        yield test_client
    app.dependency_overrides.clear()


def _base_deployment():
    container = SimpleNamespace(name="web", image="nginx:1", ports=[], resources=SimpleNamespace(requests={"cpu": "100m"}, limits={"cpu": "500m"}))
    pod_spec = SimpleNamespace(containers=[container], node_selector={"disk": "ssd"}, affinity=None, tolerations=[])
    template = SimpleNamespace(metadata=SimpleNamespace(labels={"app": "web"}), spec=pod_spec)
    return SimpleNamespace(
        metadata=SimpleNamespace(name="web", namespace="kubepilot", uid="uid", creation_timestamp=datetime(2026, 1, 1), labels={"app": "web"}, resource_version="42"),
        spec=SimpleNamespace(replicas=3, selector=SimpleNamespace(match_labels={"app": "web"}), template=template),
        status=SimpleNamespace(replicas=3, ready_replicas=2, available_replicas=2, updated_replicas=3, conditions=[]),
    )


def _requirement(operator, values=None):
    return {"key": "topology.kubernetes.io/zone", "operator": operator, "values": values or []}


def test_selector_requirement_operators_and_cardinality():
    for operator, values in (("In", ["east"]), ("NotIn", ["west"]), ("Exists", []), ("DoesNotExist", []), ("Gt", ["2"]), ("Lt", ["9"])):
        assert NodeSelectorRequirement.model_validate(_requirement(operator, values)).operator == operator
    invalid = (("In", []), ("NotIn", []), ("Exists", ["yes"]), ("DoesNotExist", ["no"]), ("Gt", []), ("Lt", ["a"]), ("Gt", ["1", "2"]), ("Equals", ["x"]))
    for operator, values in invalid:
        with pytest.raises(ValueError):
            NodeSelectorRequirement.model_validate(_requirement(operator, values))
    with pytest.raises(ValueError):
        NodeSelectorRequirement(key="bad key", operator="Exists")
    with pytest.raises(ValueError):
        NodeSelectorRequirement(key="a" * 64, operator="Exists")
    with pytest.raises(ValueError):
        NodeSelectorRequirement(key="example." + "a" * 64 + "/key", operator="Exists")
    with pytest.raises(ValueError):
        NodeSelectorRequirement(key="valid", operator="In", values=["x" * 64])


def test_scheduling_validates_terms_weights_selectors_and_tolerations():
    with pytest.raises(ValueError):
        Scheduling(node_selector={"bad key": "value"})
    with pytest.raises(ValueError):
        Scheduling(node_affinity={"required": [{"match_expressions": [], "match_fields": []}]})
    with pytest.raises(ValueError):
        Scheduling(node_affinity={"required": [{"match_fields": [_requirement("Exists")]}]})
    with pytest.raises(ValueError):
        Scheduling(node_affinity={"required": [{"match_fields": [_requirement("Gt", ["1"])]}]})
    for weight in (0, 101):
        with pytest.raises(ValueError):
            Scheduling(node_affinity={"preferred": [{"weight": weight, "preference": {"match_expressions": [_requirement("Exists")]}}]})
    for payload in (
        {"operator": "Invalid"},
        {"operator": "Exists", "value": "x"},
        {"operator": "Equal", "key": "", "effect": "NoSchedule"},
        {"operator": "Equal", "toleration_seconds": 1, "effect": "NoSchedule"},
        {"operator": "Equal", "toleration_seconds": -1, "effect": "NoExecute"},
        {"operator": "Exists", "effect": "BadEffect"},
    ):
        with pytest.raises(ValueError):
            Toleration.model_validate(payload)
    assert Toleration(operator="Exists", effect="NoExecute", toleration_seconds=0).toleration_seconds == 0
    assert Toleration(key="dedicated", value="gpu", effect="").effect == ""


def test_converts_all_scheduling_resources_to_kubernetes_objects_and_back():
    value = Scheduling(
        node_selector={"disk": "ssd"},
        node_affinity={
            "required": [{"match_expressions": [_requirement("In", ["east", "west"])], "match_fields": [{"key": "metadata.name", "operator": "DoesNotExist", "values": []}]}],
            "preferred": [{"weight": 70, "preference": {"match_expressions": [_requirement("Gt", ["3"]) ]}}],
        },
        tolerations=[{"key": "dedicated", "operator": "Equal", "value": "gpu", "effect": "NoExecute", "toleration_seconds": 30}, {"operator": "Exists", "effect": "NoSchedule"}],
    )
    converted = scheduling_to_pod_spec(value)
    assert converted["node_selector"] == {"disk": "ssd"}
    assert isinstance(converted["affinity"], kube_client.V1Affinity)
    node_affinity = converted["affinity"].node_affinity
    assert isinstance(node_affinity, kube_client.V1NodeAffinity)
    term = node_affinity.required_during_scheduling_ignored_during_execution.node_selector_terms[0]
    assert isinstance(term, kube_client.V1NodeSelectorTerm)
    assert [item.operator for item in term.match_expressions] == ["In"]
    assert [item.operator for item in term.match_fields] == ["DoesNotExist"]
    preferred = node_affinity.preferred_during_scheduling_ignored_during_execution[0]
    assert isinstance(preferred, kube_client.V1PreferredSchedulingTerm)
    assert preferred.weight == 70
    assert [item.operator for item in preferred.preference.match_expressions] == ["Gt"]
    assert all(isinstance(item, kube_client.V1Toleration) for item in converted["tolerations"])
    restored = scheduling_from_pod_spec(SimpleNamespace(**converted))
    assert restored == value


def test_create_has_empty_scheduling_defaults_and_uses_native_pod_state():
    create = DeploymentCreate(name="web", namespace="kubepilot", container_name="web", image="nginx:1")
    assert create.scheduling == Scheduling()
    body = _deployment_body(create)
    assert body.spec.template.spec.node_selector is None
    assert body.spec.template.spec.affinity is None
    assert body.spec.template.spec.tolerations is None
    create = create.model_copy(update={"scheduling": Scheduling(node_selector={"disk": "ssd"})})
    assert _deployment_body(create).spec.template.spec.node_selector == {"disk": "ssd"}


def test_patch_preserves_unset_fields_and_uses_resource_version_precondition():
    api = Mock()
    api.read_namespaced_deployment.return_value = _base_deployment()
    api.patch_namespaced_deployment.return_value = _base_deployment()
    update_deployment("web", "kubepilot", DeploymentUpdate(resource_version="42", image="nginx:2"), api)
    patch = api.patch_namespaced_deployment.call_args.kwargs["body"]
    assert patch == {
        "metadata": {"resourceVersion": "42"},
        "spec": {"template": {"spec": {"containers": [{"name": "web", "image": "nginx:2"}]}}},
    }
    assert "replicas" not in patch["spec"]
    assert "resources" not in patch["spec"]["template"]["spec"]["containers"][0]


def test_explicit_empty_scheduling_clears_only_the_explicit_field():
    api = Mock()
    api.read_namespaced_deployment.return_value = _base_deployment()
    api.patch_namespaced_deployment.return_value = _base_deployment()
    changes = DeploymentUpdate(resource_version="42", scheduling={"node_selector": {}})
    update_deployment("web", "kubepilot", changes, api)
    patch = api.patch_namespaced_deployment.call_args.kwargs["body"]
    assert patch["metadata"] == {"resourceVersion": "42"}
    assert patch["spec"]["template"]["spec"] == {"nodeSelector": None}

    explicit_empty_list = scheduling_patch(Scheduling(tolerations=[]))
    assert explicit_empty_list == {"tolerations": [{"$patch": "replace"}]}
    assert scheduling_patch(Scheduling(node_affinity={"preferred": []})) == {
        "affinity": {"nodeAffinity": {"preferredDuringSchedulingIgnoredDuringExecution": []}}
    }


def test_unset_scheduling_is_not_in_patch():
    assert "scheduling" not in DeploymentUpdate(resource_version="42", image="nginx:2").model_fields_set
    assert scheduling_patch(Scheduling()) == {}
    assert "scheduling" in DeploymentUpdate(resource_version="42", scheduling={}).model_fields_set


def test_deployment_patch_api_audits_scheduling_success_and_failure(client, db_session, monkeypatch):
    api = Mock()
    api.read_namespaced_deployment.return_value = _base_deployment()
    api.patch_namespaced_deployment.return_value = _base_deployment()
    monkeypatch.setattr("app.services.deployments.get_kubernetes_apps_api", lambda: api)
    response = client.patch("/api/v1/deployments/kubepilot/web", headers={"Idempotency-Key": "schedule-clear"}, json={"resource_version": "42", "scheduling": {"tolerations": []}})
    assert response.status_code == 200
    assert db_session.query(OperationAudit).one().request_data == {"resource_version": "42", "scheduling": {"tolerations": []}}
    patch = api.patch_namespaced_deployment.call_args.kwargs["body"]
    assert patch["spec"]["template"]["spec"]["tolerations"] == [{"$patch": "replace"}]

    db_session.query(OperationAudit).delete()
    db_session.commit()
    api.patch_namespaced_deployment.side_effect = KubernetesRequestError(404)
    response = client.patch("/api/v1/deployments/kubepilot/web", headers={"Idempotency-Key": "schedule-fail"}, json={"resource_version": "42", "scheduling": {"node_selector": {"disk": "ssd"}}})
    assert response.status_code == 404
    audit = db_session.query(OperationAudit).one()
    assert audit.status == "FAILED"
    assert audit.error_type == "NotFound"


def test_node_taints_api_returns_read_only_taints_and_preserves_404(client):
    api = Mock()
    api.read_node.return_value = SimpleNamespace(
        metadata=SimpleNamespace(name="worker-1"),
        spec=SimpleNamespace(taints=[SimpleNamespace(key="dedicated", value="gpu", effect="NoSchedule", time_added="2026-01-01T00:00:00Z")]),
    )
    app.dependency_overrides[get_kubernetes_api] = lambda: api
    response = client.get("/api/v1/nodes/worker-1/taints")
    assert response.status_code == 200
    assert response.json()["data"] == {"name": "worker-1", "taints": [{"key": "dedicated", "value": "gpu", "effect": "NoSchedule", "time_added": "2026-01-01T00:00:00Z"}]}
    api.read_node.assert_called_once_with(name="worker-1")

    api.read_node.side_effect = KubernetesRequestError(404)
    missing = client.get("/api/v1/nodes/missing/taints")
    assert missing.status_code == 404
    assert missing.json()["error"]["code"] == "kubernetes_error"
    assert app.openapi()["paths"]["/api/v1/nodes/{name}/taints"].keys() == {"get"}
