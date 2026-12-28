#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
ADMIN_CONTEXT="${KUBEPILOT_ADMIN_CONTEXT:-kind-kubepilot}"
OUTPUT_KUBECONFIG="${KUBEPILOT_KUBECONFIG:-$HOME/.kube/kubepilot-api.conf}"
TOKEN_DURATION="${KUBEPILOT_TOKEN_DURATION:-8h}"

kubectl --context "$ADMIN_CONTEXT" apply -f "$ROOT_DIR/deploy/rbac/kubepilot-api.yaml"

server="$(kubectl config view --raw --minify --context "$ADMIN_CONTEXT" -o jsonpath='{.clusters[0].cluster.server}')"
ca_data="$(kubectl config view --raw --minify --context "$ADMIN_CONTEXT" -o jsonpath='{.clusters[0].cluster.certificate-authority-data}')"
token="$(kubectl --context "$ADMIN_CONTEXT" -n kubepilot-system create token kubepilot-api --duration="$TOKEN_DURATION")"

mkdir -p "$(dirname "$OUTPUT_KUBECONFIG")"
OUTPUT_KUBECONFIG="$(realpath -m "$OUTPUT_KUBECONFIG")"
case "$OUTPUT_KUBECONFIG" in
  "$ROOT_DIR"/*) printf 'Refusing to write kubeconfig inside the repository.\n' >&2; exit 1 ;;
esac
chmod 700 "$(dirname "$OUTPUT_KUBECONFIG")"
tmp_dir="$(mktemp -d)"
trap 'rm -f "$tmp_dir/ca.crt" && rmdir "$tmp_dir"' EXIT
printf '%s' "$ca_data" | base64 -d > "$tmp_dir/ca.crt"
rm -f "$OUTPUT_KUBECONFIG"
kubectl --kubeconfig "$OUTPUT_KUBECONFIG" config set-cluster kubepilot \
  --server="$server" --certificate-authority="$tmp_dir/ca.crt" --embed-certs=true >/dev/null
kubectl --kubeconfig "$OUTPUT_KUBECONFIG" config set-credentials kubepilot-api --token="$token" >/dev/null
kubectl --kubeconfig "$OUTPUT_KUBECONFIG" config set-context kubepilot-api --cluster=kubepilot --user=kubepilot-api >/dev/null
kubectl --kubeconfig "$OUTPUT_KUBECONFIG" config use-context kubepilot-api >/dev/null
chmod 600 "$OUTPUT_KUBECONFIG"
rm -f "$tmp_dir/ca.crt"
rmdir "$tmp_dir"
trap - EXIT
unset token

can_i() {
  local verb="$1" resource="$2" namespace="$3" expected="$4"
  local args=(--kubeconfig "$OUTPUT_KUBECONFIG" auth can-i "$verb" "$resource")
  if [[ -n "$namespace" ]]; then args+=(--namespace "$namespace"); fi
  local actual
  actual="$(kubectl "${args[@]}" 2>/dev/null || true)"
  if [[ "$actual" != "$expected" ]]; then
    printf 'FAIL: can-i %s %s namespace=%s expected=%s got=%s\n' "$verb" "$resource" "${namespace:-cluster}" "$expected" "$actual" >&2
    exit 1
  fi
  printf 'PASS: can-i %s %s namespace=%s -> %s\n' "$verb" "$resource" "${namespace:-cluster}" "$actual"
}

can_i get deployments kubepilot yes
can_i create deployments kubepilot yes
can_i update deployments kubepilot yes
can_i delete deployments kubepilot yes
can_i get pods kubepilot yes
can_i get replicasets kubepilot yes
can_i get events kubepilot yes
can_i get nodes "" yes
can_i delete nodes "" no
can_i create clusterroles.rbac.authorization.k8s.io "" no
can_i update deployments default no

printf 'Restricted kubeconfig created at %s\n' "$OUTPUT_KUBECONFIG"
printf 'Token expires after %s; rerun this script to rotate it.\n' "$TOKEN_DURATION"
printf 'Set KUBECONFIG=%s and K8S_CONTEXT=kubepilot-api for the API process.\n' "$OUTPUT_KUBECONFIG"
