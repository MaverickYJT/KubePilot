import logging
import threading
from dataclasses import dataclass
from pathlib import Path

from kubernetes import client, config
from kubernetes.client.exceptions import ApiException
from urllib3.exceptions import HTTPError

from app.core.config import get_settings

logger = logging.getLogger(__name__)


class KubernetesClientUnavailable(Exception):
    pass


class KubernetesRequestError(Exception):
    def __init__(self, status_code: int, *, outcome_unknown: bool = False):
        self.status_code = status_code
        self.outcome_unknown = outcome_unknown


@dataclass(frozen=True)
class _ClientState:
    api: client.CoreV1Api
    apps_api: client.AppsV1Api
    signature: tuple[str | None, str | None, str | None]


class KubernetesClientProvider:
    def __init__(self):
        self._lock = threading.RLock()
        self._state: _ClientState | None = None

    def _signature(self) -> tuple[str | None, str | None, str | None]:
        settings = get_settings()
        path = settings.kubeconfig or str(Path.home() / ".kube/config")
        if path:
            try:
                stat = Path(path).stat()
                return path, settings.k8s_context, f"{stat.st_mtime_ns}:{stat.st_size}"
            except OSError:
                return path, settings.k8s_context, None
        return None, settings.k8s_context, None

    @staticmethod
    def _load_config() -> None:
        settings = get_settings()
        if settings.kubeconfig or settings.k8s_context:
            config.load_kube_config(config_file=settings.kubeconfig, context=settings.k8s_context)
            return
        try:
            config.load_incluster_config()
        except config.ConfigException:
            config.load_kube_config(config_file=settings.kubeconfig)

    def get_api(self) -> client.CoreV1Api:
        with self._lock:
            signature = self._signature()
            if self._state is not None and self._state.signature == signature:
                return self._state.api
            return self._initialize(signature).api

    def get_apps_api(self) -> client.AppsV1Api:
        with self._lock:
            signature = self._signature()
            if self._state is not None and self._state.signature == signature:
                return self._state.apps_api
            return self._initialize(signature).apps_api

    def refresh(self) -> client.CoreV1Api:
        with self._lock:
            self._state = None
            api = self._initialize(self._signature()).api
            logger.info("Kubernetes client refreshed")
            return api

    def refresh_apps_api(self) -> client.AppsV1Api:
        with self._lock:
            self._state = None
            api = self._initialize(self._signature()).apps_api
            logger.info("Kubernetes client refreshed")
            return api

    def clear(self) -> None:
        with self._lock:
            self._state = None

    def _initialize(self, signature: tuple[str | None, str | None, str | None]) -> client.CoreV1Api:
        try:
            self._load_config()
            api = client.CoreV1Api()
            apps_api = client.AppsV1Api()
        except (config.ConfigException, OSError) as exc:
            self._state = None
            logger.error("Kubernetes client initialization failed (%s)", type(exc).__name__)
            raise KubernetesClientUnavailable from exc
        self._state = _ClientState(api=api, apps_api=apps_api, signature=self._signature())
        logger.info("Kubernetes client initialized; context=%s", signature[1] or "current")
        return self._state


kubernetes_client_provider = KubernetesClientProvider()


def _raise_kubernetes_request_error(exc: Exception) -> None:
    if isinstance(exc, ApiException) and isinstance(exc.status, int) and 400 <= exc.status < 600:
        raise KubernetesRequestError(exc.status, outcome_unknown=exc.status >= 500) from exc
    if isinstance(exc, (ApiException, HTTPError, OSError)):
        raise KubernetesRequestError(502, outcome_unknown=True) from exc


def _is_connection_failure(exc: Exception) -> bool:
    if isinstance(exc, (HTTPError, OSError)):
        return True
    return isinstance(exc, ApiException) and exc.status is None


def get_kubernetes_api() -> client.CoreV1Api:
    return kubernetes_client_provider.get_api()


def get_kubernetes_apps_api() -> client.AppsV1Api:
    return kubernetes_client_provider.get_apps_api()


def refresh_kubernetes_client() -> client.CoreV1Api:
    return kubernetes_client_provider.refresh()


def get_kubernetes_context() -> str | None:
    configured_context = get_settings().k8s_context
    if configured_context:
        return configured_context
    try:
        _, active_context = config.list_kube_config_contexts(config_file=get_settings().kubeconfig)
    except (config.ConfigException, OSError) as exc:
        logger.error("Kubernetes context lookup failed (%s)", type(exc).__name__)
        raise KubernetesClientUnavailable from exc
    return active_context.get("name") if active_context else None


def get_kubernetes_version() -> str:
    try:
        version = client.VersionApi().get_code()
    except config.ConfigException as exc:
        raise KubernetesClientUnavailable from exc
    except (ApiException, HTTPError, OSError) as exc:
        _raise_kubernetes_request_error(exc)
    return version.git_version or "unknown"


def call_kubernetes_api(call, *args, **kwargs):
    try:
        return call(*args, **kwargs)
    except (ApiException, HTTPError, OSError) as exc:
        bound_api = getattr(call, "__self__", None)
        if (
            _is_connection_failure(exc)
            and isinstance(bound_api, (client.CoreV1Api, client.AppsV1Api))
            and getattr(call, "__name__", "").startswith(("read_", "list_"))
        ):
            logger.warning("Kubernetes connection failed; refreshing client (%s)", type(exc).__name__)
            try:
                refreshed_api = (
                    kubernetes_client_provider.refresh_apps_api()
                    if isinstance(bound_api, client.AppsV1Api)
                    else kubernetes_client_provider.refresh()
                )
            except KubernetesClientUnavailable:
                raise
            retry_call = getattr(refreshed_api, call.__name__)
            try:
                return retry_call(*args, **kwargs)
            except (ApiException, HTTPError, OSError) as retry_exc:
                _raise_kubernetes_request_error(retry_exc)
        _raise_kubernetes_request_error(exc)
