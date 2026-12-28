from datetime import datetime
from typing import Literal

from pydantic import BaseModel


class Sample(BaseModel):
    timestamp: datetime
    value: float


class MetricValue(BaseModel):
    value: float | None = None
    unit: Literal["cores", "bytes", "count"]
    sample_time: datetime | None = None


class ClusterOverview(BaseModel):
    node_count: int
    ready_node_count: int
    cpu_capacity: MetricValue
    cpu_allocatable: MetricValue
    cpu_usage: MetricValue
    memory_capacity: MetricValue
    memory_allocatable: MetricValue
    memory_usage: MetricValue
    pod_count: int | None = None
    running_pod_count: int | None = None
    pending_pod_count: int | None = None


class NodeMonitoring(BaseModel):
    node_name: str
    cpu_usage: MetricValue
    cpu_capacity: MetricValue
    cpu_allocatable: MetricValue
    memory_usage: MetricValue
    memory_capacity: MetricValue
    memory_allocatable: MetricValue
    cpu_history: list[Sample]
    memory_history: list[Sample]


class ContainerUsage(BaseModel):
    container_name: str
    cpu_usage: MetricValue
    memory_usage: MetricValue
    cpu_requests: float | None = None
    cpu_limits: float | None = None
    memory_requests: float | None = None
    memory_limits: float | None = None


class PodMonitoring(BaseModel):
    namespace: str
    pod_name: str
    phase: str | None = None
    terminated: bool
    cpu_usage: MetricValue
    memory_usage: MetricValue
    containers: list[ContainerUsage]
    restart_count: int
    sample_time: datetime | None = None


class DeploymentPodUsage(BaseModel):
    pod_name: str
    phase: str
    cpu_usage: MetricValue
    memory_usage: MetricValue


class DeploymentMonitoring(BaseModel):
    namespace: str
    deployment_name: str
    desired_replicas: int
    current_replicas: int
    ready_replicas: int
    available_replicas: int
    cpu_usage: MetricValue
    memory_usage: MetricValue
    pods: list[DeploymentPodUsage]
    cpu_history: list[Sample]
    memory_history: list[Sample]


class HistoryResult(BaseModel):
    metric: str
    unit: Literal["cores", "bytes"]
    start: datetime
    end: datetime
    step_seconds: int
    samples: list[Sample]
