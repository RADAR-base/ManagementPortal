#!/bin/bash
# Real-service e2e for the Kratos webhooks (task 6): Kratos v1.3.0 with the hooks committed in
# src/main/docker/ory_stack.yml, a real MP war (identityServer.internal=false), Postgres, and a
# fault-injecting proxy (proxy.py) between Kratos and MP. Compose project kauth-t6-test, ports 47250-47259.
# Prereqs: docker, python3 with `cryptography`, openssl, java; MP war built with the test keystore copied to
# src/main/resources/config/keystore.p12 (./gradlew bootWar). Sections: 1 statuses, 2 key, 3 binding, 4 failures (slow, ~10 min), 5 pairing.
# usage: run.sh <war> [sections...]   (default 1 2 3 5)
set -e
HERE=$(cd "$(dirname "$0")" && pwd); WAR=$1; shift; W=$(mktemp -d)
export KRATOS_WEBHOOK_API_KEY=$(openssl rand -hex 24); echo -n "$KRATOS_WEBHOOK_API_KEY" > $W/key
cleanup() { kill $PX $MP 2>/dev/null; docker compose -p kauth-t6-test -f "$HERE/compose.yml" down -v >/dev/null 2>&1; rm -rf $W; }
trap cleanup EXIT
docker compose -p kauth-t6-test -f "$HERE/compose.yml" up -d
python3 "$HERE/proxy.py" & PX=$!
env SPRING_PROFILES_ACTIVE=prod SPRING_DATASOURCE_URL=jdbc:postgresql://127.0.0.1:47250/managementportal SPRING_DATASOURCE_USERNAME=radarbase \
  SPRING_DATASOURCE_PASSWORD=radarbase MANAGEMENTPORTAL_COMMON_ADMINPASSWORD=admin MANAGEMENTPORTAL_FRONTEND_CLIENT_SECRET=secret \
  MANAGEMENTPORTAL_OAUTH_CLIENTS_FILE="$HERE/clients.csv" MANAGEMENTPORTAL_IDENTITYSERVER_INTERNAL=false MANAGEMENTPORTAL_AUTHSERVER_INTERNAL=true \
  SERVER_PORT=47251 MANAGEMENTPORTAL_IDENTITYSERVER_PUBLICURL=http://127.0.0.1:47252 MANAGEMENTPORTAL_IDENTITYSERVER_ADMINURL=http://127.0.0.1:47253 \
  MANAGEMENTPORTAL_IDENTITYSERVER_WEBHOOKAPIKEY=$KRATOS_WEBHOOK_API_KEY java -jar "$WAR" > $W/mp.log 2>&1 & MP=$!
until curl -sf localhost:47251/managementportal/management/health >/dev/null; do sleep 3; done
python3 "$HERE/kratos_webhook_e2e.py" $W/key $W/mp.log "${@:-1 2 3 5}"
