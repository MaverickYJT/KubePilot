from concurrent.futures import ThreadPoolExecutor
from types import SimpleNamespace
from unittest.mock import Mock

import pytest
from kubernetes import client, config
from kubernetes.client.exceptions import ApiException

from app.integrations.kubernetes.client import (
    KubernetesClientProvider,
    KubernetesClientUnavailable,
    KubernetesRequestError,
    call_kubernetes_api,
)


def test_provider_initializes_and_reuses_client(monkeypatch):
    provider = KubernetesClientProvider()
    api = Mock()
    factory = Mock(return_value=api)
    monkeypatch.setattr(provider, "_load_config", Mock())
    monkeypatch.setattr("app.integrations.kubernetes.client.client.CoreV1Api", factory)

    assert provider.get_api() is api
    assert provider.get_api() is api
    factory.assert_called_once()


def test_provider_refresh_creates_new_client(monkeypatch):
    provider = KubernetesClientProvider()
    clients = [Mock(), Mock()]
    factory = Mock(side_effect=clients)
    monkeypatch.setattr(provider, "_load_config", Mock())
    monkeypatch.setattr("app.integrations.kubernetes.client.client.CoreV1Api", factory)

    assert provider.get_api() is clients[0]
    assert provider.refresh() is clients[1]
    assert factory.call_count == 2


def test_provider_reloads_when_kubeconfig_changes(monkeypatch, tmp_path):
    provider = KubernetesClientProvider()
    kubeconfig = tmp_path / "config"
    kubeconfig.write_text("first")
    settings = SimpleNamespace(kubeconfig=str(kubeconfig), k8s_context="kind-kubepilot")
    monkeypatch.setattr("app.integrations.kubernetes.client.get_settings", lambda: settings)
    factory = Mock(side_effect=[Mock(), Mock(), Mock()])
    monkeypatch.setattr(provider, "_load_config", Mock())
    monkeypatch.setattr("app.integrations.kubernetes.client.client.CoreV1Api", factory)

    first = provider.get_api()
    kubeconfig.write_text("second config")
    second = provider.get_api()
    settings.k8s_context = "other-context"
    third = provider.get_api()

    assert second is not first
    assert third is not second
    assert factory.call_count == 3


def test_provider_initialization_failure_clears_state(monkeypatch):
    provider = KubernetesClientProvider()
    monkeypatch.setattr(provider, "_load_config", Mock(side_effect=config.ConfigException("secret")))

    with pytest.raises(KubernetesClientUnavailable):
        provider.get_api()
    assert provider._state is None


def test_permission_error_does_not_refresh_client(monkeypatch):
    api = client.CoreV1Api()
    api.list_node = Mock(side_effect=ApiException(status=403, reason="forbidden"))
    refresh = Mock()
    monkeypatch.setattr("app.integrations.kubernetes.client.kubernetes_client_provider.refresh", refresh)

    with pytest.raises(KubernetesRequestError) as exc_info:
        call_kubernetes_api(api.list_node)

    assert exc_info.value.status_code == 403
    refresh.assert_not_called()


def test_provider_serializes_concurrent_initialization(monkeypatch):
    provider = KubernetesClientProvider()
    api = Mock()
    factory = Mock(return_value=api)
    monkeypatch.setattr(provider, "_load_config", Mock())
    monkeypatch.setattr("app.integrations.kubernetes.client.client.CoreV1Api", factory)

    with ThreadPoolExecutor(max_workers=12) as executor:
        results = list(executor.map(lambda _: provider.get_api(), range(24)))

    assert all(result is api for result in results)
    factory.assert_called_once()


def test_connection_failure_refreshes_once_and_retries(monkeypatch):
    class FailingApi(client.CoreV1Api):
        def list_node(self):
            raise ApiException(status=None, reason="connection refused")

    class RecoveredApi(client.CoreV1Api):
        def list_node(self):
            return "connected"

    failing = FailingApi()
    recovered = RecoveredApi()
    refresh = Mock(return_value=recovered)
    monkeypatch.setattr("app.integrations.kubernetes.client.kubernetes_client_provider.refresh", refresh)

    assert call_kubernetes_api(failing.list_node) == "connected"
    refresh.assert_called_once()


def test_connection_failure_does_not_retry_write(monkeypatch):
    class FailingAppsApi(client.AppsV1Api):
        def patch_namespaced_deployment(self, name, namespace, body):
            raise ApiException(status=None, reason="connection reset")

    api = FailingAppsApi()
    refresh = Mock()
    monkeypatch.setattr("app.integrations.kubernetes.client.kubernetes_client_provider.refresh_apps_api", refresh)

    with pytest.raises(KubernetesRequestError) as exc_info:
        call_kubernetes_api(api.patch_namespaced_deployment, name="web", namespace="kubepilot", body={})

    assert exc_info.value.status_code == 502
    refresh.assert_not_called()
