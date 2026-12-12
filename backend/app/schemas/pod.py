from datetime import datetime

from pydantic import BaseModel


class ContainerInfo(BaseModel):
    name: str
    image: str | None = None
    state: str | None = None
    restart_count: int | None = None
    ready: bool | None = None


class PodInfo(BaseModel):
    name: str
    namespace: str
    node_name: str | None = None
    phase: str | None = None
    pod_ip: str | None = None
    created_at: datetime | None = None
    containers: list[ContainerInfo]
