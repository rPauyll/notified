# Notified

Notifications from your own server to your Android phone, with buttons that fix the problem.

**Android only.** There is no iPhone app: Apple only allows this through its own push service.

<p>
  <img src="docs/alert.png" width="250" alt="A notification that a service is down, with buttons">
  <img src="docs/confirm.png" width="250" alt="The app asks before it restarts the whole server">
  <img src="docs/list.png" width="250" alt="The app's list: a failing disk, a failed backup, a service that was fixed">
</p>

## Why I built it

I used ntfy for alerts from my home server. I wanted cleaner notifications, with buttons that run commands I prepared
in advance.

**Example:** Jellyfin goes down at night. Your phone says "Jellyfin is down", with a **Restart it** button. You tap it, your server
restarts Jellyfin, and the notification changes to "Restarted".

## Install

You need a computer that is always on (the server) and a phone with Android 10 or newer.

### 1. Start the server (pick one)

**Docker**

```bash
docker run -d --name notified --restart unless-stopped -p 8080:8080 -p 8081:8081 -v notified:/data ghcr.io/rpauyll/notified
```

**Debian / Ubuntu** (on a Raspberry Pi or other ARM machine, write `arm64` in place of `amd64`)

```bash
curl -fLO https://github.com/rPauyll/notified/releases/latest/download/notified_amd64.deb && sudo apt install ./notified_amd64.deb
```

**Windows:** download **[notified.exe](https://github.com/rPauyll/notified/releases/latest/download/notified.exe)** and double-click it. Keep its
window open, and allow it on private networks if Windows asks.

### 2. Install the app

On your phone, download **[notified.apk](https://github.com/rPauyll/notified/releases/latest/download/notified.apk)** and open it.

### 3. Connect the phone

Run this on the server, with your server's address in place of `192.0.2.10`, and scan the QR code in the app:

| | |
|---|---|
| Docker | `docker exec notified notified pair http://192.0.2.10:8080` |
| Debian / Ubuntu | `sudo -u notified notified pair http://192.0.2.10:8080` |
| Windows | `.\notified.exe pair http://192.0.2.10:8080` (in a terminal, in the download folder) |

### 4. Send a message

The first start made a config file with a random key in it (see [Config](#config)). Use that key here:

```bash
curl http://192.0.2.10:8081/send -H "Authorization: Bearer YOUR-KEY" -d '{"title": "Hello from my server"}'
```

### Away from home: a tunnel

So far this works only on your own network. To get alerts anywhere, point a Cloudflare tunnel, Caddy or Traefik with an https
address at port **8080**, and pair the phone with that address.

**Never make port 8081 public.** That is where your own programs send messages.

## How it works

```mermaid
sequenceDiagram
    participant A as Your script
    participant N as Notified (your server)
    participant P as Your phone
    P->>N: opens one connection and keeps it open
    A->>N: "Jellyfin is down" (port 8081)
    N->>P: the message (port 8080)
    P->>N: you tap "Restart it"
    N->>A: does what your config says for "restart"
    N->>P: "Restarted"
```

1. Something of yours notices a problem and sends one web request. Notified doesn't check anything itself.
2. The phone already has a connection open to your server, so the message arrives right away. No Google, no account.
3. A tap sends back only "this button". What it does is written in your config file, never in the message.

[Ready-made examples](examples/README.md): a failing disk, a Proxmox backup, a service that is restarted by itself.

## Config

| | The file |
|---|---|
| Docker | `docker exec -it notified vi /data/notified.yaml` |
| Debian / Ubuntu | `/var/lib/notified/notified.yaml` |
| Windows | `%AppData%\Notified\notified.yaml` |

```yaml
apps:
  media:                         # a category
    name: Media server           # its name on the phone
    key: a-long-random-key-1     # whoever sends with this key lands in this category
    actions:
      restart:                   # a button
        label: Restart it
        done: Restarted
        http: {url: "http://192.0.2.10:9000/restart/jellyfin"}   # what the button calls
  backups:                       # another category, without buttons
    name: Backups
    key: a-long-random-key-2
```

**Categories:** each entry under `apps` is one, with its own name and key. You can mute each one in the app's settings.

**How loud:** each message chooses its own `level`: `urgent` (long vibration), `normal`, or `quiet` (no sound).

A message with a button:

```bash
curl http://192.0.2.10:8081/send -H "Authorization: Bearer a-long-random-key-1" \
  -d '{"title": "Jellyfin is down", "level": "urgent", "actions": ["restart"]}'
```

After a change, restart Notified: `docker restart notified`, `sudo systemctl restart notified`, or close and open the Windows program.

Pictures, "are you sure?" questions, running programs, separate networks and safety: [the full guide](docs/guide.md).

## Known issues

- Tested on an Android emulator so far, not for long on real phones. Scanning the QR code with a real camera is untested; you can type the code instead.
- Some phone makers stop apps in the background, and alerts then come late. Look up your phone on dontkillmyapp.com.
- Android always shows a small "Connected" notification. You can hide it in Android's settings.
- Every connected phone sees all messages and can press all buttons.
- Messages are stored unencrypted on your server, for 30 days.
- If the server itself goes down, nothing tells you.
- In Docker, a button can't run programs on the machine itself without [an extra step](examples/README.md#3-a-watcher-that-fixes-things-itself).
- On Windows it doesn't start by itself after a reboot, and Windows may warn that the program is unsigned.

Found another one? [Open an issue](https://github.com/rPauyll/notified/issues).

## Planned

No dates, in no fixed order:

- [ ] Longer testing on real phones
- [ ] Choose which categories each phone gets
- [ ] Start by itself on Windows
- [ ] An apt repository, so Linux updates come with `apt upgrade`
- [ ] A warning on the phone when the server stops answering

## Update

- **Docker:** `docker pull ghcr.io/rpauyll/notified && docker rm -f notified`, then the install command again. Your data stays.
- **Debian / Ubuntu:** the install command again.
- **Windows:** replace the `.exe`.
- **Phone:** the app tells you when there is a new version.

## License

[AGPL-3.0](LICENSE): free to use, change and share. If you share a changed version or run it as a service for others, share its source too. The
app's font is Rubik ([its license](android/FONT-LICENSE-Rubik.txt)).
