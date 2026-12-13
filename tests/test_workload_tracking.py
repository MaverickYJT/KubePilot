from datetime import datetime, timezone
from types import SimpleNamespace
from unittest.mock import Mock

from app.services.workload_tracking import _serialize_event, get_workload_tracking


def _owner(uid: str):
    return SimpleNamespace(uid=uid, controller=True)


def _pod(name: str, uid: str, owner_uid: str, *, phase="Pending", node_name=None, events=None):
    return SimpleNamespace(
        metadata=SimpleNamespace(
            name=name,
            namespace="kubepilot",
            uid=uid,
            owner_references=[_owner(owner_uid)],
            creation_timestamp=datetime(2026, 12, 1, tzinfo=timezone.utc),
            deletion_timestamp=None,
        ),
        spec=SimpleNamespace(
            node_name=node_name,
            node_selector={},
            affinity=None,
            tolerations=[],
            containers=[SimpleNamespace(name="app", image="example:v1", resources=SimpleNamespace(requests={"cpu": "100m"}))],
        ),
        status=SimpleNamespace(
            phase=phase,
            start_time=None,
            conditions=[SimpleNamespace(type="PodScheduled", status="False", reason="Unschedulable", message="0/1 nodes available", last_transition_time=None)],
            container_statuses=[SimpleNamespace(name="app", state=SimpleNamespace(waiting=SimpleNamespace(reason="ContainerCreating", message="waiting")), restart_count=2, ready=False)],
        ),
    )


def test_event_time_compatibility_and_missing_fields_are_stable():
    now = datetime(2026, 12, 1, tzinfo=timezone.utc)
    event = SimpleNamespace(
        metadata=SimpleNamespace(uid="event-new"),
        event_time=now,
        first_timestamp=None,
        last_timestamp=None,
        deprecated_first_timestamp=None,
        deprecated_last_timestamp=None,
        deprecated_count=2,
        series=SimpleNamespace(last_observed_time=datetime(2026, 12, 2, tzinfo=timezone.utc), count=4),
        source=None,
        reporting_controller="kube-scheduler",
    )
    converted = _serialize_event(event)
    assert converted.first_timestamp == now
    assert converted.last_timestamp == datetime(2026, 12, 2, tzinfo=timezone.utc)
    assert converted.count == 4
    assert converted.source == "kube-scheduler"

    sparse = _serialize_event(SimpleNamespace(metadata=SimpleNamespace(), series=None, source=None))
    assert sparse.uid is None
    assert sparse.reason is None
    assert sparse.first_timestamp is None
    assert sparse.last_timestamp is None
    assert sparse.count == 1


def test_tracking_uses_owner_uid_for_rollout_and_pod_event_association():
    apps_api = Mock()
    core_api = Mock()
    deployment = SimpleNamespace(
        metadata=SimpleNamespace(uid="deployment-uid"),
        spec=SimpleNamespace(replicas=2, selector=SimpleNamespace(match_labels={"app": "web"}, match_expressions=[])),
        status=SimpleNamespace(replicas=2, ready_replicas=1, available_replicas=1),
    )
    rs_new = SimpleNamespace(
        metadata=SimpleNamespace(name="web-new", uid="rs-new", owner_references=[_owner("deployment-uid")], creation_timestamp=datetime(2026, 12, 2, tzinfo=timezone.utc), deletion_timestamp=None),
        spec=SimpleNamespace(replicas=1, selector=SimpleNamespace(match_labels={"app": "web"}, match_expressions=[])),
        status=SimpleNamespace(replicas=1, ready_replicas=0, available_replicas=0),
    )
    rs_old = SimpleNamespace(
        metadata=SimpleNamespace(name="web-old", uid="rs-old", owner_references=[_owner("deployment-uid")], creation_timestamp=datetime(2026, 12, 1, tzinfo=timezone.utc), deletion_timestamp=None),
        spec=SimpleNamespace(replicas=1, selector=SimpleNamespace(match_labels={"app": "web"}, match_expressions=[])),
        status=SimpleNamespace(replicas=1, ready_replicas=1, available_replicas=1),
    )
    unrelated_rs = SimpleNamespace(metadata=SimpleNamespace(name="web-other", uid="rs-other", owner_references=[_owner("other-deployment")]))
    target_pod = _pod("web-new-abc", "pod-current", "rs-new")
    unrelated_pod = _pod("web-new-old", "pod-old-uid", "rs-other")
    event = SimpleNamespace(
        metadata=SimpleNamespace(uid="event-1"),
        involved_object=SimpleNamespace(uid="pod-current"),
        type="Warning",
        reason="FailedScheduling",
        message="0/1 nodes are available: insufficient cpu",
        event_time=datetime(2026, 12, 3, tzinfo=timezone.utc),
        first_timestamp=None,
        last_timestamp=None,
        count=3,
        series=None,
        source=SimpleNamespace(component="default-scheduler"),
    )
    apps_api.read_namespaced_deployment.return_value = deployment
    apps_api.list_namespaced_replica_set.return_value.items = [rs_old, unrelated_rs, rs_new]
    core_api.list_namespaced_pod.return_value.items = [target_pod, unrelated_pod]
    core_api.list_node.return_value.items = []
    core_api.list_namespaced_event.return_value.items = [event]

    result = get_workload_tracking("kubepilot", "web", apps_api=apps_api, core_api=core_api)

    assert [item.name for item in result.replica_sets] == ["web-new", "web-old"]
    assert result.desired_replicas == 2
    new_rs = result.replica_sets[0]
    assert [item.name for item in new_rs.pods] == ["web-new-abc"]
    pod = new_rs.pods[0]
    assert pod.phase == "Pending"
    assert pod.scheduled_condition.status == "False"
    assert pod.containers[0].waiting_reason == "ContainerCreating"
    assert pod.containers[0].restart_count == 2
    assert pod.events[0].uid == "event-1"
    assert pod.events[0].count == 3
    assert pod.diagnoses[0].code == "failed_scheduling"
    assert "insufficient cpu" in pod.diagnoses[0].evidence[0]
    assert core_api.list_namespaced_pod.call_count == 2
    assert all(call.kwargs == {"namespace": "kubepilot", "label_selector": "app=web"} for call in core_api.list_namespaced_pod.call_args_list)
    core_api.list_namespaced_event.assert_called_once_with(namespace="kubepilot", field_selector="involvedObject.uid=pod-current", limit=200)


