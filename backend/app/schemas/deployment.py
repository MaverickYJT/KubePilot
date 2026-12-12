import re
from datetime import datetime
from decimal import Decimal, InvalidOperation
from typing import Any

from pydantic import BaseModel, ConfigDict, Field, model_validator


_CPU_QUANTITY = re.compile(r"^\+?(?:[0-9]+(?:\.[0-9]*)?|\.[0-9]+)(?:[eE][+-]?[0-9]+)?(?:n|u|m|k|K|M|G|T|P|E)?$")
_MEMORY_QUANTITY = re.compile(r"^\+?(?:[0-9]+(?:\.[0-9]*)?|\.[0-9]+)(?:[eE][+-]?[0-9]+)?(?:n|u|m|k|K|M|G|T|P|E|Ki|Mi|Gi|Ti|Pi|Ei)?$")
_DECIMAL_FACTORS = {
    "n": Decimal("1e-9"), "u": Decimal("1e-6"), "m": Decimal("1e-3"),
    "k": Decimal("1e3"), "K": Decimal("1e3"), "M": Decimal("1e6"),
    "G": Decimal("1e9"), "T": Decimal("1e12"), "P": Decimal("1e15"), "E": Decimal("1e18"),
}
_BINARY_FACTORS = {suffix: Decimal(1024) ** power for power, suffix in enumerate(("", "Ki", "Mi", "Gi", "Ti", "Pi", "Ei"))}


def _quantity_value(value: str, resource: str) -> Decimal:
    pattern = _CPU_QUANTITY if resource == "cpu" else _MEMORY_QUANTITY
    if not pattern.fullmatch(value):
        raise ValueError(f"Invalid {resource} quantity")
    suffix = next((unit for unit in sorted((*_BINARY_FACTORS, *_DECIMAL_FACTORS), key=len, reverse=True) if unit and value.endswith(unit)), "")
    number = value[:-len(suffix)] if suffix else value
    number = number.lstrip("+")
    try:
        parsed = Decimal(number)
    except InvalidOperation as exc:
        raise ValueError(f"Invalid {resource} quantity") from exc
    if parsed < 0:
        raise ValueError(f"{resource} quantity cannot be negative")
    factor = _BINARY_FACTORS.get(suffix, _DECIMAL_FACTORS.get(suffix, Decimal(1)))
    return parsed * factor


class StrictSchema(BaseModel):
    model_config = ConfigDict(extra="forbid")


class ResourceRequirements(StrictSchema):
    requests: dict[str, str] = Field(default_factory=dict)
    limits: dict[str, str] = Field(default_factory=dict)

    @model_validator(mode="after")
    def validate_quantities(self):
        for kind, values in (("requests", self.requests), ("limits", self.limits)):
            if set(values) - {"cpu", "memory"}:
                raise ValueError(f"Only CPU and memory {kind} are supported")
            for resource, value in values.items():
                if not isinstance(value, str):
                    raise ValueError(f"{resource} quantity must be a string")
                _quantity_value(value, resource)
        for resource, request in self.requests.items():
            limit = self.limits.get(resource)
            if limit is not None and _quantity_value(request, resource) > _quantity_value(limit, resource):
                raise ValueError(f"{resource} request cannot exceed its limit")
        return self


class DeploymentCreate(StrictSchema):
    name: str = Field(min_length=1, max_length=253, pattern=r"^[a-z0-9](?:[-a-z0-9.]*[a-z0-9])?$")
    namespace: str = Field(min_length=1, max_length=63, pattern=r"^[a-z0-9](?:[-a-z0-9]*[a-z0-9])?$")
    replicas: int = Field(default=1, ge=0, le=100)
    container_name: str = Field(min_length=1, max_length=63, pattern=r"^[a-z0-9](?:[-a-z0-9]*[a-z0-9])?$")
    image: str = Field(min_length=1, max_length=1024, pattern=r"^\S+$")
    container_port: int | None = Field(default=None, ge=1, le=65535)
    labels: dict[str, str] = Field(default_factory=dict)
    requests: dict[str, str] = Field(default_factory=dict)
    limits: dict[str, str] = Field(default_factory=dict)

    @model_validator(mode="after")
    def validate_resources(self):
        ResourceRequirements(requests=self.requests, limits=self.limits)
        return self


class DeploymentUpdate(StrictSchema):
    replicas: int | None = Field(default=None, ge=0, le=100)
    image: str | None = Field(default=None, min_length=1, max_length=1024)
    requests: dict[str, str] | None = None
    limits: dict[str, str] | None = None

    @model_validator(mode="after")
    def validate_resources(self):
        if "requests" in self.model_fields_set or "limits" in self.model_fields_set:
            ResourceRequirements(requests=self.requests or {}, limits=self.limits or {})
        return self


class DeploymentCondition(BaseModel):
    type: str
    status: str
    last_update_time: datetime | None = None
    last_transition_time: datetime | None = None
    reason: str | None = None
    message: str | None = None


class DeploymentSummary(BaseModel):
    name: str
    namespace: str
    uid: str | None = None
    replicas: int
    ready_replicas: int
    available_replicas: int
    updated_replicas: int
    image: str | None = None
    created_at: datetime | None = None
    labels: dict[str, str] = Field(default_factory=dict)
    selector: dict[str, str] = Field(default_factory=dict)
    conditions: list[DeploymentCondition] = Field(default_factory=list)


class DeploymentContainerInfo(BaseModel):
    name: str
    image: str | None = None
    ports: list[int] = Field(default_factory=list)
    resources: ResourceRequirements = Field(default_factory=ResourceRequirements)


class PodTemplateInfo(BaseModel):
    labels: dict[str, str] = Field(default_factory=dict)
    containers: list[DeploymentContainerInfo] = Field(default_factory=list)


class DeploymentMetadataInfo(BaseModel):
    name: str
    namespace: str
    uid: str | None = None
    created_at: datetime | None = None
    labels: dict[str, str] = Field(default_factory=dict)


class DeploymentSpecInfo(BaseModel):
    replicas: int
    selector: dict[str, str] = Field(default_factory=dict)
    pod_template: PodTemplateInfo


class DeploymentStatusInfo(BaseModel):
    replicas: int = 0
    ready_replicas: int = 0
    available_replicas: int = 0
    updated_replicas: int = 0
    conditions: list[DeploymentCondition] = Field(default_factory=list)


class DeploymentInfo(BaseModel):
    metadata: DeploymentMetadataInfo
    spec: DeploymentSpecInfo
    status: DeploymentStatusInfo
    replicas: int
    selector: dict[str, str] = Field(default_factory=dict)
    pod_template: PodTemplateInfo
    container_info: list[DeploymentContainerInfo] = Field(default_factory=list)
    resources: ResourceRequirements = Field(default_factory=ResourceRequirements)
    conditions: list[DeploymentCondition] = Field(default_factory=list)


class DeploymentList(BaseModel):
    items: list[DeploymentSummary]


class AuditInfo(BaseModel):
    id: int
    resource_type: str
    resource_name: str
    namespace: str
    operator: str
    status: str
    request_payload: dict[str, Any]
    operation: str
    error_type: str | None = None
    error_message: str | None = None
    created_at: datetime
    finished_at: datetime | None = None


class AuditPage(BaseModel):
    items: list[AuditInfo]
    total: int
    page: int
    page_size: int
