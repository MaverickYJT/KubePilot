#!/usr/bin/env bash
set -euo pipefail

kind create cluster --name kubepilot --config deploy/kind/cluster.yaml
