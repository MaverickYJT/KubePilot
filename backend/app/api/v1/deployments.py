import logging

from fastapi import APIRouter, Depends, HTTPException, Query
from sqlalchemy.orm import Session

from app.core.config import get_settings
from app.db.session import get_db
from app.integrations.kubernetes.client import (
    KubernetesClientUnavailable,
    KubernetesRequestError,
    get_kubernetes_apps_api,
)
from app.schemas.common import ApiResponse
from app.schemas.deployment import DeploymentCreate, DeploymentInfo, DeploymentList, DeploymentUpdate
from app.services.audit import finish_audit, start_audit
from app.services.deployments import (
    create_deployment,
    delete_deployment,
    get_deployment,
    list_deployments,
    update_deployment,
)

logger = logging.getLogger(__name__)
router = APIRouter(prefix="/deployments", tags=["deployments"])


def _status_code(exc: KubernetesRequestError) -> int:
    if exc.status_code in {400, 401, 403, 404, 409, 422}:
        return exc.status_code
    return 503


def _read(operation):
    try:
        return operation()
    except KubernetesRequestError as exc:
        raise HTTPException(status_code=_status_code(exc), detail="Kubernetes API request failed") from exc
    except KubernetesClientUnavailable as exc:
        raise HTTPException(status_code=503, detail="Kubernetes client could not be initialized") from exc


def _audited(db: Session, action: str, name: str, namespace: str, request_data: dict, operation):
    settings = get_settings()
    audit = start_audit(
        db,
        action=action,
        resource_name=name,
        namespace=namespace,
        operator=settings.dev_operator,
        request_data=request_data,
    )
    try:
        result = operation()
    except Exception as exc:
        if isinstance(exc, KubernetesClientUnavailable):
            error_type = "Unavailable"
        elif isinstance(exc, KubernetesRequestError):
            error_type = {403: "Forbidden", 404: "NotFound", 409: "Conflict"}.get(exc.status_code, "KubernetesError")
        else:
            error_type = "OperationError"
        finish_audit(db, audit, status="FAILED", error_type=error_type, error_message="Kubernetes operation failed")
        logger.warning("Deployment operation failed: action=%s error=%s", action, error_type)
        if isinstance(exc, KubernetesRequestError):
            raise HTTPException(status_code=_status_code(exc), detail="Kubernetes API request failed") from exc
        if isinstance(exc, KubernetesClientUnavailable):
            raise HTTPException(status_code=503, detail="Kubernetes client could not be initialized") from exc
        raise
    finish_audit(db, audit, status="SUCCESS")
    return result


@router.post("", response_model=ApiResponse[DeploymentInfo], status_code=201)
def create(data: DeploymentCreate, db: Session = Depends(get_db)):
    namespace = getattr(get_settings(), "workload_namespace", "kubepilot")
    if data.namespace != namespace:
        raise HTTPException(status_code=403, detail="Writes are restricted to the configured workload namespace")
    return ApiResponse(data=_audited(
        db, "CREATE", data.name, namespace, data.model_dump(), lambda: create_deployment(data)
    ))


@router.get("", response_model=ApiResponse[DeploymentList])
def list_all(
    namespace: str | None = Query(default=None, min_length=1, max_length=63),
    name: str | None = Query(default=None, min_length=1, max_length=253),
    label_selector: str | None = None,
    api=Depends(get_kubernetes_apps_api),
):
    return ApiResponse(data=DeploymentList(items=_read(
        lambda: list_deployments(namespace, name=name, label_selector=label_selector, api=api)
    )))


@router.get("/{namespace}/{name}", response_model=ApiResponse[DeploymentInfo])
def get_one(namespace: str, name: str, api=Depends(get_kubernetes_apps_api)):
    return ApiResponse(data=_read(lambda: get_deployment(name, namespace, api)))


@router.patch("/{namespace}/{name}", response_model=ApiResponse[DeploymentInfo])
def patch(namespace: str, name: str, data: DeploymentUpdate, db: Session = Depends(get_db)):
    _write_namespace(namespace)
    return ApiResponse(data=_audited(
        db, "UPDATE", name, namespace, data.model_dump(exclude_unset=True),
        lambda: update_deployment(name, namespace, data),
    ))


@router.delete("/{namespace}/{name}", response_model=ApiResponse[dict], status_code=200)
def remove(namespace: str, name: str, db: Session = Depends(get_db)):
    _write_namespace(namespace)
    _audited(db, "DELETE", name, namespace, {}, lambda: delete_deployment(name, namespace))
    return ApiResponse(data={"deleted": True})


def _write_namespace(namespace: str) -> None:
    if namespace != get_settings().workload_namespace:
        raise HTTPException(status_code=403, detail="Writes are restricted to the configured workload namespace")
