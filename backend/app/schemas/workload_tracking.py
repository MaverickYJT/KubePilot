from datetime import datetime

from pydantic import BaseModel, Field


class TrackingEvent(BaseModel):
    uid: str | None = None
    type: str | None = None
    reason: str | None = None
    message: str | None = None
    first_timestamp: datetime | None = None
    last_timestamp: datetime | None = None
    count: int = 1
    source: str | None = None


class ScheduledCondition(BaseModel):
    status: str
    reason: str | None = None
    message: str | None = None
    last_transition_time: datetime | None = None


class TrackedContainer(BaseModel):
    name: str
    image: str | None = None
    state: str | None = None
    restart_count: int = 0
    ready: bool = False
    waiting_reason: str | None = None
    waiting_message: str | None = None


class Diagnosis(BaseModel):
    code: str
    severity: str
    title: str
    message: str
    evidence: list[str] = Field(default_factory=list)


class TrackedNode(BaseModel):
    name: str
    ready: bool
    schedulable: bool
    allocatable: dict[str, str] = Field(default_factory=dict)
    taints: list[dict[str, str | None]] = Field(default_factory=list)


class TrackedPod(BaseModel):
    name: str
    namespace: str
    uid: str
    replica_set_name: str
    phase: str
    scheduled_condition: ScheduledCondition | None = None
    node_name: str | None = None
    created_at: datetime | None = None
    start_time: datetime | None = None
    deletion_timestamp: datetime | None = None
    containers: list[TrackedContainer] = Field(default_factory=list)
    node: TrackedNode | None = None
    events: list[TrackingEvent] = Field(default_factory=list)
    diagnoses: list[Diagnosis] = Field(default_factory=list)


class TrackedReplicaSet(BaseModel):
    name: str
    uid: str
    created_at: datetime | None = None
    deletion_timestamp: datetime | None = None
    desired_replicas: int
    current_replicas: int
    ready_replicas: int
    available_replicas: int
    pods: list[TrackedPod] = Field(default_factory=list)


class WorkloadTracking(BaseModel):
    name: str
    namespace: str
    uid: str
    observed_at: datetime
    desired_replicas: int
    current_replicas: int
    ready_replicas: int
    available_replicas: int
    replica_sets: list[TrackedReplicaSet] = Field(default_factory=list)
