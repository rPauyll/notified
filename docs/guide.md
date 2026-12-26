# Notified: the full guide

Installing and the basics are in the [README](../README.md).

## Send something

```bash
curl http://192.0.2.10:8081/send -H "Authorization: Bearer $KEY" -d '{
  "title": "Jellyfin is down",
  "body": "Restarting it did not help.",
  "level": "urgent",
  "actions": ["restart"],
  "params": {"service": "jellyfin"}
}'
```

| Field | |
|---|---|
| `title` | the only one you must give |
| `body` | up to 2000 letters |
| `level` | `urgent` (long vibration), `normal`, or `quiet` (no sound) |
| `actions` | up to 3 buttons, by their name in the config |
| `params` | values for the `{{…}}` in those buttons |
| `image` | a JPEG, PNG or WebP, base64, up to 5 MB |
| `url` | a page the message can open |

If the phone part can't be reached, the message waits and is sent later (for up to a day).

**[Ready-made examples](../examples/README.md):** a failing disk (SMART), a Proxmox backup, and a watcher that fixes a service by
itself and only calls you when it can't.

## Buttons

Each app in the config file has its own key and its own buttons:

```yaml
apps:
  media:
    name: Media server             # shown on the phone
    key: ${MEDIA_KEY}              # from the environment, or write it here (at least 16 characters)
    actions:
      restart:                     # the name you send in "actions"
        label: Restart it          # the text on the button
        working: "Restarting…"
        done: Restarted
        http: {method: POST, url: "http://192.0.2.10:9000/restart/{{service}}"}     # {{service}} comes with the message
      reboot:
        label: Restart the server
        style: danger              # red
        confirm: "Restart the whole server?"      # the phone asks first
        command: [systemctl, reboot]              # a program, on the machine where the worker runs
```

A button does one thing: a web call (`http`) or a program (`command`). It counts as worked only on a 2xx answer or exit code 0; a
redirect to a login page is a failure. A web app can answer `{"message": "Restarted in 4 s"}` to choose what the phone shows.
More options (`keep_open`, `expires`, `timeout`): [`config/notified.example.yaml`](../config/notified.example.yaml).

In Docker, a `command` runs *inside the container*, where there is little to run. For programs on the machine itself, put a
worker there: see [the watcher example](../examples/README.md#3-a-watcher-that-fixes-things-itself).

## Two halves, for separate networks

`notified` alone does everything. When your apps live in a network that phones must not reach, run `notified manager` where phones
can get to it and one `notified worker` next to the apps (`compose.split.yml`). The worker calls the manager, so you never
open a port towards your apps.

```bash
docker compose -f compose.split.yml --profile manager up -d
docker compose -f compose.split.yml exec manager notified add-worker garage     # prints NOTIFIED_TOKEN
# on the other machine, with NOTIFIED_MANAGER, NOTIFIED_TOKEN and your keys in .env:
docker compose -f compose.split.yml --profile worker up -d
```

## What keeps it safe

- The worker makes a random one-time ticket for every button it sends out. A tap brings that ticket back. The worker runs
  it only if it made that ticket, for that button, it isn't used, and it isn't too old (2 hours, `expires:` changes it).
  So even a manager someone broke into can only press buttons you were shown, never invent a command.
- Values from a message can't change which machine is called, can't choose the program, and never pass through a shell.
- A tap the worker didn't pick up within 30 seconds is cancelled for good. If it's unclear whether something ran, the
  phone says "check it yourself" instead of guessing.
- Two people tapping at once: only one tap counts.
- Pairing codes work once, for 10 minutes. Phones and workers have their own tokens, stored only as hashes. Remove one
  with `notified remove-phone` or `notified remove-worker` and it is cut off within seconds.
- With "Unlock to answer" on (the default), buttons do nothing on a locked phone.

Everyone with a paired phone sees every message and can press every button. Messages are stored readable on your server
(30 days, pictures 7). Without https they also travel readable.
