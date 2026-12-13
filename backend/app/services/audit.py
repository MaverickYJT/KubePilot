import hashlib
import json
import logging
from datetime import datetime

from sqlalchemy import func, select
from sqlalchemy.exc import IntegrityError, SQLAlchemyError
from sqlalchemy.orm import Session

from app.db.models import OperationAudit
from app.schemas.deployment import AuditInfo, AuditPage, IdempotencyStatus

logger = logging.getLogger(__name__)
_SENSITIVE_KEYS = {"token", "password", "secret", "certificate", "private_key", "kubeconfig"}


def _sanitize_payload(value):
    if isinstance(value, dict):
        return {
            key: "[REDACTED]" if any(part in key.lower() for part in _SENSITIVE_KEYS) else _sanitize_payload(item)
            for key, item in value.items()
        }
    if isinstance(value, list):
        return [_sanitize_payload(item) for item in value]
    return value


def _request_fingerprint(*, action: str, resource_name: str, namespace: str, operator: str, request_data: dict) -> str:
    canonical = json.dumps(
        {"action": action, "resource_name": resource_name, "namespace": namespace, "operator": operator, "request_data": request_data},
        sort_keys=True,
        separators=(",", ":"),
    )
    return hashlib.sha256(canonical.encode()).hexdigest()


def acquire_idempotent_audit(
    db: Session, *, request_id: str, action: str, resource_name: str, namespace: str, operator: str, request_data: dict
) -> tuple[OperationAudit, bool]:
    sanitized = _sanitize_payload(request_data)
    fingerprint = _request_fingerprint(
        action=action, resource_name=resource_name, namespace=namespace, operator=operator, request_data=request_data
    )
    record = OperationAudit(
        action=action,
        resource_type="deployment",
        resource_name=resource_name,
        namespace=namespace,
        operator=operator,
        status="PENDING",
        request_data=sanitized,
        request_id=request_id,
        request_fingerprint=fingerprint,
    )
    db.add(record)
    try:
        db.commit()
        return record, True
    except IntegrityError:
        db.rollback()
        record = db.scalar(select(OperationAudit).where(OperationAudit.request_id == request_id))
        if record is None:
            raise
        if record.request_fingerprint != fingerprint:
            raise IdempotencyConflict("request_id is already associated with a different request")
        return record, False
    except SQLAlchemyError:
        db.rollback()
        raise


class IdempotencyConflict(Exception):
    pass


def start_audit(db: Session, *, action: str, resource_name: str, namespace: str, operator: str, request_data: dict) -> OperationAudit:
    record = OperationAudit(
        action=action,
        resource_type="deployment",
        resource_name=resource_name,
        namespace=namespace,
        operator=operator,
        status="PENDING",
        request_data=_sanitize_payload(request_data),
    )
    db.add(record)
    db.commit()
    db.refresh(record)
    return record


def finish_audit(
    db: Session,
    audit: OperationAudit,
    *,
    status: str,
    error_type: str | None = None,
    error_message: str | None = None,
    result_data: dict | None = None,
    strict: bool = False,
) -> None:
    audit.status = status
    audit.error_type = error_type
    audit.error_message = error_message
    audit.result_data = result_data
    audit.finished_at = datetime.now().astimezone()
    try:
        db.commit()
        db.refresh(audit)
    except SQLAlchemyError as exc:
        db.rollback()
        logger.error(
            "Unable to persist deployment audit status: audit_id=%s resource=%s/%s error=%s",
            audit.id,
            audit.namespace,
            audit.resource_name,
            type(exc).__name__,
        )
        if strict:
            raise


def _audit_info(record: OperationAudit) -> AuditInfo:
    return AuditInfo(
        id=record.id,
        resource_type=record.resource_type,
        resource_name=record.resource_name,
        namespace=record.namespace,
        operator=record.operator,
        status=record.status,
        request_payload=record.request_data,
        operation=record.action,
        error_type=record.error_type,
        error_message=record.error_message,
        created_at=record.created_at,
        finished_at=record.finished_at,
    )


def list_audits(
    db: Session,
    *,
    namespace: str | None = None,
    resource_type: str | None = None,
    resource_name: str | None = None,
    operation: str | None = None,
    status: str | None = None,
    start_time: datetime | None = None,
    end_time: datetime | None = None,
    page: int = 1,
    page_size: int = 20,
) -> AuditPage:
    query = select(OperationAudit)
    if namespace:
        query = query.where(OperationAudit.namespace == namespace)
    if resource_type:
        query = query.where(OperationAudit.resource_type == resource_type)
    if resource_name:
        query = query.where(OperationAudit.resource_name == resource_name)
    if operation:
        query = query.where(OperationAudit.action == operation)
    if status:
        query = query.where(OperationAudit.status == status)
    if start_time:
        query = query.where(OperationAudit.created_at >= start_time)
    if end_time:
        query = query.where(OperationAudit.created_at <= end_time)

    total = db.scalar(select(func.count()).select_from(query.subquery())) or 0
    rows = db.scalars(query.order_by(OperationAudit.created_at.desc(), OperationAudit.id.desc()).offset((page - 1) * page_size).limit(page_size)).all()
    return AuditPage(items=[_audit_info(record) for record in rows], total=total, page=page, page_size=page_size)


def get_audit(db: Session, audit_id: int) -> AuditInfo | None:
    record = db.get(OperationAudit, audit_id)
    return _audit_info(record) if record is not None else None


def get_idempotency_status(db: Session, request_id: str) -> IdempotencyStatus | None:
    record = db.scalar(select(OperationAudit).where(OperationAudit.request_id == request_id))
    if record is None:
        return None
    return IdempotencyStatus(
        request_id=record.request_id,
        action=record.action,
        resource_type=record.resource_type,
        resource_name=record.resource_name,
        namespace=record.namespace,
        status=record.status,
        result_data=record.result_data,
        error_type=record.error_type,
        error_message=record.error_message,
        created_at=record.created_at,
        finished_at=record.finished_at,
    )
