# Notified

Clean notifications from your own server, with buttons that work.

A disk is dying, a backup failed, a service went down: your phone tells you in plain words. When there is something to do
about it, the notification has a button. You tap **Restart it**, it changes to "Restarted", and that's it: no login page,
no app to open.

<p>
  <img src="docs/alert.png" width="250" alt="A notification that a service is down, with buttons">
  <img src="docs/confirm.png" width="250" alt="The app asks before it restarts the whole server">
  <img src="docs/list.png" width="250" alt="The app's list: a failing disk, a failed backup, a service that was fixed">
</p>

- **Fast.** The phone keeps one connection to your server. No Google, no push company, no account.
- **Safe.** A button can only do what you wrote in your own config file.
- **Small.** One 20 MB container. Or split it, so your networks stay apart.
- **Calm.** An Android app in English and Hebrew, light and dark, with nothing technical on the screen.

[Install](#install) · [How it works](#how-it-works) · [Send something](#send-something) · [Ready-made examples](examples/README.md) · [Buttons](#buttons) · [Safety](#what-keeps-it-safe)

## Install

You need a machine with Docker that is always on (PC, mini server, Raspberry Pi 64-bit) and an Android phone (10 or newer).

**1. Start it.** One command:

```bash
docker run -d --name notified --restart unless-stopped -p 8080:8080 -p 8081:8081 -v notified:/data ghcr.io/rpauyll/notified
```

It makes its own config file, with one app called `home` and a random key.

**2. Get the Android app.** There is no ready-made one yet. Open `android/` in Android Studio, or run
`./gradlew assembleRelease` there and sign the APK with your own key.

**3. Connect the phone.** This shows a QR code. Use your server's address in place of `192.0.2.10`:

```bash
docker exec notified notified pair http://192.0.2.10:8080
```

Scan it in the app and allow the two things it asks for (showing notifications, and staying connected while the phone
sleeps). Then press **Send a test** in its settings.

**4. Send your first message.** The key is in the config file:

```bash
KEY=$(docker exec notified sed -n 's/^ *key: //p' /data/notified.yaml | head -1)
curl http://localhost:8081/send -H "Authorization: Bearer $KEY" -d '{"title": "Hello from my server"}'
```

**Away from home.** With an `http://192…` address, alerts arrive only while the phone is on your network (or your VPN), and
they travel unencrypted. To get them anywhere, put an https address in front of port **8080** (Caddy, Traefik, a Cloudflare
tunnel) and pair with that address. Notified sends a sign of life every 45 seconds, so the usual timeouts are fine.
Never make port **8081** public: that is where your apps send.

**Change the settings.** Add apps and buttons, check the file, restart:

```bash
docker exec -it notified vi /data/notified.yaml
docker exec notified notified check && docker restart notified
```

**Update.** `docker pull ghcr.io/rpauyll/notified`, `docker rm -f notified`, then the command from step 1 again. Phones,
messages and settings are in the volume `notified` and stay.

**Rather keep the settings in files?** Copy `.env.example` to `.env` and `config/notified.example.yaml` to
`config/notified.yaml`, change them, and run `docker compose up -d`.

## How it works

Notified doesn't check anything itself. It doesn't look at your disks or your backups, and it never reads the other
notifications on your phone. Something that already knows about the problem tells Notified, with one small web request:
the disk monitor, Proxmox, a script of yours, anything that can run `curl`.

```mermaid
sequenceDiagram
    participant A as Your script, disk monitor, Proxmox…
    participant N as Notified (your server)
    participant P as Your phone
    P->>N: opens one connection and keeps it open
    A->>N: "Jellyfin is down", button: restart (port 8081, with the app's key)
    N->>P: the message, over the open connection (port 8080)
    P->>N: you tap "Restart it"
    N->>A: does what your config file says for "restart"
    N->>P: "Restarted"
```

- **App to Notified:** a `POST` to port 8081 with that app's key. Notified stores the message and answers at once.
- **Notified to phone:** the phone calls the server, never the other way round, so your phone needs no open port. New messages
  come down that open connection straight away. If the phone was offline, it asks "what did I miss?" when it returns.
- **Phone to your app:** a tap goes back with a one-time ticket. Notified looks up the button in *your config file* and makes the
  web call or runs the program written there. The phone never sends a command, only "this button".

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

**[Ready-made examples](examples/README.md):** a failing disk (SMART), a Proxmox backup, and a watcher that fixes a service by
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
More options (`keep_open`, `expires`, `timeout`): [`config/notified.example.yaml`](config/notified.example.yaml).

In Docker, a `command` runs *inside the container*, where there is little to run. For programs on the machine itself, put a
worker there: see [the watcher example](examples/README.md#3-a-watcher-that-fixes-things-itself).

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

## Good to know

- Android keeps a small "Connected" notification while Notified runs. That is the price of not using Google's push service.
  You can hide it in Android's settings (the "Connection" category).
- Some phone makers stop apps anyway. If alerts come late, look for your phone on dontkillmyapp.com.
- There is no iPhone app. Apple only allows this through its own push service.
- If the server itself dies, nobody is left to tell you. For that, let a second machine watch the first one.

`docker exec notified notified help` lists every command.

## Working on it

`server/` is Go (`go test -race ./...`; your own image: `docker build -t ghcr.io/rpauyll/notified server`), `android/` is Kotlin
with Compose (`./gradlew testDebugUnitTest`). `hack/demo` has a pretend app to press buttons on.

License: [AGPL-3.0](LICENSE). The app's font is Rubik ([its license](android/FONT-LICENSE-Rubik.txt)).
