from datetime import datetime, timezone
from typing import Any

from app.integrations.kubernetes.client import call_kubernetes_api, get_kubernetes_api, get_kubernetes_apps_api
from app.schemas.deployment import _quantity_value as parse_quantity
from app.schemas.workload_tracking import (
    Diagnosis,
    ScheduledCondition,
    TrackedContainer,
    TrackedNode,
    TrackedPod,
    TrackedReplicaSet,
    TrackingEvent,
    WorkloadTracking,
)
from app.services.scheduling import scheduling_from_pod_spec


def _controller_owner_uid(resource: Any) -> str | None:
    owners = getattr(getattr(resource, "metadata", None), "owner_references", None) or []
    owner = next((item for item in owners if getattr(item, "controller", False)), None)
    return getattr(owner, "uid", None) if owner else None


def _label_selector(selector: Any) -> str | None:
    parts = [f"{key}={value}" for key, value in (getattr(selector, "match_labels", None) or {}).items()]
    for item in getattr(selector, "match_expressions", None) or []:
        key = item.key
        values = item.values or []
        if item.operator == "In":
            parts.append(f"{key} in ({','.join(values)})")
        elif item.operator == "NotIn":
            parts.append(f"{key} notin ({','.join(values)})")
        elif item.operator == "Exists":
            parts.append(key)
        elif item.operator == "DoesNotExist":
            parts.append(f"!{key}")
    return ",".join(parts) or None


def _event_time(event: Any) -> tuple[datetime | None, datetime | None]:
    series = getattr(event, "series", None)
    last = (
        getattr(series, "last_observed_time", None)
        or getattr(event, "event_time", None)
        or getattr(event, "last_timestamp", None)
        or getattr(event, "deprecated_last_timestamp", None)
    )
    first = (
        getattr(event, "first_timestamp", None)
        or getattr(event, "deprecated_first_timestamp", None)
        or getattr(event, "event_time", None)
        or last
    )
    return first, last


def _serialize_event(event: Any) -> TrackingEvent:
    first, last = _event_time(event)
    source = getattr(event, "reporting_controller", None) or getattr(event, "source", None)
    if not isinstance(source, str):
        source = getattr(source, "component", None)
    return TrackingEvent(
        uid=getattr(getattr(event, "metadata", None), "uid", None),
        type=getattr(event, "type", None),
        reason=getattr(event, "reason", None),
        message=getattr(event, "message", None),
        first_timestamp=first,
        last_timestamp=last,
        count=getattr(getattr(event, "series", None), "count", None) or getattr(event, "count", None) or getattr(event, "deprecated_count", None) or 1,
        source=source,
    )


def _resource_quantities(pod: Any) -> dict[str, Any]:
    totals: dict[str, Any] = {}
    for container in getattr(getattr(pod, "spec", None), "containers", None) or []:
        requests = getattr(getattr(container, "resources", None), "requests", None) or {}
        for name, quantity in requests.items():
            if name not in {"cpu", "memory"}:
                continue
            try:
                amount = parse_quantity(str(quantity), name)
            except ValueError:
                continue
            totals[name] = totals.get(name, 0) + amount
    return totals


def _node_details(node: Any) -> TrackedNode:
    conditions = getattr(getattr(node, "status", None), "conditions", None) or []
    ready = any(item.type == "Ready" and item.status == "True" for item in conditions)
    spec = getattr(node, "spec", None)
    return TrackedNode(
        name=node.metadata.name,
        ready=ready,
        schedulable=not bool(getattr(spec, "unschedulable", False)),
        allocatable={key: str(value) for key, value in (getattr(getattr(node, "status", None), "allocatable", None) or {}).items()},
        taints=[{"key": item.key, "value": getattr(item, "value", None), "effect": item.effect} for item in (getattr(spec, "taints", None) or [])],
    )


