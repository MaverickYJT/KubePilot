from app.integrations.kubernetes.client import (
    call_kubernetes_api,
    get_kubernetes_api,
    get_kubernetes_context,
    get_kubernetes_version,
)
from app.schemas.cluster import ClusterInfo
from app.schemas.common import Page
from app.schemas.node import NodeInfo, NodeTaintsInfo
from app.schemas.pod import ContainerInfo, PodInfo


def get_cluster_info(api=None) -> ClusterInfo:
    nodes = call_kubernetes_api((api if api is not None else get_kubernetes_api()).list_node).items
    context_name = get_kubernetes_context()
    return ClusterInfo(
        connected=True,
        current_context=context_name,
        server_version=get_kubernetes_version(),
        node_count=len(nodes),
        ready_node_count=sum(
            any(condition.type == "Ready" and condition.status == "True" for condition in (node.status.conditions or []))
            for node in nodes
        ),
    )


def get_node_taints(name: str, api=None) -> NodeTaintsInfo:
    api = api if api is not None else get_kubernetes_api()
    node = call_kubernetes_api(api.read_node, name=name)
    taints = getattr(node.spec, "taints", None) or []
    return NodeTaintsInfo(
        name=node.metadata.name,
        taints=[
            {
                "key": taint.key,
                "value": taint.value,
                "effect": taint.effect,
                "time_added": taint.time_added,
            }
            for taint in taints
        ],
    )


def list_nodes(api=None) -> list[NodeInfo]:
    nodes = call_kubernetes_api((api if api is not None else get_kubernetes_api()).list_node).items
    result = []
    for node in nodes:
        labels = node.metadata.labels or {}
        roles = sorted(label.removeprefix("node-role.kubernetes.io/") for label in labels if label.startswith("node-role.kubernetes.io/"))
        conditions = node.status.conditions or []
        ready = next((condition.status == "True" for condition in conditions if condition.type == "Ready"), False)
        status = "Ready" if ready else "NotReady"
        result.append(NodeInfo(
            name=node.metadata.name,
            status=status,
            roles=roles,
            kubelet_version=node.status.node_info.kubelet_version if node.status.node_info else None,
            cpu_capacity=str(node.status.capacity["cpu"]) if node.status.capacity and "cpu" in node.status.capacity else None,
            cpu_allocatable=str(node.status.allocatable["cpu"]) if node.status.allocatable and "cpu" in node.status.allocatable else None,
            memory_capacity=str(node.status.capacity["memory"]) if node.status.capacity and "memory" in node.status.capacity else None,
            memory_allocatable=str(node.status.allocatable["memory"]) if node.status.allocatable and "memory" in node.status.allocatable else None,
            pod_capacity=str(node.status.capacity["pods"]) if node.status.capacity and "pods" in node.status.capacity else None,
            pod_allocatable=str(node.status.allocatable["pods"]) if node.status.allocatable and "pods" in node.status.allocatable else None,
            labels={key: str(value) for key, value in labels.items()},
            capacity={key: str(value) for key, value in (node.status.capacity or {}).items()},
            allocatable={key: str(value) for key, value in (node.status.allocatable or {}).items()},
        ))
    return result


def list_pods(
    namespace: str | None = None,
    node_name: str | None = None,
    phase: str | None = None,
    limit: int = 100,
    continue_token: str | None = None,
    api=None,
) -> Page[PodInfo]:
    field_selector = f"spec.nodeName={node_name}" if node_name else None
    if phase:
        phase_selector = f"status.phase={phase}"
        field_selector = f"{field_selector},{phase_selector}" if field_selector else phase_selector
    api = api if api is not None else get_kubernetes_api()
    if namespace:
        result = call_kubernetes_api(
            api.list_namespaced_pod,
            namespace=namespace,
            field_selector=field_selector,
            limit=limit,
            _continue=continue_token,
        )
    else:
        result = call_kubernetes_api(
            api.list_pod_for_all_namespaces,
            field_selector=field_selector,
            limit=limit,
            _continue=continue_token,
        )
    items = []
    for pod in result.items:
        container_statuses = pod.status.container_statuses or []
        containers = []
        for container in pod.spec.containers or []:
            container_status = next((status for status in container_statuses if status.name == container.name), None)
            state = container_status.state if container_status else None
            state_name = next((name for name in ("waiting", "running", "terminated") if getattr(state, name, None) is not None), None)
            containers.append(ContainerInfo(
                name=container.name,
                image=container.image,
                state=state_name,
                restart_count=container_status.restart_count if container_status else 0,
                ready=container_status.ready if container_status else False,
            ))
        items.append(PodInfo(
            name=pod.metadata.name,
            namespace=pod.metadata.namespace,
            node_name=pod.spec.node_name,
            phase=pod.status.phase,
            pod_ip=pod.status.pod_ip,
            created_at=pod.metadata.creation_timestamp,
            containers=containers,
        ))
    return Page(items=items, limit=limit, continue_token=result.metadata._continue or None)
