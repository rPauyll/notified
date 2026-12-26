#!/bin/sh
# Follows the README for the split setup in throwaway containers: manager and worker apart, then a message and a button.
set -e
cd "$(dirname "$0")/.."
export NOTIFIED_URL=http://192.0.2.1:8080 COMPOSE_PROJECT_NAME=notifiedsplit
cp config/notified.example.yaml config/notified.yaml
printf 'MEDIA_KEY=0123456789abcdef0123456789abcdef\nNOTIFIED_MANAGER=http://manager:8080\n' > .env
sed 's/"8080:8080"/"127.0.0.1:28080:8080"/; s/"8081:8081"/"127.0.0.1:28081:8081"/' compose.split.yml > compose.test.yml
C="docker compose -f compose.test.yml --profile manager --profile worker"
trap '$C down -v >/dev/null 2>&1; rm -f compose.test.yml .env config/notified.yaml' EXIT
docker build -q -t ghcr.io/rpauyll/notified:latest server; $C up -d manager 2>&1 | tail -1; sleep 1
$C exec -T manager notified add-worker garage | grep -o 'NOTIFIED_TOKEN=.*' >> .env
$C up -d --no-deps worker 2>&1 | tail -1; sleep 2
code=$($C exec -T manager notified pair | sed -n 's/.*Code *//p')
tok=$(wget -qO- --header 'Content-Type: application/json' --post-data "{\"code\":\"$code\",\"name\":\"t\"}" http://127.0.0.1:28080/v1/pair | sed 's/.*"token":"\([^"]*\).*/\1/')
wget -qO- --header 'Authorization: Bearer 0123456789abcdef0123456789abcdef' --post-data '{"title":"Hello","actions":["reboot"]}' http://127.0.0.1:28081/send
sleep 1; timeout 2 wget -qO- --header "Authorization: Bearer $tok" "http://127.0.0.1:28080/v1/stream?since=0" | grep -o '"title":"[^"]*"\|"app_name":"[^"]*"' || true
$C exec -T manager notified workers; sleep 5; $C ps --format '{{.Name}} {{.Status}}'
