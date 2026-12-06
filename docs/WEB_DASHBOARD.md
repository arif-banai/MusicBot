# Web dashboard

A small, password-protected web page served by the bot itself. It shows what the bot is doing and lets you
**restart** or **update** it from a browser, which is handy when the bot runs on a server you can no longer
log in to.

It is **off by default** and adds no dependencies (it uses the JDK's built-in HTTP server).

## What it shows

- Connection status, version, uptime, gateway ping, heap usage
- Every server the bot is in: voice channel, what is playing, and the queue
- Live log lines
- Update status, with a one-click **Update and restart**
- A **Restart bot** button

## Enable it

In `config.txt`:

```hocon
web {
  enabled = true
  host = "127.0.0.1"   # "0.0.0.0" to listen on every interface (see Security)
  port = 8080
  password = "a-long-random-password"
}
```

It only starts when `enabled = true` **and** a password is set. In Docker, prefer environment variables so the
password isn't stored in `config.txt`:

```yaml
environment:
  - CONFIG_FORCE_web_enabled=true
  - CONFIG_FORCE_web_host=0.0.0.0
  - CONFIG_FORCE_web_password=a-long-random-password
ports:
  - "100.x.y.z:8080:8080"   # publish on a private (e.g. Tailscale) address only
restart: unless-stopped
```

## Updating from the dashboard

The running bot can't overwrite its own jar, so an update is **staged** and the bot then exits so its launcher
restarts it into the new jar:

1. The bot reads the latest release of `web.update.repo` (default `arif-banai/MusicBot`) from GitHub.
2. It downloads the jar (from `github.com` / `githubusercontent.com` only) and verifies the SHA-256 that GitHub
   publishes for the asset. A release without a checksum is refused.
3. It saves the jar to `updates/app.jar` in the data volume and exits with code 75.
4. The Docker entrypoint starts `updates/app.jar` instead of the jar baked into the image.

**Rollback:** the entrypoint drops an `updates/booting` marker when it starts a staged jar, and the bot removes it
once it is connected to Discord. If the marker is still there at the next start, the staged jar never came up,
so it is moved to `updates/failed.jar` and the image's own jar is used. The dashboard shows a notice.

A staged jar that is older than the jar in a newly pulled image is ignored, so `docker compose pull` still works.

Requirements:

- Run the official Docker image (its entrypoint sets `JMUSICBOT_UPDATER=1`), with the data volume mounted at
  `/musicbot` and a restart policy such as `restart: unless-stopped`.
- Other installs (plain `java -jar`) still get the dashboard and restart button, but the Update button is disabled
  because nothing would start the staged jar. To support your own launcher, start the jar in `updates/app.jar`
  when present and set `JMUSICBOT_UPDATER=1`.

Set `web.update.enabled = false` to remove updating from the dashboard entirely.

## Security

Anyone with the password controls the bot, and the dashboard speaks plain HTTP.

- Keep `host = "127.0.0.1"` unless the port is only reachable over a VPN (Tailscale, WireGuard) or an HTTPS
  reverse proxy. Never publish it directly to the internet.
- Sign-in uses an `HttpOnly`, `SameSite=Strict` session cookie (12 hours). Five wrong passwords lock that IP out
  for a minute.
- State-changing requests need a custom header and a matching `Origin`, which blocks cross-site requests.
- Responses carry a strict Content-Security-Policy; the page renders all bot data as text.
- The dashboard never shows or edits your token or config values.