def _tolerates(taint: dict[str, str | None], tolerations: list[Any]) -> bool:
    for toleration in tolerations:
        key = getattr(toleration, "key", None) or ""
        effect = getattr(toleration, "effect", None) or ""
        operator = getattr(toleration, "operator", None) or "Equal"
        value = getattr(toleration, "value", None) or ""
        if effect and effect != taint["effect"]:
            continue
        if operator == "Exists" and (not key or key == taint["key"]):
            return True
        if operator == "Equal" and key == taint["key"] and value == (taint["value"] or ""):
            return True
    return False


def _selector_term_matches(term: Any, labels: dict[str, str], node_name: str) -> bool:
    requirements = [*(getattr(term, "match_expressions", None) or []), *(getattr(term, "match_fields", None) or [])]
    if not requirements:
        return False
    for requirement in requirements:
        key = requirement.key
        actual = node_name if key == "metadata.name" else labels.get(key)
        values = requirement.values or []
        operator = requirement.operator
        if operator == "In" and (actual is None or actual not in values):
            return False
        if operator == "NotIn" and actual in values:
            return False
        if operator == "Exists" and actual is None:
            return False
        if operator == "DoesNotExist" and actual is not None:
            return False
        if operator in {"Gt", "Lt"}:
            try:
                left, right = int(actual), int(values[0])
            except (TypeError, ValueError, IndexError):
                return False
            if operator == "Gt" and left <= right or operator == "Lt" and left >= right:
                return False
    return True


def _required_affinity_matches(pod: Any, node: Any) -> bool:
    affinity = getattr(getattr(pod, "spec", None), "affinity", None)
    node_affinity = getattr(affinity, "node_affinity", None)
    required = getattr(node_affinity, "required_during_scheduling_ignored_during_execution", None)
    terms = getattr(required, "node_selector_terms", None) or []
    if not terms:
        return True
    labels = getattr(node.metadata, "labels", None) or {}
    return any(_selector_term_matches(term, labels, node.metadata.name) for term in terms)


def _node_fits(pod: Any, node: Any) -> bool:
    conditions = getattr(getattr(node, "status", None), "conditions", None) or []
    if not any(item.type == "Ready" and item.status == "True" for item in conditions):
        return False
    if getattr(getattr(node, "spec", None), "unschedulable", False):
        return False
    labels = getattr(node.metadata, "labels", None) or {}
    selector = getattr(getattr(pod, "spec", None), "node_selector", None) or {}
    if any(labels.get(key) != value for key, value in selector.items()):
        return False
    if not _required_affinity_matches(pod, node):
        return False
    tolerations = getattr(getattr(pod, "spec", None), "tolerations", None) or []
    return not any(
        item.effect in {"NoSchedule", "NoExecute"}
        and not _tolerates({"key": item.key, "value": getattr(item, "value", None), "effect": item.effect}, tolerations)
        for item in (getattr(getattr(node, "spec", None), "taints", None) or [])
    )


def _pod_request_exceeds_node(pod: Any, node: Any) -> list[str]:
    requests = _resource_quantities(pod)
    allocatable = getattr(getattr(node, "status", None), "allocatable", None) or {}
    exceeded = []
    for resource, requested in requests.items():
        try:
            available = parse_quantity(str(allocatable[resource]), resource)
        except (ValueError, KeyError):
            continue
        if requested > available:
            exceeded.append(f"{node.metadata.name}: {resource} request={requested} > allocatable={allocatable[resource]}")
    return exceeded


