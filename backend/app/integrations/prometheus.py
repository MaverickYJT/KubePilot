import logging
from datetime import datetime
from typing import Any

import httpx

logger = logging.getLogger(__name__)


class PrometheusUnavailable(Exception):
    pass


class PrometheusClient:
    def __init__(self, base_url: str, connect_timeout: float = 2.0, read_timeout: float = 8.0):
        self.base_url = base_url.rstrip("/")
        self._client = httpx.AsyncClient(
            base_url=self.base_url,
            timeout=httpx.Timeout(read_timeout, connect=connect_timeout),
            limits=httpx.Limits(max_connections=40, max_keepalive_connections=20),
        )

    async def close(self) -> None:
        await self._client.aclose()

    async def query(self, promql: str, at: datetime | None = None) -> list[dict[str, Any]]:
        params: dict[str, str] = {"query": promql}
        if at is not None:
            params["time"] = at.isoformat()
        try:
            response = await self._client.get("/api/v1/query", params=params)
            response.raise_for_status()
            payload = response.json()
        except (httpx.HTTPError, ValueError) as exc:
            logger.warning("Prometheus instant query failed (%s)", type(exc).__name__)
            raise PrometheusUnavailable from exc
        if not isinstance(payload, dict) or payload.get("status") != "success":
            raise PrometheusUnavailable
        data = payload.get("data")
        result = data.get("result") if isinstance(data, dict) else None
        if not isinstance(result, list) or any(
            not isinstance(item, dict)
            or not isinstance(item.get("metric", {}), dict)
            or not isinstance(item.get("value"), list)
            or len(item["value"]) != 2
            for item in result
        ):
            raise PrometheusUnavailable
        return result

    async def query_range(self, promql: str, start: datetime, end: datetime, step: int) -> list[dict[str, Any]]:
        try:
            response = await self._client.get(
                "/api/v1/query_range",
                params={"query": promql, "start": start.timestamp(), "end": end.timestamp(), "step": step},
            )
            response.raise_for_status()
            payload = response.json()
        except (httpx.HTTPError, ValueError) as exc:
            logger.warning("Prometheus range query failed (%s)", type(exc).__name__)
            raise PrometheusUnavailable from exc
        if not isinstance(payload, dict) or payload.get("status") != "success":
            raise PrometheusUnavailable
        data = payload.get("data")
        result = data.get("result") if isinstance(data, dict) else None
        if not isinstance(result, list) or any(
            not isinstance(item, dict)
            or not isinstance(item.get("metric", {}), dict)
            or not isinstance(item.get("values"), list)
            or any(not isinstance(value, list) or len(value) != 2 for value in item["values"])
            for item in result
        ):
            raise PrometheusUnavailable
        return result
