from pydantic import BaseModel, Field


class NodeInfo(BaseModel):
    name: str
    status: str
    roles: list[str]
    kubelet_version: str | None = None
    cpu_capacity: str | None = None
    cpu_allocatable: str | None = None
    memory_capacity: str | None = None
    memory_allocatable: str | None = None
    pod_capacity: str | None = None
    pod_allocatable: str | None = None
    capacity: dict[str, str] = Field(default_factory=dict)
    allocatable: dict[str, str] = Field(default_factory=dict)