def _diagnose(pod: Any, events: list[TrackingEvent], node: Any | None, nodes: list[Any]) -> list[Diagnosis]:
    diagnoses: list[Diagnosis] = []
    phase = getattr(getattr(pod, "status", None), "phase", None) or "Unknown"
    conditions = getattr(getattr(pod, "status", None), "conditions", None) or []
    scheduled = next((item for item in conditions if item.type == "PodScheduled"), None)
    failed_events = [event for event in events if event.reason == "FailedScheduling"]
    if failed_events:
        diagnoses.append(Diagnosis(
            code="failed_scheduling",
            severity="error",
            title="调度失败",
            message="Kubernetes Scheduler 报告 Pod 无法调度。",
            evidence=[event.message or event.reason or "FailedScheduling" for event in failed_events],
        ))
    elif scheduled and scheduled.status == "False":
        diagnoses.append(Diagnosis(
            code="unscheduled",
            severity="warning",
            title="Pod 尚未调度",
            message=scheduled.message or "PodScheduled Condition 为 False；未发现 FailedScheduling Event。",
            evidence=[f"PodScheduled={scheduled.status}", scheduled.reason or "无 Condition reason"],
        ))
    elif phase == "Pending" and not scheduled:
        diagnoses.append(Diagnosis(
            code="pending_not_proven_unschedulable",
            severity="info",
            title="Pod 处于 Pending",
            message="Pending 本身不代表调度失败；当前没有可确认失败的 PodScheduled Condition 或 FailedScheduling Event。",
            evidence=["status.phase=Pending"],
        ))

    if scheduled and scheduled.status == "False" and node is None and nodes:
        compatible = [candidate for candidate in nodes if _node_fits(pod, candidate)]
        if not compatible:
            diagnoses.append(Diagnosis(
                code="no_node_matches_scheduling_constraints",
                severity="warning",
                title="当前没有节点满足静态调度条件",
                message="按当前 Node Labels、Required Node Affinity 和 NoSchedule/NoExecute Taints 检查，没有候选节点满足这些条件；这是快照分析，Scheduler Event 才是调度失败的直接证据。",
                evidence=[f"检查节点数：{len(nodes)}", "包含 Node Selector、Required Node Affinity 与污点容忍"] + [f"{taint.key}={getattr(taint, 'value', None) or ''}:{taint.effect}" for candidate in nodes for taint in (getattr(getattr(candidate, "spec", None), "taints", None) or []) if taint.effect in {"NoSchedule", "NoExecute"}],
            ))
        else:
            exceeded = [item for candidate in compatible for item in _pod_request_exceeds_node(pod, candidate)]
            if exceeded:
                diagnoses.append(Diagnosis(
                    code="pod_request_exceeds_node_allocatable",
                    severity="warning",
                    title="Pod 单体资源请求超过候选节点可分配量",
                    message="当前 request 与 Node Allocatable 对比显示该 Pod 单独也无法放入这些候选节点；并未计算已分配 Pod 的 requests，因此不代表完整的 Scheduler 资源结论。",
                    evidence=exceeded,
                ))
    elif scheduled and scheduled.status == "False" and node is None:
        scheduling = scheduling_from_pod_spec(getattr(pod, "spec", None))
        if scheduling.node_selector or scheduling.node_affinity or scheduling.tolerations:
            diagnoses.append(Diagnosis(
                code="scheduling_constraints_present",
                severity="info",
                title="Pod 配置了调度约束",
                message="Node Selector、Node Affinity 或 Tolerations 可能影响候选节点；需结合 Scheduler Event 原文确认。",
                evidence=["读取到 PodSpec 调度约束"],
            ))

    if node is not None:
        details = _node_details(node)
        if not details.ready:
            diagnoses.append(Diagnosis(code="assigned_node_not_ready", severity="warning", title="目标节点未就绪", message=f"Pod 当前绑定的 Node {details.name} 未报告 Ready=True。", evidence=["Node Ready Condition 未为 True"]))
        if not details.schedulable:
            diagnoses.append(Diagnosis(code="assigned_node_unschedulable", severity="warning", title="目标节点不可调度", message=f"Node {details.name} 标记为 unschedulable。", evidence=["spec.unschedulable=true"]))
        tolerations = getattr(getattr(pod, "spec", None), "tolerations", None) or []
        untolerated = [taint for taint in details.taints if taint["effect"] in {"NoSchedule", "NoExecute"} and not _tolerates(taint, tolerations)]
        if untolerated:
            diagnoses.append(Diagnosis(code="node_taint_without_toleration", severity="warning", title="节点污点未被容忍", message="当前 Node 有未匹配的 NoSchedule/NoExecute 污点；对已绑定 Pod 仅作为状态提示，不代表本次调度的历史原因。", evidence=[f"{item['key']}={item['value'] or ''}:{item['effect']}" for item in untolerated]))
        requests = _resource_quantities(pod)
        exhausted = []
        for resource, requested in requests.items():
            try:
                available = parse_quantity(details.allocatable[resource], resource) if resource in details.allocatable else None
            except ValueError:
                available = None
            if available is not None and requested >= available:
                exhausted.append(f"{resource} request={requested:g}，allocatable={details.allocatable[resource]}")
        if exhausted:
            diagnoses.append(Diagnosis(code="request_at_or_above_allocatable", severity="warning", title="资源请求达到或超过节点可分配量", message="该比较仅使用 Pod 单体 request 与 Node Allocatable，不包含已分配 Pod 的 requests，因此不能据此判定集群资源不足。", evidence=exhausted))
    return diagnoses


