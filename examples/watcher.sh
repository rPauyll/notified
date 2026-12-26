#!/bin/sh
# Checks one service. When it doesn't answer: restarts it, then tells you how that went.
# Run it every minute from cron:  * * * * * root /usr/local/bin/watcher.sh jellyfin http://127.0.0.1:8096/health
service=$1 url=$2 down=/run/watcher-$1.down
. /etc/notified.env
exec 9>"/run/watcher-$service.lock" && flock -n 9 || exit 0 # the last check is still busy

alive() { curl -fsS -m 10 -o /dev/null "$url" 2>/dev/null; }
send() { # title, body, level, buttons
  message=$(jq -n --arg title "$1" --arg body "$2" --arg level "$3" --argjson actions "$4" \
    '{title: $title, body: $body, level: $level, actions: $actions}')
  # the key goes in through curl's standard input, so other users can't see it in the process list
  printf 'header = "Authorization: Bearer %s"\n' "$KEY" | curl -K - -fsS -m 20 -o /dev/null "$SEND" --data-binary "$message"
}

if alive; then
  [ -e "$down" ] && rm "$down" && send "$service works again" "" quiet '[]'
  exit 0
fi
[ -e "$down" ] && exit 0 # you already know

systemctl restart "$service"
for _ in 1 2 3 4 5 6; do
  sleep "${WAIT:-5}"
  alive && { send "$service stopped, and is fixed" "It was restarted and answers again." quiet '[]'; exit 0; }
done
send "$service is down" "Restarting it did not help." urgent '["restart"]' && touch "$down"
