#!/bin/sh
# smartd runs this when a disk looks bad (see README.md here). smartd fills in the SMARTD_… values.
. /etc/notified.env
body=$(jq -n --arg title "A disk is failing: ${SMARTD_DEVICE##*/}" --arg body "$SMARTD_MESSAGE" \
  '{title: $title, body: $body, level: "urgent"}')
# the key goes in through curl's standard input, so other users can't see it in the process list
printf 'header = "Authorization: Bearer %s"\n' "$KEY" | curl -K - -fsS -m 20 --retry 3 -o /dev/null "$SEND" --data-binary "$body"