def _tracked_pod(pod: Any, replica_set: Any, events: list[Any], node: Any | None, nodes: list[Any]) -> TrackedPod:
    statuses = {item.name: item for item in (getattr(getattr(pod, "status", None), "container_statuses", None) or [])}
    containers = []
    for container in getattr(getattr(pod, "spec", None), "containers", None) or []:
        status = statuses.get(container.name)
        state = getattr(status, "state", None) if status else None
        state_name = next((name for name in ("waiting", "running", "terminated") if getattr(state, name, None) is not None), None)
        waiting = getattr(state, "waiting", None) if state else None
        containers.append(TrackedContainer(
            name=container.name,
            image=getattr(container, "image", None),
            state=state_name,
            restart_count=getattr(status, "restart_count", 0) if status else 0,
            ready=getattr(status, "ready", False) if status else False,
            waiting_reason=getattr(waiting, "reason", None),
            waiting_message=getattr(waiting, "message", None),
        ))
    conditions = getattr(getattr(pod, "status", None), "conditions", None) or []
    scheduled = next((item for item in conditions if item.type == "PodScheduled"), None)
    condition = ScheduledCondition(status=scheduled.status, reason=scheduled.reason, message=scheduled.message, last_transition_time=scheduled.last_transition_time) if scheduled else None
    serialized_events = sorted(
        (_serialize_event(event) for event in events),
        key=lambda item: item.last_timestamp.timestamp() if item.last_timestamp else 0,
        reverse=True,
    )
    tracked = TrackedPod(
        name=pod.metadata.name,
        namespace=pod.metadata.namespace,
        uid=pod.metadata.uid,
        replica_set_name=replica_set.metadata.name,
        phase=getattr(getattr(pod, "status", None), "phase", None) or "Unknown",
        scheduled_condition=condition,
        node_name=getattr(pod.spec, "node_name", None),
        created_at=getattr(pod.metadata, "creation_timestamp", None),
        start_time=getattr(getattr(pod, "status", None), "start_time", None),
        deletion_timestamp=getattr(pod.metadata, "deletion_timestamp", None),
        containers=containers,
        node=_node_details(node) if node else None,
        events=serialized_events[:100],
    )
    tracked.diagnoses = _diagnose(pod, serialized_events, node, nodes)
    return tracked


