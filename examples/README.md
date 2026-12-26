# Examples

Something has to notice a problem before Notified can tell you about it. These three do. The scripts need `curl` and `jq`
(`apt install curl jq`).

**First, for examples 1 and 3:** copy [`notified.env`](notified.env) to `/etc/notified.env`, fill in your server's address and the
app's key, and run `chmod 600 /etc/notified.env`. The key is in Notified's config file. Best is one app per machine or
job, each with its own key; then the phone shows who is calling, and you can mute one without the others.

## 1. A failing disk (SMART)

Disks test themselves, and `smartd` (in the package `smartmontools`) reads the results. It can run a script when something is wrong.

```bash
apt install smartmontools
cp smart-disk.sh /usr/local/bin/ && chmod 755 /usr/local/bin/smart-disk.sh
```

Put this line in `/etc/smartd.conf` in place of the existing `DEVICESCAN` line. It watches every disk, runs a short self-test every
night at 2 and a long one on Saturdays at 3:

```
DEVICESCAN -a -s (S/../.././02|L/../../6/03) -m <nomailer> -M exec /usr/local/bin/smart-disk.sh
```

(`<nomailer>` is meant literally: it tells smartd to run the script and send no e-mail.)

Try it: add `-M test` to the end of that line and run `systemctl restart smartd`. You get one test message per disk. Then take `-M test`
out again and restart smartd once more.

## 2. A Proxmox backup

Proxmox can do this without a script (version 8.3 or newer). In the web page: **Datacenter → Notifications → Add → Webhook**.

| Field | Value |
|---|---|
| Endpoint name | `notified` |
| Method / URL | `POST` `http://192.0.2.10:8081/send` |
| Header | `Authorization` = `Bearer {{ secrets.key }}` |
| Header | `Content-Type` = `application/json` |
| Secret | `key` = the app's key |

Body:

```
{
  "title": "{{ escape title }}",
  "body": "{{ escape message }}",
  "level": "urgent"
}
```

Save it and press **Test**. Then decide when it is used: **Notification Matchers → Add**, choose `notified` as the target, and add two rules:
*Match severity: error* and *Match field: type = vzdump*. Now you only hear about backups that failed.

Want a silent "all went well" too? Make a second webhook with `"level": "quiet"` and a matcher for *severity: info*.

The body holds the first 2000 letters of the report. For a shorter message, write your own text there, for example
`"body": "Open Proxmox to see why."`.

## 3. A watcher that fixes things itself

[`watcher.sh`](watcher.sh) asks a service every minute if it is alive. If not, it restarts it. You get:

- a **silent** message when the restart fixed it, so you know it happened,
- an **urgent** one with a **Restart it** button when it didn't,
- a silent "works again" when it comes back.

**Without the button** it is just the script. Take `restart` out of its last line (`'[]'`), then:

```bash
cp watcher.sh /usr/local/bin/ && chmod 755 /usr/local/bin/watcher.sh
echo '* * * * * root /usr/local/bin/watcher.sh jellyfin http://127.0.0.1:8096/health' > /etc/cron.d/watcher
```

**With the button**, something on that machine has to do the restart. A container can't restart services of the machine it runs on, so
run a small Notified *worker* there, outside Docker. It is the same program:

```bash
docker exec notified notified add-worker media          # on the Notified server: prints NOTIFIED_TOKEN
docker cp notified:/usr/local/bin/notified .            # the program; copy it to /usr/local/bin on the watched machine
```

On the watched machine, `/etc/notified.env` (root only) now says (make the key with `openssl rand -hex 24`):

```
SEND=http://127.0.0.1:8081/send
KEY=a-new-random-key
NOTIFIED_MANAGER=http://192.0.2.10:8080
NOTIFIED_TOKEN=the-token-from-above
```

Then [`watcher.yaml`](watcher.yaml) goes to `/etc/notified.yaml`, [`notified-worker.service`](notified-worker.service) to
`/etc/systemd/system/`, and:

```bash
systemctl enable --now notified-worker
```

(If that machine is the Notified server itself, port 8081 is already taken. Use another port, like 8082, for
`NOTIFIED_APPS_LISTEN` in the service file and in `SEND`.)

This worker runs as root, because restarting services needs it. It can still only run what is in `/etc/notified.yaml`: here, restarting
that one service. Watching a second service? Give it its own app or button, with its name written out in the file. Don't let a
message fill in what root should restart.

## Your own

Anything that can make a web request can send: Home Assistant (`rest_command`), Uptime Kuma (webhook), a line at the end of a cron job:

```bash
my-job.sh || curl http://192.0.2.10:8081/send -H "Authorization: Bearer $KEY" -d '{"title": "my-job failed", "level": "urgent"}'
```
