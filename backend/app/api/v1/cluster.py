from fastapi import APIRouter, Depends

from app.schemas.cluster import ClusterInfo
from app.schemas.common import ApiResponse
from app.services.kubernetes import get_cluster_info, get_kubernetes_api

router = APIRouter(prefix="/kubernetes", tags=["cluster"])


@router.get("/cluster", response_model=ApiResponse[ClusterInfo])
def cluster_info(api=Depends(get_kubernetes_api)) -> ApiResponse[ClusterInfo]:
    return ApiResponse(data=get_cluster_info(api))