def get_workload_tracking(namespace: str, name: str, apps_api=None, core_api=None) -> WorkloadTracking:
    apps_api = apps_api if apps_api is not None else get_kubernetes_apps_api()
    core_api = core_api if core_api is not None else get_kubernetes_api()
    deployment = call_kubernetes_api(apps_api.read_namespaced_deployment, name=name, namespace=namespace)
    deployment_uid = getattr(deployment.metadata, "uid", None)
    replica_sets_result = call_kubernetes_api(apps_api.list_namespaced_replica_set, namespace=namespace)
    replica_sets = [item for item in replica_sets_result.items if deployment_uid and _controller_owner_uid(item) == deployment_uid]
    replica_sets_by_uid = {item.metadata.uid: item for item in replica_sets if getattr(item.metadata, "uid", None)}
    pods_by_rs: dict[str, list[Any]] = {uid: [] for uid in replica_sets_by_uid}
    seen_pod_uids: set[str] = set()
    for replica_set in replica_sets:
        rs_uid = getattr(replica_set.metadata, "uid", None)
        if not rs_uid or rs_uid not in pods_by_rs:
            continue
        selector = _label_selector(getattr(getattr(replica_set, "spec", None), "selector", None))
        if not selector:
            continue
        result = call_kubernetes_api(
            core_api.list_namespaced_pod,
            namespace=namespace,
            label_selector=selector,
        )
        for pod in result.items:
            pod_uid = getattr(pod.metadata, "uid", None)
            if _controller_owner_uid(pod) == rs_uid and pod_uid and pod_uid not in seen_pod_uids:
                pods_by_rs[rs_uid].append(pod)
                seen_pod_uids.add(pod_uid)

    unscheduled = any(
        getattr(getattr(pod, "spec", None), "node_name", None) is None
        and any(condition.type == "PodScheduled" and condition.status == "False" for condition in (getattr(getattr(pod, "status", None), "conditions", None) or []))
        for pods in pods_by_rs.values() for pod in pods
    )
    nodes = call_kubernetes_api(core_api.list_node).items if unscheduled else []
    node_cache: dict[str, Any] = {}
    tracked_sets: list[TrackedReplicaSet] = []
    for replica_set in replica_sets:
        rs_uid = getattr(replica_set.metadata, "uid", None)
        owned_pods = pods_by_rs.get(rs_uid, [])
        tracked_pods = []
        for pod in owned_pods:
            event_result = call_kubernetes_api(core_api.list_namespaced_event, namespace=namespace, field_selector=f"involvedObject.uid={pod.metadata.uid}", limit=200)
            events = [event for event in event_result.items if getattr(getattr(event, "involved_object", None), "uid", None) == pod.metadata.uid]
            node = None
            node_name = getattr(getattr(pod, "spec", None), "node_name", None)
            if node_name:
                if node_name not in node_cache:
                    node_cache[node_name] = call_kubernetes_api(core_api.read_node, name=node_name)
                node = node_cache[node_name]
            tracked_pods.append(_tracked_pod(pod, replica_set, events, node, nodes))
        status = getattr(replica_set, "status", None)
        tracked_sets.append(TrackedReplicaSet(
            name=replica_set.metadata.name,
            uid=replica_set.metadata.uid,
            created_at=getattr(replica_set.metadata, "creation_timestamp", None),
            deletion_timestamp=getattr(replica_set.metadata, "deletion_timestamp", None),
            desired_replicas=getattr(getattr(replica_set, "spec", None), "replicas", None) or 0,
            current_replicas=getattr(status, "replicas", None) or 0,
            ready_replicas=getattr(status, "ready_replicas", None) or 0,
            available_replicas=getattr(status, "available_replicas", None) or 0,
            pods=tracked_pods,
        ))
    tracked_sets.sort(key=lambda item: item.created_at or datetime.min.replace(tzinfo=timezone.utc), reverse=True)
    status = getattr(deployment, "status", None)
    return WorkloadTracking(
        name=name,
        namespace=namespace,
        uid=deployment_uid,
        observed_at=datetime.now(timezone.utc),
        desired_replicas=getattr(getattr(deployment, "spec", None), "replicas", None) or 0,
        current_replicas=getattr(status, "replicas", None) or 0,
        ready_replicas=getattr(status, "ready_replicas", None) or 0,
        available_replicas=getattr(status, "available_replicas", None) or 0,
        replica_sets=tracked_sets,
    )
