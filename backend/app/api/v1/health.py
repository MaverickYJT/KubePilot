import logging

from fastapi import APIRouter, Request
from fastapi.responses import JSONResponse
from redis.exceptions import RedisError
from sqlalchemy import text
from sqlalchemy.exc import SQLAlchemyError

from app.db.session import engine
from app.schemas.common import ApiResponse

logger = logging.getLogger(__name__)
router = APIRouter(prefix="/health", tags=["health"])


@router.get("/live", response_model=ApiResponse[dict[str, str]])
async def live() -> ApiResponse[dict[str, str]]:
    return ApiResponse(data={"status": "ok"})


@router.get("/ready", response_model=None)
async def ready(request: Request) -> ApiResponse[dict[str, object]] | JSONResponse:
    database_status = "ready"
    redis_status = "ready"
    try:
        with engine.connect() as connection:
            connection.execute(text("SELECT 1"))
    except SQLAlchemyError as exc:
        logger.warning("Database readiness check failed (%s)", type(exc).__name__)
        database_status = "error"
    try:
        await request.app.state.redis.ping()
    except RedisError as exc:
        logger.warning("Redis readiness check failed (%s)", type(exc).__name__)
        redis_status = "error"

    dependencies = {
        "database": {"status": database_status},
        "redis": {"status": redis_status},
    }
    if database_status != "ready" or redis_status != "ready":
        return JSONResponse(
            status_code=503,
            content={
                "code": "readiness_check_failed",
                "message": "One or more dependencies are unavailable",
                "data": {"status": "not_ready", "dependencies": dependencies},
            },
        )
    return ApiResponse(data={"status": "ready", "dependencies": dependencies})
