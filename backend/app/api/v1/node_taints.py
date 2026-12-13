from fastapi import APIRouter, Depends

from app.schemas.common import ApiResponse
from app.schemas.node import NodeTaintsInfo
from app.services.kubernetes import get_kubernetes_api, get_node_taints

router = APIRouter(prefix="/nodes", tags=["nodes"])


@router.get("/{name}/taints", response_model=ApiResponse[NodeTaintsInfo])
def node_taints(name: str, api=Depends(get_kubernetes_api)) -> ApiResponse[NodeTaintsInfo]:
    return ApiResponse(data=get_node_taints(name, api))
