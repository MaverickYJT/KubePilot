from pydantic import BaseModel


class ClusterInfo(BaseModel):
    connected: bool
    current_context: str | None
    server_version: str
    node_count: int
    ready_node_count: int
