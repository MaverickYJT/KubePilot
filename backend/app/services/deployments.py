from types import SimpleNamespace
from typing import Any

from kubernetes import client

from app.integrations.kubernetes.client import call_kubernetes_api, get_kubernetes_apps_api
from app.schemas.deployment import (
    DeploymentCondition,
    DeploymentContainerInfo,
    DeploymentCreate,
    DeploymentInfo,
    DeploymentMetadataInfo,
    DeploymentSpecInfo,
    DeploymentStatusInfo,
    DeploymentSummary,
    DeploymentUpdate,
    PodTemplateInfo,
    ResourceRequirements,
)


def _deployment_body(data: DeploymentCreate) -> client.V1Deployment:
    container = client.V1Container(
        name=data.container_name,
        image=data.image,
        ports=[client.V1ContainerPort(container_port=data.container_port)] if data.container_port is not None else None,
        resources=client.V1ResourceRequirements(requests=data.requests or None, limits=data.limits or None),
    )
    labels = dict(data.labels)
    labels["app"] = data.name
    selector_labels = {"app": data.name}
    return client.V1Deployment(
        metadata=client.V1ObjectMeta(name=data.name, namespace=data.namespace, labels=labels),
        spec=client.V1DeploymentSpec(
            replicas=data.replicas,
            strategy=client.V1DeploymentStrategy(type="RollingUpdate"),
            selector=client.V1LabelSelector(match_labels=selector_labels),
            template=client.V1PodTemplateSpec(
                metadata=client.V1ObjectMeta(labels=selector_labels),
                spec=client.V1PodSpec(containers=[container]),
            ),
        ),
    )


def _conditions(status: Any) -> list[DeploymentCondition]:
    return [
        DeploymentCondition(
            type=condition.type,
            status=condition.status,
            last_update_time=getattr(condition, "last_update_time", None),
            last_transition_time=getattr(condition, "last_transition_time", None),
            reason=getattr(condition, "reason", None),
            message=getattr(condition, "message", None),
        )
        for condition in (getattr(status, "conditions", None) or [])
    ]


def _container_info(container: Any) -> DeploymentContainerInfo:
    resources = getattr(container, "resources", None)
    ports = [port.container_port for port in (getattr(container, "ports", None) or [])]
    return DeploymentContainerInfo(
        name=container.name,
        image=container.image,
        ports=ports,
        resources=ResourceRequirements(
            requests=getattr(resources, "requests", None) or {},
            limits=getattr(resources, "limits", None) or {},
        ),
    )


def _pod_template(template: Any) -> PodTemplateInfo:
    containers = template.spec.containers if template and template.spec else []
    return PodTemplateInfo(
        labels=getattr(template.metadata, "labels", None) or {} if template and template.metadata else {},
        containers=[_container_info(container) for container in containers or []],
    )


def _deployment_summary(deployment: Any) -> DeploymentSummary:
    metadata = deployment.metadata
    spec = deployment.spec
    status = getattr(deployment, "status", None) or SimpleNamespace()
    template = getattr(spec, "template", None)
    containers = template.spec.containers if template and template.spec else []
    return DeploymentSummary(
        name=metadata.name,
        namespace=metadata.namespace,
        uid=getattr(metadata, "uid", None),
        replicas=spec.replicas or 0,
        ready_replicas=getattr(status, "ready_replicas", None) or 0,
        available_replicas=getattr(status, "available_replicas", None) or 0,
        updated_replicas=getattr(status, "updated_replicas", None) or 0,
        image=containers[0].image if containers else None,
        created_at=getattr(metadata, "creation_timestamp", None),
        labels=metadata.labels or {},
        selector=getattr(getattr(spec, "selector", None), "match_labels", None) or {},
        conditions=_conditions(status),
    )


def _deployment_info(deployment: Any) -> DeploymentInfo:
    metadata = deployment.metadata
    spec = deployment.spec
    status = getattr(deployment, "status", None) or SimpleNamespace()
    template = getattr(spec, "template", None)
    pod_template = _pod_template(template)
    selector = getattr(getattr(spec, "selector", None), "match_labels", None) or {}
    conditions = _conditions(status)
    return DeploymentInfo(
        metadata=DeploymentMetadataInfo(
            name=metadata.name,
            namespace=metadata.namespace,
            uid=getattr(metadata, "uid", None),
            created_at=getattr(metadata, "creation_timestamp", None),
            labels=metadata.labels or {},
        ),
        spec=DeploymentSpecInfo(replicas=spec.replicas or 0, selector=selector, pod_template=pod_template),
        status=DeploymentStatusInfo(
            replicas=getattr(status, "replicas", None) or 0,
            ready_replicas=getattr(status, "ready_replicas", None) or 0,
            available_replicas=getattr(status, "available_replicas", None) or 0,
            updated_replicas=getattr(status, "updated_replicas", None) or 0,
            conditions=conditions,
        ),
        replicas=spec.replicas or 0,
        selector=selector,
        pod_template=pod_template,
        container_info=pod_template.containers,
        resources=pod_template.containers[0].resources if pod_template.containers else ResourceRequirements(),
        conditions=conditions,
    )


def create_deployment(data: DeploymentCreate, api=None) -> DeploymentInfo:
    api = api if api is not None else get_kubernetes_apps_api()
    result = call_kubernetes_api(api.create_namespaced_deployment, namespace=data.namespace, body=_deployment_body(data))
    return _deployment_info(result)


def get_deployment(name: str, namespace: str, api=None) -> DeploymentInfo:
    api = api if api is not None else get_kubernetes_apps_api()
    result = call_kubernetes_api(api.read_namespaced_deployment, name=name, namespace=namespace)
    return _deployment_info(result)


def list_deployments(namespace: str | None = None, name: str | None = None, label_selector: str | None = None, api=None) -> list[DeploymentSummary]:
    api = api if api is not None else get_kubernetes_apps_api()
    if namespace:
        result = call_kubernetes_api(api.list_namespaced_deployment, namespace=namespace, field_selector=f"metadata.name={name}" if name else None, label_selector=label_selector)
    else:
        result = call_kubernetes_api(api.list_deployment_for_all_namespaces, field_selector=f"metadata.name={name}" if name else None, label_selector=label_selector)
    return [_deployment_summary(item) for item in result.items]


def update_deployment(name: str, namespace: str, changes: DeploymentUpdate, api=None) -> DeploymentInfo:
    api = api if api is not None else get_kubernetes_apps_api()
    current = call_kubernetes_api(api.read_namespaced_deployment, name=name, namespace=namespace)
    current_spec = current.spec
    container = current_spec.template.spec.containers[0]

    fields = changes.model_fields_set
    if "replicas" in fields:
        current_spec.replicas = changes.replicas
    if "image" in fields:
        container.image = changes.image
    if "requests" in fields or "limits" in fields:
        resources = container.resources or client.V1ResourceRequirements()
        effective_requests = changes.requests if "requests" in fields else (resources.requests or {})
        effective_limits = changes.limits if "limits" in fields else (resources.limits or {})
        ResourceRequirements(requests=effective_requests or {}, limits=effective_limits or {})
        if "requests" in fields:
            resources.requests = changes.requests or None
        if "limits" in fields:
            resources.limits = changes.limits or None
        container.resources = resources

    result = call_kubernetes_api(api.patch_namespaced_deployment, name=name, namespace=namespace, body=current)
    return _deployment_info(result)


def delete_deployment(name: str, namespace: str, api=None) -> None:
    api = api if api is not None else get_kubernetes_apps_api()
    call_kubernetes_api(api.delete_namespaced_deployment, name=name, namespace=namespace)
