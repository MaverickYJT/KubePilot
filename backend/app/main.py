import logging
from contextlib import asynccontextmanager

from fastapi import APIRouter, FastAPI, Request
from fastapi.exceptions import HTTPException, RequestValidationError
from fastapi.responses import JSONResponse
from fastapi.middleware.cors import CORSMiddleware
from kubernetes import config
from kubernetes.client.exceptions import ApiException

from app.api.v1 import audits, cluster, deployments, health, monitoring, node_taints, nodes, pods
from app.core.config import get_settings
from app.core.logging_config import configure_logging
from app.core.redis import create_redis
from app.integrations.kubernetes.client import KubernetesClientUnavailable, KubernetesRequestError
from app.integrations.prometheus import PrometheusClient, PrometheusUnavailable
from app.schemas.common import ApiResponse, ErrorDetail

configure_logging()
logger = logging.getLogger(__name__)


@asynccontextmanager
async def lifespan(app: FastAPI):
    app.state.redis = await create_redis()
    settings = get_settings()
    app.state.prometheus = PrometheusClient(settings.prometheus_base_url, settings.prometheus_connect_timeout, settings.prometheus_read_timeout)
    logger.info("Application started")
    try:
        yield
    finally:
        await app.state.prometheus.close()
        await app.state.redis.aclose()
        logger.info("Application stopped")


settings = get_settings()
app = FastAPI(title=settings.app_name, lifespan=lifespan)
app.add_middleware(
    CORSMiddleware,
    allow_origins=settings.allowed_origins,
    allow_credentials=True,
    allow_methods=["*"],
    allow_headers=["*"],
)
api_router = APIRouter()
api_router.include_router(health.router)
api_router.include_router(cluster.router)
api_router.include_router(nodes.router)
api_router.include_router(node_taints.router)
api_router.include_router(pods.router)
api_router.include_router(deployments.router)
api_router.include_router(audits.router)
api_router.include_router(monitoring.router)
app.include_router(api_router, prefix=get_settings().api_v1_prefix)


@app.exception_handler(HTTPException)
async def http_exception_handler(request: Request, exc: HTTPException) -> JSONResponse:
    message = exc.detail if isinstance(exc.detail, str) else "Request failed"
    error = ErrorDetail(code="http_error", message=message)
    return JSONResponse(status_code=exc.status_code, content=ApiResponse(code=error.code, message=error.message, error=error).model_dump())


@app.exception_handler(RequestValidationError)
async def validation_exception_handler(request: Request, exc: RequestValidationError) -> JSONResponse:
    error = ErrorDetail(code="validation_error", message="Invalid request parameters")
    return JSONResponse(status_code=422, content=ApiResponse(code=error.code, message=error.message, error=error).model_dump())


@app.exception_handler(PrometheusUnavailable)
async def prometheus_exception_handler(request: Request, exc: PrometheusUnavailable) -> JSONResponse:
    error = ErrorDetail(code="prometheus_unavailable", message="Monitoring data source is unavailable")
    return JSONResponse(status_code=503, content=ApiResponse(code=error.code, message=error.message, error=error).model_dump())


@app.exception_handler(ApiException)
@app.exception_handler(KubernetesRequestError)
async def kubernetes_exception_handler(request: Request, exc: ApiException | KubernetesRequestError) -> JSONResponse:
    status = exc.status if isinstance(exc, ApiException) else exc.status_code
    status_code = status if isinstance(status, int) and 400 <= status < 600 else 502
    error = ErrorDetail(code="kubernetes_error", message="Kubernetes API request failed")
    return JSONResponse(status_code=status_code, content=ApiResponse(code=error.code, message=error.message, error=error).model_dump())


@app.exception_handler(config.ConfigException)
@app.exception_handler(KubernetesClientUnavailable)
async def kubernetes_config_exception_handler(request: Request, exc: config.ConfigException | KubernetesClientUnavailable) -> JSONResponse:
    error = ErrorDetail(code="kubernetes_unavailable", message="Kubernetes client could not be initialized")
    return JSONResponse(status_code=503, content=ApiResponse(code=error.code, message=error.message, error=error).model_dump())


@app.exception_handler(Exception)
async def unexpected_exception_handler(request: Request, exc: Exception) -> JSONResponse:
    logger.error("Unhandled request exception (%s)", type(exc).__name__)
    error = ErrorDetail(code="internal_error", message="Internal server error")
    return JSONResponse(status_code=500, content=ApiResponse(code=error.code, message=error.message, error=error).model_dump())


if __name__ == "__main__":
    import uvicorn

    uvicorn.run(app, host=settings.app_host, port=settings.app_port)
