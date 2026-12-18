import asyncio, json, math, os, secrets, sqlite3, time
import xml.etree.ElementTree as ET
from pathlib import Path

from fastapi import FastAPI, Header, HTTPException, Request
from fastapi.responses import FileResponse, StreamingResponse
from pydantic import BaseModel

TOKEN = os.environ["TRACK_TOKEN"]
WEB = Path(os.environ.get("WEB_DIR", Path(__file__).parent.parent / "web"))
db = sqlite3.connect(os.environ.get("DB_PATH", "track.db"), check_same_thread=False)
db.executescript("""
CREATE TABLE IF NOT EXISTS trips(slug TEXT PRIMARY KEY, name TEXT, route TEXT, ended INTEGER DEFAULT 0);
CREATE TABLE IF NOT EXISTS points(slug TEXT, t REAL, lat REAL, lon REAL, speed REAL, mode TEXT,
  UNIQUE(slug, t));
""")
app = FastAPI()
routes = {}  # slug -> (pts, cum_m); shortcut: in-memory cache, fine for a few trips
subs = {}  # slug -> set of asyncio.Queue


def auth(x_token):
    if not secrets.compare_digest(x_token or "", TOKEN):
        raise HTTPException(401, "bad token")


def hav(a, b):
    p1, p2 = math.radians(a[0]), math.radians(b[0])
    h = math.sin((p2 - p1) / 2) ** 2 + math.cos(p1) * math.cos(p2) * math.sin(math.radians(b[1] - a[1]) / 2) ** 2
    return 12742000 * math.asin(math.sqrt(h))


def parse_gpx(data):
    pts = [(float(e.get("lat")), float(e.get("lon"))) for e in ET.fromstring(data).iter()
           if e.tag.rsplit("}", 1)[-1] in ("trkpt", "rtept")]
    if len(pts) < 2:
        raise HTTPException(400, "GPX needs at least 2 track/route points")
    return pts


def load_route(slug):
    if slug not in routes:
        row = db.execute("SELECT route FROM trips WHERE slug=?", (slug,)).fetchone()
        if not row:
            raise HTTPException(404, "no such trip")
        pts = json.loads(row[0])
        cum = [0.0]
        for a, b in zip(pts, pts[1:]):
            cum.append(cum[-1] + hav(a, b))
        routes[slug] = (pts, cum)
    return routes[slug]


def project(pts, cum, lat, lon):
    """Distance along route (m) of the nearest point on the polyline, and distance off it (m)."""
    k = math.cos(math.radians(lat))
    best = (1e18, 0.0)
    for i in range(len(pts) - 1):
        ax, ay = (pts[i][1] - lon) * k, pts[i][0] - lat
        bx, by = (pts[i + 1][1] - lon) * k, pts[i + 1][0] - lat
        dx, dy = bx - ax, by - ay
        L2 = dx * dx + dy * dy
        u = 0.0 if L2 == 0 else max(0.0, min(1.0, -(ax * dx + ay * dy) / L2))
        d2 = (ax + u * dx) ** 2 + (ay + u * dy) ** 2
        if d2 < best[0]:
            best = (d2, cum[i] + u * (cum[i + 1] - cum[i]))
    return best[1], math.sqrt(best[0]) * 111195


def state(slug):
    pts, cum = load_route(slug)
    ended = db.execute("SELECT ended FROM trips WHERE slug=?", (slug,)).fetchone()[0]
    total = cum[-1]
    s = {"total_km": total / 1000, "ended": bool(ended)}
    first = db.execute("SELECT t FROM points WHERE slug=? ORDER BY t LIMIT 1", (slug,)).fetchone()
    last2 = db.execute("SELECT t,lat,lon,speed FROM points WHERE slug=? ORDER BY t DESC LIMIT 2", (slug,)).fetchall()
    if not first or ended:  # a finished trip stops showing the position
        return s
    t, lat, lon, spd = last2[0]
    if spd is None and len(last2) == 2 and t > last2[1][0]:
        spd = hav((lat, lon), last2[1][1:3]) / (t - last2[1][0])
    done, off = project(pts, cum, lat, lon)
    el = t - first[0]
    avg = done / el * 3.6 if el > 60 else None  # overall average incl. stops
    s.update(lat=lat, lon=lon, t=t, speed_kmh=None if spd is None else spd * 3.6, avg_kmh=avg,
             done_km=done / 1000, remaining_km=(total - done) / 1000, off_route_m=off,
             eta=t + (total - done) / (avg / 3.6) if avg else None)
    return s


class Pt(BaseModel):
    t: float
    lat: float
    lon: float
    speed: float | None = None  # m/s


class Batch(BaseModel):
    points: list[Pt]


@app.post("/api/trips")
async def create_trip(request: Request, name: str = "", x_token: str = Header(None)):
    auth(x_token)
    pts = parse_gpx(await request.body())
    slug = secrets.token_urlsafe(12)
    db.execute("INSERT INTO trips(slug,name,route) VALUES(?,?,?)", (slug, name, json.dumps(pts)))
    db.commit()
    return {"slug": slug, "path": f"/t/{slug}"}


@app.post("/api/trips/{slug}/points")
async def add_points(slug: str, b: Batch, x_token: str = Header(None)):
    auth(x_token)
    load_route(slug)
    db.executemany("INSERT OR IGNORE INTO points(slug,t,lat,lon,speed) VALUES(?,?,?,?,?)",
                   [(slug, p.t, p.lat, p.lon, p.speed) for p in b.points])
    db.commit()
    s = state(slug)
    for q in subs.get(slug, ()):
        q.put_nowait(s)
    return {"ok": len(b.points)}


@app.post("/api/trips/{slug}/end")
async def end_trip(slug: str, x_token: str = Header(None)):
    auth(x_token)
    load_route(slug)
    db.execute("UPDATE trips SET ended=1 WHERE slug=?", (slug,))
    db.commit()
    s = state(slug)
    for q in subs.get(slug, ()):
        q.put_nowait(s)
    return s


@app.get("/api/trips/{slug}")
async def get_trip(slug: str):
    pts, cum = load_route(slug)
    step = max(1, len(pts) // 4000)  # thin the line for the browser; stats use the full route
    name = db.execute("SELECT name FROM trips WHERE slug=?", (slug,)).fetchone()[0]
    return {"name": name, "route": pts[::step] + ([pts[-1]] if (len(pts) - 1) % step else []), "state": state(slug)}


@app.get("/api/trips/{slug}/stream")
async def stream(slug: str):
    load_route(slug)
    q = asyncio.Queue()
    subs.setdefault(slug, set()).add(q)

    async def gen():
        try:
            yield f"data: {json.dumps(state(slug))}\n\n"
            while True:
                try:
                    yield f"data: {json.dumps(await asyncio.wait_for(q.get(), 15))}\n\n"
                except asyncio.TimeoutError:
                    yield ": ping\n\n"
        finally:
            subs[slug].discard(q)

    return StreamingResponse(gen(), media_type="text/event-stream",
                             headers={"Cache-Control": "no-cache", "X-Accel-Buffering": "no"})


@app.get("/t/{slug}")
async def page(slug: str):
    return FileResponse(WEB / "index.html")
