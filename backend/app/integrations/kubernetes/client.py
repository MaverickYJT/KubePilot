from functools import lru_cache

from kubernetes import client, config
from kubernetes.client.exceptions import ApiException
from urllib3.exceptions import HTTPError

from app.core.config import get_settings


class KubernetesClientUnavailable(Exception):
    pass


class KubernetesRequestError(Exception):
    def __init__(self, status_code: int):
        self.status_code = status_code


def _raise_kubernetes_request_error(exc: Exception) -> None:
    if isinstance(exc, ApiException) and isinstance(exc.status, int) and 400 <= exc.status < 600:
        raise KubernetesRequestError(exc.status) from exc
    if isinstance(exc, (ApiException, HTTPError, OSError)):
        raise KubernetesRequestError(502) from exc


@lru_cache(maxsize=1)
def get_kubernetes_api() -> client.CoreV1Api:
    try:
        settings = get_settings()
        if settings.kubeconfig or settings.k8s_context:
            config.load_kube_config(config_file=settings.kubeconfig, context=settings.k8s_context)
        else:
            try:
                config.load_incluster_config()
            except config.ConfigException:
                config.load_kube_config(config_file=settings.kubeconfig)
        return client.CoreV1Api()
    except (config.ConfigException, OSError) as exc:
        raise KubernetesClientUnavailable from exc


def get_kubernetes_context() -> str | None:
    configured_context = get_settings().k8s_context
    if configured_context:
        return configured_context
    try:
        _, active_context = config.list_kube_config_contexts(config_file=get_settings().kubeconfig)
    except (config.ConfigException, OSError) as exc:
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
        _raise_kubernetes_request_error(exc)
