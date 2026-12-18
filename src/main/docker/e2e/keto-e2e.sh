#!/usr/bin/env bash
# End-to-end check of the Ory stack with Keto and Oathkeeper: ManagementPortal built from this checkout, run once
# per authorization backend (token, shadow, keto) behind the Oathkeeper gateway. Compose project kauth-t9-impl,
# loopback ports 47090-47099, everything removed (down -v) on exit. Needs docker compose >= 2.24, node >= 20,
# a JDK 17 on the host (JAVA_HOME) and a SEP UI image: build it once with
#   docker build -t kauth-t9-sep-auth:local -f apps/auth/Dockerfile .   (in radar-self-enrolment-ui, branch feat/keto-authz-117)
# Usage: src/main/docker/e2e/keto-e2e.sh        env: E2E_SKIP_BUILD=1 reuses image kauth-t9-mp:local
set -euo pipefail
cd "$(dirname "$0")"
DOCKER_DIR=$(cd .. && pwd); ROOT=$(cd ../../../.. && pwd)
export COMPOSE_PROJECT_NAME=${E2E_PROJECT:-kauth-t9-impl}
case $COMPOSE_PROJECT_NAME in kauth-t9*) ;; *) echo "refusing to run: E2E_PROJECT must start with kauth-t9 (down -v removes the project)"; exit 2;; esac
if ! command -v node >/dev/null || ! command -v docker >/dev/null; then echo "node and docker are required"; exit 2; fi
docker image inspect kauth-t9-sep-auth:local >/dev/null 2>&1 || { echo "missing image kauth-t9-sep-auth:local: build it from radar-self-enrolment-ui (branch feat/keto-authz-117): docker build -t kauth-t9-sep-auth:local -f apps/auth/Dockerfile ."; exit 2; }
for P in 47090 47091 47092 47093 47094 47095 47096 47097; do
  nc -z 127.0.0.1 $P 2>/dev/null && { echo "port $P is already in use; stop what listens there (not touching other projects' containers)"; exit 2; }
done
# Random per run; nothing here is a real secret.
export KRATOS_WEBHOOK_API_KEY=$(openssl rand -hex 24) E2E_INTERNAL_API_KEY=k$(openssl rand -hex 16) E2E_ADMIN_PASSWORD=$(openssl rand -hex 12)Aa1

export E_PORT_GATEWAY=47090 E_PORT_KRATOS_ADMIN=47091 E_PORT_HYDRA_PUBLIC=47092 E_PORT_HYDRA_ADMIN=47093 E_PORT_SEP=47094 E_PORT_KETO_READ=47095 E_PORT_KETO_WRITE=47096
export E2E_PORT_GATEWAY=47090 E2E_PORT_KRATOS_ADMIN=47091 E2E_PORT_HYDRA_PUBLIC=47092 E2E_PORT_HYDRA_ADMIN=47093 E2E_PORT_SEP=47094
export E2E_STATE=$(mktemp) E2E_MP_CONTAINER=$COMPOSE_PROJECT_NAME-managementportal-1
dcc() { docker compose -f "$DOCKER_DIR/ory_stack.yml" -f "$DOCKER_DIR/e2e/docker-compose.e2e.yml" "$@" 2>&1 | { grep -v 'is obsolete' || true; }; }  # pipefail: a failing compose command fails the script
cleanup() { dcc down -v --remove-orphans >/dev/null; rm -f "$E2E_STATE"; }
trap cleanup EXIT
START=$SECONDS; FAIL=0

if [ -z "${E2E_SKIP_BUILD:-}" ]; then
  echo "== build war and image"
  (cd "$ROOT" && ./gradlew -q -Pprod bootWar -x webpack -x yarn_install)
  CTX=$(mktemp -d); cp Dockerfile "$CTX/"; cp "$ROOT"/build/libs/*-SNAPSHOT.war "$CTX/app.war" 2>/dev/null || cp "$(ls -t "$ROOT"/build/libs/*.war | head -1)" "$CTX/app.war"
  cp -r "$DOCKER_DIR/etc" "$CTX/etc"; docker build -q -t kauth-t9-mp:local "$CTX" >/dev/null; rm -rf "$CTX"
fi

wait_for() { for _ in $(seq 1 90); do [ "$(curl -s -o /dev/null -w '%{http_code}' -m 3 "$1")" = "$2" ] && return 0; sleep 2; done; echo "timeout waiting for $1"; return 1; }
echo "== start stack"
dcc down -v --remove-orphans >/dev/null
dcc up -d managementportal radar-self-enrolment-ui oathkeeper >/dev/null
wait_for "http://127.0.0.1:$E_PORT_GATEWAY/managementportal/api/projects" 401
wait_for "http://127.0.0.1:$E_PORT_SEP/api/health" 200
echo "== seed"; node keto-e2e.mjs seed

for B in token shadow keto; do
  echo "== backend $B"
  E2E_AUTHZ_BACKEND=$B dcc up -d --force-recreate managementportal >/dev/null
  wait_for "http://127.0.0.1:$E_PORT_GATEWAY/managementportal/api/projects" 401
  node keto-e2e.mjs run "$B" || FAIL=1
done
echo "== done in $((SECONDS-START))s, $([ $FAIL = 0 ] && echo GREEN || echo RED)"
exit $FAIL
