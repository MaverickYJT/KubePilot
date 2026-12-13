from datetime import datetime

from fastapi import APIRouter, Depends, HTTPException, Query
from sqlalchemy.orm import Session

from app.db.session import get_db
from app.schemas.common import ApiResponse
from app.schemas.deployment import AuditInfo, AuditPage, IdempotencyStatus
from app.services.audit import get_audit, get_idempotency_status, list_audits

router = APIRouter(prefix="/audits", tags=["audits"])


@router.get("", response_model=ApiResponse[AuditPage])
def get_audits(
    namespace: str | None = None,
    resource_type: str | None = None,
    resource_name: str | None = None,
    operation: str | None = None,
    status: str | None = None,
    start_time: datetime | None = None,
    end_time: datetime | None = None,
    page: int = Query(default=1, ge=1),
    page_size: int = Query(default=20, ge=1, le=500),
    db: Session = Depends(get_db),
):
    return ApiResponse(data=list_audits(
        db,
        namespace=namespace,
        resource_type=resource_type,
        resource_name=resource_name,
        operation=operation,
        status=status,
        start_time=start_time,
        end_time=end_time,
        page=page,
        page_size=page_size,
    ))


@router.get("/request-status", response_model=ApiResponse[IdempotencyStatus])
def get_request_status(request_id: str = Query(min_length=1, max_length=128), db: Session = Depends(get_db)):
    record = get_idempotency_status(db, request_id)
    if record is None:
        raise HTTPException(status_code=404, detail="Request status not found")
    return ApiResponse(data=record)


@router.get("/{audit_id}", response_model=ApiResponse[AuditInfo])
def get_audit_detail(audit_id: int, db: Session = Depends(get_db)):
    record = get_audit(db, audit_id)
    if record is None:
        raise HTTPException(status_code=404, detail="Audit record not found")
    return ApiResponse(data=record)
