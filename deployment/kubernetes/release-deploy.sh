#!/usr/bin/env bash
set -euo pipefail

IMAGE_REF="${1:?Usage: $0 <image-ref> [namespace]}"
NAMESPACE="${2:-ticketrush}"
RELEASE_ID="$(echo "${IMAGE_REF##*:}-$(date +%s)" | tr '[:upper:]._' '[:lower:]--' | cut -c1-48)"
JOB_NAME="ticketrush-migrate-${RELEASE_ID}"
SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"

echo "=== [Stage 1/5] Apply ConfigMap, Service, Ingress, HPA and verify Secrets ==="
kubectl apply -f "${SCRIPT_DIR}/namespace.yaml"
kubectl get secret ticketrush-secrets -n "${NAMESPACE}" >/dev/null
kubectl apply -f "${SCRIPT_DIR}/configmap.yaml"
kubectl apply -f "${SCRIPT_DIR}/service.yaml"
kubectl apply -f "${SCRIPT_DIR}/ingress.yaml"
kubectl apply -f "${SCRIPT_DIR}/hpa.yaml"
if [ -f "${SCRIPT_DIR}/network-policy.yaml" ]; then
  kubectl apply -f "${SCRIPT_DIR}/network-policy.yaml"
fi
if [ -d "${SCRIPT_DIR}/../monitoring" ]; then
  kubectl apply -f "${SCRIPT_DIR}/../monitoring/service-metrics.yaml"
  kubectl apply -f "${SCRIPT_DIR}/../monitoring/service-monitor.yaml" || true
fi

echo "=== [Stage 2/5] Run dedicated Flyway migration Job (${JOB_NAME}) with ${IMAGE_REF} ==="
sed -e "s/name: ticketrush-migrate/name: ${JOB_NAME}/" \
    -e "s|image: ghcr.io/ironmanforever-3000/ticketrush:.*|image: ${IMAGE_REF}|" \
    "${SCRIPT_DIR}/migration-job.yaml" | kubectl apply -f -

echo "=== [Stage 3/5] Wait for migration Job completion (stop release on failure) ==="
while true; do
  COMPLETE=$(kubectl get job "${JOB_NAME}" -n "${NAMESPACE}" -o jsonpath='{.status.conditions[?(@.type=="Complete")].status}' || true)
  FAILED=$(kubectl get job "${JOB_NAME}" -n "${NAMESPACE}" -o jsonpath='{.status.conditions[?(@.type=="Failed")].status}' || true)
  if [ "${COMPLETE}" = "True" ]; then
    echo "Migration Job ${JOB_NAME} succeeded."
    break
  fi
  if [ "${FAILED}" = "True" ]; then
    echo "ERROR: Migration Job ${JOB_NAME} FAILED — aborting deployment rollout."
    kubectl logs -n "${NAMESPACE}" "job/${JOB_NAME}" || true
    exit 1
  fi
  sleep 2
done

echo "=== [Stage 4/5] Roll out API and Worker Deployments to ${IMAGE_REF} ==="
kubectl apply -f "${SCRIPT_DIR}/deployment.yaml"
kubectl apply -f "${SCRIPT_DIR}/deployment-worker.yaml"
kubectl set image -n "${NAMESPACE}" deployment/ticketrush "ticketrush=${IMAGE_REF}"
kubectl set image -n "${NAMESPACE}" deployment/ticketrush-worker "ticketrush-worker=${IMAGE_REF}"
kubectl rollout status -n "${NAMESPACE}" deployment/ticketrush --timeout=180s
kubectl rollout status -n "${NAMESPACE}" deployment/ticketrush-worker --timeout=180s

echo "=== [Stage 5/5] Run in-cluster endpoint smoke test ==="
kubectl run "smoke-${RELEASE_ID}" -n "${NAMESPACE}" --rm --attach --restart=Never \
  --image=curlimages/curl:8.12.1 -- \
  sh -c 'set -e; curl -fsS http://ticketrush/livez; echo; curl -fsS http://ticketrush/readyz; echo; curl -fsSo /dev/null -w "events HTTP %{http_code}\n" http://ticketrush/api/v1/events'
echo "Release ${IMAGE_REF} completed cleanly."
