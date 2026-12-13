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
    labels: dict[str, str] = Field(default_factory=dict)
    capacity: dict[str, str] = Field(default_factory=dict)
    allocatable: dict[str, str] = Field(default_factory=dict)


class NodeTaintInfo(BaseModel):
    key: str
    value: str | None = None
    effect: str
    time_added: str | None = None


class NodeTaintsInfo(BaseModel):
    name: str
    taints: list[NodeTaintInfo] = Field(default_factory=list)