def test_pending_without_scheduler_evidence_is_not_called_failed():
    apps_api = Mock()
    core_api = Mock()
    deployment = SimpleNamespace(metadata=SimpleNamespace(uid="deployment-uid"), spec=SimpleNamespace(replicas=1, selector=SimpleNamespace(match_labels={}, match_expressions=[])), status=SimpleNamespace(replicas=1, ready_replicas=0, available_replicas=0))
    replica_set = SimpleNamespace(metadata=SimpleNamespace(name="app-rs", uid="rs-uid", owner_references=[_owner("deployment-uid")]), spec=SimpleNamespace(replicas=1, selector=SimpleNamespace(match_labels={"app": "app"}, match_expressions=[])), status=SimpleNamespace(replicas=1, ready_replicas=0, available_replicas=0))
    pod = _pod("app-pod", "pod-uid", "rs-uid")
    pod.status.conditions = []
    apps_api.read_namespaced_deployment.return_value = deployment
    apps_api.list_namespaced_replica_set.return_value.items = [replica_set]
    core_api.list_namespaced_pod.return_value.items = [pod]
    core_api.list_node.return_value.items = []
    core_api.list_namespaced_event.return_value.items = []

    result = get_workload_tracking("kubepilot", "app", apps_api=apps_api, core_api=core_api)

    diagnoses = result.replica_sets[0].pods[0].diagnoses
    assert result.replica_sets[0].pods[0].phase == "Pending"
    assert [item.code for item in diagnoses] == ["pending_not_proven_unschedulable"]


def test_events_with_old_pod_uid_are_ignored():
    apps_api = Mock()
    core_api = Mock()
    deployment = SimpleNamespace(metadata=SimpleNamespace(uid="deployment-uid"), spec=SimpleNamespace(replicas=1, selector=SimpleNamespace(match_labels={}, match_expressions=[])), status=SimpleNamespace(replicas=1, ready_replicas=0, available_replicas=0))
    replica_set = SimpleNamespace(metadata=SimpleNamespace(name="app-rs", uid="rs-uid", owner_references=[_owner("deployment-uid")]), spec=SimpleNamespace(replicas=1, selector=SimpleNamespace(match_labels={"app": "app"}, match_expressions=[])), status=SimpleNamespace(replicas=1, ready_replicas=0, available_replicas=0))
    pod = _pod("app-pod", "pod-current", "rs-uid")
    old_event = SimpleNamespace(metadata=SimpleNamespace(uid="event-old"), involved_object=SimpleNamespace(uid="pod-old"), type="Warning", reason="FailedScheduling", message="old Pod", source=None)
    apps_api.read_namespaced_deployment.return_value = deployment
    apps_api.list_namespaced_replica_set.return_value.items = [replica_set]
    core_api.list_namespaced_pod.return_value.items = [pod]
    core_api.list_node.return_value.items = []
    core_api.list_namespaced_event.return_value.items = [old_event]

    result = get_workload_tracking("kubepilot", "app", apps_api=apps_api, core_api=core_api)

    tracked = result.replica_sets[0].pods[0]
    assert tracked.events == []
    assert all(item.code != "failed_scheduling" for item in tracked.diagnoses)
