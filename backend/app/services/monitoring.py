import json
from datetime import datetime, timezone
from typing import Any

from app.schemas.deployment import _quantity_value
from app.schemas.monitoring import Sample


def label(value: str) -> str:
    return json.dumps(value, ensure_ascii=True)


def selector(**labels: str) -> str:
    return ",".join(f'{key}={label(value)}' for key, value in labels.items())


def parse_vector(result: list[dict[str, Any]]) -> list[tuple[dict[str, str], float, datetime]]:
    points = []
    for item in result:
        value = item.get("value")
        if not isinstance(value, list) or len(value) != 2:
            continue
        try:
            points.append((item.get("metric") or {}, float(value[1]), datetime.fromtimestamp(float(value[0]), timezone.utc)))
        except (TypeError, ValueError, OverflowError):
            continue
    return points


def parse_matrix(result: list[dict[str, Any]]) -> list[Sample]:
    points: dict[datetime, float] = {}
    for item in result:
        for value in item.get("values", []):
            if not isinstance(value, list) or len(value) != 2:
                continue
            try:
                timestamp = datetime.fromtimestamp(float(value[0]), timezone.utc)
                points[timestamp] = points.get(timestamp, 0.0) + float(value[1])
            except (TypeError, ValueError, OverflowError):
                continue
    return [Sample(timestamp=timestamp, value=value) for timestamp, value in sorted(points.items())]


def sum_vector(result: list[dict[str, Any]]) -> tuple[float | None, datetime | None]:
    points = parse_vector(result)
    if not points:
        return None, None
    return sum(value for _, value, _ in points), max(timestamp for _, _, timestamp in points)


def quantity(resource: dict[str, Any] | None, name: str) -> float | None:
    if not resource or name not in resource:
        return None
    try:
        return float(_quantity_value(str(resource[name]), name))
    except (ValueError, OverflowError):
        return None


def utc_now() -> datetime:
    return datetime.now(timezone.utc)
