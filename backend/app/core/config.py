from functools import lru_cache

from pydantic_settings import BaseSettings, SettingsConfigDict


class Settings(BaseSettings):
    model_config = SettingsConfigDict(env_file=".env", env_file_encoding="utf-8", extra="ignore", env_ignore_empty=True)

    app_name: str = "Kubepilot API"
    app_env: str = "development"
    app_host: str = "0.0.0.0"
    app_port: int = 8000
    database_url: str | None = None
    redis_url: str | None = None
    kubeconfig: str | None = None
    k8s_context: str | None = None
    dev_operator: str = "local-dev"
    workload_namespace: str = "kubepilot"
    cors_origins: str = "http://localhost:5173"
    api_v1_prefix: str = "/api/v1"
    log_level: str = "INFO"
    prometheus_base_url: str = "http://prometheus-operated.monitoring.svc:9090"
    prometheus_connect_timeout: float = 2.0
    prometheus_read_timeout: float = 8.0

    @property
    def sqlalchemy_database_url(self) -> str:
        return self.database_url or "postgresql+psycopg://kubepilot@localhost:5432/kubepilot"

    @property
    def effective_redis_url(self) -> str:
        return self.redis_url or "redis://localhost:6379/0"

    @property
    def allowed_origins(self) -> list[str]:
        return [origin.strip() for origin in self.cors_origins.split(",") if origin.strip()]


@lru_cache
def get_settings() -> Settings:
    return Settings()
