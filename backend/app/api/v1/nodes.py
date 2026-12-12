from fastapi import APIRouter, Depends

from app.schemas.common import ApiResponse
from app.schemas.node import NodeInfo
from app.services.kubernetes import get_kubernetes_api, list_nodes as get_nodes

router = APIRouter(prefix="/kubernetes", tags=["nodes"])


@router.get("/nodes", response_model=ApiResponse[list[NodeInfo]])
def list_nodes(api=Depends(get_kubernetes_api)) -> ApiResponse[list[NodeInfo]]:
    return ApiResponse(data=get_nodes(api))
