# track-me

Android app sends phone GPS to a FastAPI + SQLite server; a web map shows it live, either along a planned GPX route or as plain tracking.
Setup, API, release and deploy steps are in [README.md](README.md). This file holds what the code does not show.
Host details and the current state of production are in `CLAUDE.local.md` (gitignored, only on Lucas's Mac).

**This repo is public.** Never commit tokens, passwords, the server address, session slugs or real location data.

## Principles

- Simple and fast, for both the app and the web page. Smallest complete change, no new dependencies.
- Server: one file (`server/main.py`), stdlib `sqlite3`, no ORM. Web: two static files, vanilla JS/CSS, no build step.
- Android: platform APIs only (no androidx, no Play Services). UI is built in code, no XML layouts.
- UI text is Portuguese (pt-BR); code, comments and docs are English.
- App and web share one look: cream paper, ink outlines, hard offset shadows, orange accent. Colors live in `Ui.kt` and in the CSS of each page.
- Known shortcuts are marked `shortcut: <limit>, <when to upgrade>`; `git grep shortcut:` lists them.

## Invariants (easy to break)

Server
- **Single process only.** Live streams, login sessions, failed-login counts and the route cache are in memory. Never add uvicorn workers.
- **Two separate credentials.** `TRACK_TOKEN` (`X-Token` header) is for the app: create, send points, end. The admin password (cookie) is for list and delete. Creating a trip accepts either.
- `create_trip` checks the admin session *before* `auth()`. The other order counts each admin upload as a failed login, and 5 failures lock the IP for 10 min.
- The slug is the secret share link, so only the admin may list trips.
- An ended or expired trip must never expose the position, path, stops or battery. `over()` is the one place that decides, using the server clock.
- Uploads to an ended/expired trip return 410, to a deleted one 404. The app stops itself on both.
- `UNIQUE(slug, t)` makes uploads safe to resend. The app relies on it to retry.
- New columns go in the `ALTER TABLE` loop at the top of `main.py`, so existing databases migrate at startup. Back up first.
- `server/Dockerfile` copies only `server/main.py` and `web/`. A new server file needs a new `COPY`.

Android
- `Filter.kt` is pure (no Android imports) so it runs as a JVM unit test. Put keep/drop/still decisions there, not in `TrackService`.
- Ask `LocationManager` for updates with **minimum distance 0**. With a distance set, Android goes silent while the phone is still and viewers see "sem sinal".
- Read each response to the end and do not call `disconnect()`: that is what reuses the TLS connection.
- The significant-motion sensor fires once; `listen()` re-arms it on each entry to still mode.
- At rest `gpsGapMs` is short on purpose, so network positions keep the heartbeat alive indoors where GPS drops.
- Android can kill the service. It resumes when the app is opened (`onResume`), not by itself.
- `checkUpdate()` offers the newest GitHub release to every phone, pre-releases included, taking its first asset. So keep the APK as the only asset. Builds without a version (`dev`) skip the check.

Web
- `trail` is a list of segments (the line breaks where signal was lost), not a flat list of points.
- `n > 1` in a live update means several points arrived together, so the page reloads the path instead of drawing a straight line.
- A still phone reports about every 5 min, so "sem sinal" thresholds must stay above that (now 6 min for green).

## Decisions already made by the user

- "Parar" in the app only stops sending. The last position stays visible until the time limit, or until the trip is ended or deleted.
- Location permission stays "while using the app"; no background-location permission, no restart at boot. Only the battery-optimization exemption is requested.
- Declined for now: setup by link, several people on one map, distance/arrival alerts, PWA.
- No attribution lines in commits. Commit as `Lucas Almeida` with the GitHub no-reply email (already set in the repo config).

## Checking a change

| Changed | Run |
|---|---|
| Server or web | `simulate.py` and `check_admin.py` against a local container (commands in the README), then look at both pages at phone width |
| Database columns | also start the new server on a copy of an older database |
| Android | push: the `android` workflow builds and runs the unit tests. There is no local Android SDK setup |
| Service, `Filter.kt` or app UI | also `gh workflow run screenshots.yml --ref <branch>`: an emulator checks still mode with injected positions (about 10 min) |

- `check_admin.py` makes failed logins on purpose. Running it twice within 10 min returns 429: restart the container, it is not a bug.
- `check_admin.py` changes the admin password and changes it back. Run it only against a local server.
- The emulator cannot show real battery use, indoor GPS loss or Android killing the app. Those need a real phone.
