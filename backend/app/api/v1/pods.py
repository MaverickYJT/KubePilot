from fastapi import APIRouter, Depends, Query

from app.schemas.common import ApiResponse, Page
from app.schemas.pod import PodInfo
from app.services.kubernetes import get_kubernetes_api, list_pods as get_pods

router = APIRouter(prefix="/kubernetes", tags=["pods"])


@router.get("/pods", response_model=ApiResponse[Page[PodInfo]])
def list_pods(
    namespace: str | None = None,
    node_name: str | None = None,
    phase: str | None = None,
    limit: int = Query(default=100, ge=1, le=500),
    continue_token: str | None = Query(default=None),
    api=Depends(get_kubernetes_api),
) -> ApiResponse[Page[PodInfo]]:
    return ApiResponse(data=get_pods(
        api=api,
        namespace=namespace,
        node_name=node_name,
        phase=phase,
        limit=limit,
        continue_token=continue_token,
    ))
