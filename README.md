# track-me

Live location sharing along a GPX route: Android app -> FastAPI server -> web map (speed, average, distance, ETA).

## Server (local)
    cd server && pip install -r requirements.txt
    TRACK_TOKEN=secret uvicorn main:app          # then, in another shell:
    TRACK_TOKEN=secret python simulate.py sample.gpx http://localhost:8000   # fake drive + assertions

## Trip
    # or "nova viagem" in the admin page
    curl -H "X-Token: $TRACK_TOKEN" -X POST --data-binary @route.gpx "https://DOMAIN/api/trips?name=Curitiba-Eunapolis"
    # -> {"slug": "...", "path": "/t/..."}  share https://DOMAIN/t/<slug>
    curl -H "X-Token: $TRACK_TOKEN" -X POST https://DOMAIN/api/trips/<slug>/end   # stops showing position

## Android
GitHub Actions (`android` workflow) builds `app-debug.apk` as an artifact. In the app set server URL, trip slug and token, then Start.
Fixes are queued on the phone and uploaded in batches when there is signal.

## Releases
Push a tag `vX.Y.Z` (or `vX.Y.Z-beta.N`) and the `release` workflow builds the APK, pushes a multi-arch image
(`ghcr.io/lucasandre22/track-me`, amd64 + arm64) and publishes a GitHub Release with the APK attached (tags with `-` are pre-releases).

    git tag v0.1.0-beta.2 && git push origin v0.1.0-beta.2

The APK is signed with a fixed key (secrets `KEYSTORE_B64`, `KEYSTORE_PASSWORD`), so updates install over the old version.
Builds from the `android` workflow use a throwaway key instead.
The package is private: on the server run `docker login ghcr.io` with a token that has `read:packages`.

## Deploy (OCI, Ubuntu)
Open ports 80/443 in the VCN security list **and** the instance iptables (Oracle images reject all but 22).

    cd deploy && cp .env.example .env   # set DOMAIN (A record -> server IP) and TRACK_TOKEN
    docker compose pull && docker compose up -d     # or: docker compose up -d --build to build locally
