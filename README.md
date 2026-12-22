# track-me

Live location sharing. An Android app sends the phone's GPS to a small server, and anyone with the link follows it on a web map.

    Android app (Kotlin)  --HTTPS-->  FastAPI + SQLite  --live updates (SSE)-->  web map (Leaflet)

- **Plain tracking:** position, speed, path travelled, stops, phone battery.
- **Planned route (GPX):** also progress, distance left, average speed and ETA.
- **Links can expire** after 1 h or 8 h, or have no limit.
- **Offline:** the phone queues positions and sends them when signal returns.

Anyone with a link sees the whole path and every stop of 5 min or more, until the trip ends, expires or is deleted.

## Layout

| Path | What |
|---|---|
| `server/main.py` | The whole server: API, admin login, live stream, stats |
| `server/simulate.py`, `server/check_admin.py` | Checks that run against a live server |
| `web/index.html`, `web/home.html` | Map page (`/t/<slug>`) and admin page (`/`) |
| `android/` | The app. `TrackService.kt` sends, `Filter.kt` picks positions, `MainActivity.kt` and `Ui.kt` are the screen |
| `deploy/` | Docker Compose + Caddy (HTTPS) |
| `routes/` | Real GPX routes |
| `.github/workflows/` | `android` (build + unit tests), `release` (tag), `screenshots` (emulator, manual) |

## Run locally

Docker, from the repo root:

    echo "TRACK_TOKEN=some-secret" > .env          # gitignored
    docker build -f server/Dockerfile -t track-me .
    docker run -d --name track-me --env-file .env -p 8010:8000 -v track-me-data:/data track-me
    docker exec -it track-me python server/main.py set-password      # admin password, also resets it

Open http://localhost:8010 for the admin page. Without Docker (Python 3.12):

    cd server && pip install -r requirements.txt
    TRACK_TOKEN=some-secret uvicorn main:app --port 8010

| Variable | Default | |
|---|---|---|
| `TRACK_TOKEN` | required | Secret the app sends |
| `DB_PATH` | `track.db` (`/data/track.db` in Docker) | SQLite file; tables and new columns are created at startup |
| `WEB_DIR` | `../web` | Static pages |

Run a single server process: live streams and logins are kept in memory.

## Test

With the server above running:

    export TRACK_TOKEN=some-secret ADMIN_PW=your-admin-password
    python3 server/simulate.py server/sample.gpx http://localhost:8010 80    # fake drive, checks the stats
    python3 server/check_admin.py                                            # login, GPX upload, expiry, battery, stops

`check_admin.py` temporarily changes the admin password, so use it only on a local server.
It also makes failed logins: after 5 in 10 min the server answers 429, and restarting it clears that.

App unit tests run in the `android` workflow. For the emulator test and screenshots: `gh workflow run screenshots.yml --ref <branch>`.

## Use it

**Plain tracking:** in the app fill in the server (`https://…`) and token, leave the session empty, pick duration, icon and update mode, then *Iniciar*. The app creates the session and shows the link to share.

**With a route:** in the admin page choose *nova viagem*, give a name and a GPX file, then type the session code it shows into the app.

| Mode | GPS | Sends |
|---|---|---|
| Tempo real | every 3 s | every position |
| Padrão | every 10 s | every 10 m |
| Economia | every 60 s | every 50 m, in batches of 3 |

Standing still for 3 min slows GPS down to one position about every 5 min, until the phone moves again.
*Parar* only stops sending: the last position stays visible unless the link has a time limit.

## API

`token` = `X-Token` header, `admin` = login cookie, `link` = anyone who knows the slug.

| Request | Access | |
|---|---|---|
| `POST /api/trips?name=&icon=&hours=` | token or admin | Create. Body: GPX, or empty for plain tracking. `icon`: car, person, bike, pin. `hours`: time limit |
| `POST /api/trips/<slug>/points` | token | `{"points":[{"t","lat","lon","speed"}],"icon","bat","chg"}`; `t` in Unix seconds, `speed` in m/s, last three optional. 410 once over |
| `POST /api/trips/<slug>/end` | token | End it: the position is hidden for good |
| `GET /api/trips/<slug>` | link | Name, path, stops, route, current state |
| `GET /api/trips/<slug>/stream` | link | Live state (server-sent events) |
| `GET /api/trips` | admin | List |
| `DELETE /api/trips/<slug>` | admin | Delete with all its points |
| `POST /api/admin/login`, `/logout`, `/password` | | Password login, no username |

Example:

    curl -H "X-Token: $TRACK_TOKEN" --data-binary @route.gpx "https://DOMAIN/api/trips?name=My-trip"

## Release

Push a tag. The `release` workflow builds the APK and the server image (`ghcr.io/lucasandre22/track-me`, amd64 + arm64)
and publishes a GitHub Release with the APK attached. A tag with `-` becomes a pre-release.

    git tag v0.1.0-beta.3 && git push origin v0.1.0-beta.3

Released APKs are signed with one fixed key, so updates install over the old version. It comes from the repository secrets
`KEYSTORE_B64` and `KEYSTORE_PASSWORD`. GitHub cannot show them again: keep a backup, because losing the key means every phone must uninstall first.
When opened, the app asks GitHub for the newest release (pre-releases included) and offers the download if it is not the installed version.
APKs from the `android` workflow use a throwaway key and are only for testing.
Versions up to beta.2 did not have the fixed key and need one uninstall, which clears the server, token and session code.

## Deploy

Needs a Linux machine with Docker and a domain pointing to it. Only port 443 is used, also for the certificate.

    cd deploy && cp .env.example .env        # set DOMAIN and TRACK_TOKEN
    docker compose up -d                     # published image; add --build to build this checkout instead
    docker compose exec server python server/main.py set-password

On Oracle Cloud open 443 in the VCN security list **and** in the instance's iptables. Without a domain, `<ip-with-dashes>.sslip.io` works.

Back up the database before updating:

    docker compose exec server python -c "import sqlite3; sqlite3.connect('/data/track.db').backup(sqlite3.connect('/data/backup.db'))"
    docker compose cp server:/data/backup.db .
