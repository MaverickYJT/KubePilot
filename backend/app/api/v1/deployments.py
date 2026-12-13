import logging

from fastapi import APIRouter, Depends, Header, HTTPException, Query
from sqlalchemy.exc import SQLAlchemyError
from sqlalchemy.orm import Session

from app.core.config import get_settings
from app.db.session import get_db
from app.integrations.kubernetes.client import (
    KubernetesClientUnavailable,
    KubernetesRequestError,
    get_kubernetes_api,
    get_kubernetes_apps_api,
)
from app.schemas.common import ApiResponse
from app.schemas.deployment import DeploymentCreate, DeploymentInfo, DeploymentList, DeploymentUpdate
from app.services.audit import IdempotencyConflict, acquire_idempotent_audit, finish_audit
from app.services.deployments import (
    create_deployment,
    delete_deployment,
    get_deployment,
    list_deployments,
    update_deployment,
)
from app.services.workload_tracking import get_workload_tracking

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


def _idempotent_write(db: Session, *, request_id: str, action: str, name: str, namespace: str, request_data: dict, operation):
    settings = get_settings()
    try:
        audit, acquired = acquire_idempotent_audit(
            db,
            request_id=request_id,
            action=action,
            resource_name=name,
            namespace=namespace,
            operator=settings.dev_operator,
            request_data=request_data,
        )
    except IdempotencyConflict as exc:
        raise HTTPException(status_code=409, detail=str(exc)) from exc
    except SQLAlchemyError as exc:
        raise HTTPException(status_code=503, detail="Unable to persist operation audit") from exc

    if not acquired:
        if audit.status == "SUCCESS" and audit.result_data is not None:
            return audit.result_data
        state = "still in progress" if audit.status == "PENDING" else "has an uncertain or failed outcome"
        raise HTTPException(status_code=409, detail=f"request_id {state}; reconcile the operation before submitting a new request")

    try:
        result = operation()
    except Exception as exc:
        if isinstance(exc, KubernetesClientUnavailable):
            error_type = "Unavailable"
        elif isinstance(exc, KubernetesRequestError):
            error_type = "OutcomeUnknown" if exc.outcome_unknown else {403: "Forbidden", 404: "NotFound", 409: "Conflict"}.get(exc.status_code, "KubernetesError")
        else:
            error_type = "OutcomeUnknown"
        audit_status = "UNKNOWN" if not isinstance(exc, KubernetesRequestError) or exc.outcome_unknown else "FAILED"
        error_message = "Kubernetes operation outcome is unknown" if audit_status == "UNKNOWN" else "Kubernetes operation failed"
        try:
            finish_audit(db, audit, status=audit_status, error_type=error_type, error_message=error_message, strict=True)
        except SQLAlchemyError as db_exc:
            raise HTTPException(status_code=503, detail="Operation outcome requires reconciliation") from db_exc
        logger.warning("Deployment operation failed: action=%s error=%s", action, error_type)
        if isinstance(exc, KubernetesRequestError):
            raise HTTPException(status_code=_status_code(exc), detail="Kubernetes API request failed; inspect audit status before retrying") from exc
        if isinstance(exc, KubernetesClientUnavailable):
            raise HTTPException(status_code=503, detail="Kubernetes client could not be initialized") from exc
        raise

    result_data = result.model_dump(mode="json") if hasattr(result, "model_dump") else result
    try:
        finish_audit(db, audit, status="SUCCESS", result_data=result_data, strict=True)
    except SQLAlchemyError as exc:
        raise HTTPException(status_code=503, detail="Operation may have succeeded; reconcile audit before retrying") from exc
    return result_data


@router.post("", response_model=ApiResponse[DeploymentInfo], status_code=201)
def create(
    data: DeploymentCreate,
    request_id: str = Header(alias="Idempotency-Key", min_length=1, max_length=128),
    db: Session = Depends(get_db),
):
    namespace = getattr(get_settings(), "workload_namespace", "kubepilot")
    if data.namespace != namespace:
        raise HTTPException(status_code=403, detail="Writes are restricted to the configured workload namespace")
    return ApiResponse(data=_idempotent_write(
        db, request_id=request_id, action="CREATE", name=data.name, namespace=namespace,
        request_data=data.model_dump(), operation=lambda: create_deployment(data),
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


@router.get("/{namespace}/{name}/tracking")
def tracking(namespace: str, name: str, apps_api=Depends(get_kubernetes_apps_api), core_api=Depends(get_kubernetes_api)):
    return ApiResponse(data=_read(lambda: get_workload_tracking(namespace, name, apps_api=apps_api, core_api=core_api)))


@router.get("/{namespace}/{name}", response_model=ApiResponse[DeploymentInfo])
def get_one(namespace: str, name: str, api=Depends(get_kubernetes_apps_api)):
    return ApiResponse(data=_read(lambda: get_deployment(name, namespace, api)))


@router.patch("/{namespace}/{name}", response_model=ApiResponse[DeploymentInfo])
def patch(
    namespace: str,
    name: str,
    data: DeploymentUpdate,
    request_id: str = Header(alias="Idempotency-Key", min_length=1, max_length=128),
    db: Session = Depends(get_db),
):
    _write_namespace(namespace)
    request_data = data.model_dump(exclude_unset=True)
    return ApiResponse(data=_idempotent_write(
        db, request_id=request_id, action="UPDATE", name=name, namespace=namespace,
        request_data=request_data, operation=lambda: update_deployment(name, namespace, data),
    ))


@router.delete("/{namespace}/{name}", response_model=ApiResponse[dict], status_code=200)
def remove(
    namespace: str,
    name: str,
    request_id: str = Header(alias="Idempotency-Key", min_length=1, max_length=128),
    db: Session = Depends(get_db),
):
    _write_namespace(namespace)
    result = _idempotent_write(
        db, request_id=request_id, action="DELETE", name=name, namespace=namespace,
        request_data={}, operation=lambda: {"deleted": True} if delete_deployment(name, namespace) is None else {"deleted": True},
    )
    return ApiResponse(data=result)


def _write_namespace(namespace: str) -> None:
    if namespace != get_settings().workload_namespace:
        raise HTTPException(status_code=403, detail="Writes are restricted to the configured workload namespace")
