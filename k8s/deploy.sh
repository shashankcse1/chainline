#!/usr/bin/env bash
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
IMAGE="${CHAINLINE_IMAGE:-chainline:0.1.0}"

if docker info >/dev/null 2>&1; then
  DOCKER=(docker)
else
  DOCKER=(sudo docker)
fi

KUBECTL=(kubectl)
if ! kubectl get nodes >/dev/null 2>&1 && command -v k3s >/dev/null 2>&1; then
  KUBECTL=(sudo k3s kubectl)
fi

"${DOCKER[@]}" build -t "$IMAGE" "$ROOT"

if command -v k3s >/dev/null 2>&1; then
  "${DOCKER[@]}" save "$IMAGE" | sudo k3s ctr images import -
fi

"${KUBECTL[@]}" apply -f "$ROOT/k8s/namespace.yaml"

if ! "${KUBECTL[@]}" -n chainline get secret chainline >/dev/null 2>&1; then
  "${KUBECTL[@]}" -n chainline create secret generic chainline \
    --from-literal=api-key="$(openssl rand -hex 32)"
fi

"${KUBECTL[@]}" apply -k "$ROOT/k8s"
"${KUBECTL[@]}" -n chainline rollout restart deployment/chainline
"${KUBECTL[@]}" -n chainline rollout status deployment/chainline --timeout=180s
