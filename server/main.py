import asyncio, hashlib, json, math, os, secrets, sqlite3, time
import xml.etree.ElementTree as ET
from pathlib import Path

from fastapi import FastAPI, Header, HTTPException, Request
from fastapi.responses import FileResponse, JSONResponse, StreamingResponse
from pydantic import BaseModel, Field

TOKEN = os.environ["TRACK_TOKEN"]
WEB = Path(os.environ.get("WEB_DIR", Path(__file__).parent.parent / "web"))
db = sqlite3.connect(os.environ.get("DB_PATH", "track.db"), check_same_thread=False)
db.executescript("""
CREATE TABLE IF NOT EXISTS trips(slug TEXT PRIMARY KEY, name TEXT, route TEXT, ended INTEGER DEFAULT 0, icon TEXT DEFAULT 'car');
CREATE TABLE IF NOT EXISTS points(slug TEXT, t REAL, lat REAL, lon REAL, speed REAL, mode TEXT,
  UNIQUE(slug, t));
CREATE TABLE IF NOT EXISTS admin(id INTEGER PRIMARY KEY CHECK(id=1), salt TEXT, hash TEXT);
""")
if "icon" not in [r[1] for r in db.execute("PRAGMA table_info(trips)")]:  # DB created before icons existed
    db.execute("ALTER TABLE trips ADD COLUMN icon TEXT DEFAULT 'car'")
ICONS = {"car", "person", "bike", "pin"}
app = FastAPI()
routes = {}  # slug -> (pts, cum_m); shortcut: in-memory cache, fine for a few trips
subs = {}  # slug -> set of asyncio.Queue
sessions = {}  # sid -> (expiry, password hash it was issued for); in memory, so a restart just logs the admin out
fails = {}  # client ip -> recent failed-auth timestamps; shortcut: in-memory, one process only


def blocked(request):
    now = time.time()
    fails[request.client.host] = recent = [t for t in fails.get(request.client.host, []) if now - t < 600]
    if len(recent) >= 5:
        raise HTTPException(429, "too many failed attempts, try again in 10 minutes")


def fail(request, msg):
    fails[request.client.host].append(time.time())
    raise HTTPException(401, msg)


def auth(request, x_token):  # the Android app's shared secret
    blocked(request)
    if not secrets.compare_digest(x_token or "", TOKEN):
        fail(request, "bad token")


def pwhash(password, salt):
    return hashlib.scrypt(password.encode(), salt=salt, n=2**14, r=8, p=1).hex()


def set_password(password):
    salt = secrets.token_bytes(16)
    db.execute("INSERT OR REPLACE INTO admin(id,salt,hash) VALUES(1,?,?)", (salt.hex(), pwhash(password, salt)))
    db.commit()


def admin(request):
    """Valid session cookie issued for the *current* password; changing/resetting it logs every session out."""
    row = db.execute("SELECT hash FROM admin").fetchone()
    sess = sessions.get(request.cookies.get("sid"))
    if not (row and sess and sess[0] > time.time() and secrets.compare_digest(sess[1], row[0])):
        raise HTTPException(401, "login required")


def start_session(request, h):
    sid = secrets.token_urlsafe(32)
    sessions[sid] = (time.time() + 7 * 86400, h)
    for k in [k for k, v in sessions.items() if v[0] < time.time()]:
        del sessions[k]
    r = JSONResponse({"ok": True})
    r.set_cookie("sid", sid, max_age=7 * 86400, httponly=True, samesite="strict", secure=request.url.scheme == "https")
    return r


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
        pts = json.loads(row[0]) if row[0] else []  # no route = plain live tracking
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
    ended, icon = db.execute("SELECT ended,icon FROM trips WHERE slug=?", (slug,)).fetchone()
    total = cum[-1]
    s = {"kind": "route" if pts else "live", "icon": icon, "ended": bool(ended), "total_km": total / 1000 if pts else None}
    first = db.execute("SELECT t FROM points WHERE slug=? ORDER BY t LIMIT 1", (slug,)).fetchone()
    last2 = db.execute("SELECT t,lat,lon,speed FROM points WHERE slug=? ORDER BY t DESC LIMIT 2", (slug,)).fetchall()
    if not first or ended:  # a finished trip stops showing the position
        return s
    t, lat, lon, spd = last2[0]
    if spd is None and len(last2) == 2 and t > last2[1][0]:
        spd = hav((lat, lon), last2[1][1:3]) / (t - last2[1][0])
    s.update(lat=lat, lon=lon, t=t, speed_kmh=None if spd is None else spd * 3.6)
    if pts:
        done, off = project(pts, cum, lat, lon)
        el = t - first[0]
        avg = done / el * 3.6 if el > 60 else None  # overall average incl. stops
        s.update(avg_kmh=avg, done_km=done / 1000, remaining_km=(total - done) / 1000, off_route_m=off,
                 eta=t + (total - done) / (avg / 3.6) if avg else None)
    return s


class Pt(BaseModel):
    t: float
    lat: float
    lon: float
    speed: float | None = None  # m/s


class Batch(BaseModel):
    points: list[Pt]
    icon: str | None = None


class Login(BaseModel):
    password: str


class NewPassword(BaseModel):
    current: str
    new: str = Field(min_length=8)


@app.post("/api/admin/login")
async def login(b: Login, request: Request):
    blocked(request)
    row = db.execute("SELECT salt,hash FROM admin").fetchone()
    if not row:
        raise HTTPException(503, "admin password not set")
    if not secrets.compare_digest(pwhash(b.password, bytes.fromhex(row[0])), row[1]):
        fail(request, "wrong password")
    return start_session(request, row[1])


@app.post("/api/admin/logout")
async def logout(request: Request):
    sessions.pop(request.cookies.get("sid"), None)
    r = JSONResponse({"ok": True})
    r.delete_cookie("sid")
    return r


@app.post("/api/admin/password")
async def change_password(b: NewPassword, request: Request):
    admin(request)
    blocked(request)
    row = db.execute("SELECT salt,hash FROM admin").fetchone()
    if not secrets.compare_digest(pwhash(b.current, bytes.fromhex(row[0])), row[1]):
        fail(request, "wrong password")
    set_password(b.new)  # old sessions stop matching; hand this one a fresh session
    return start_session(request, db.execute("SELECT hash FROM admin").fetchone()[0])


@app.get("/api/trips")
async def list_trips(request: Request):
    admin(request)  # slugs are the secret links, so only the admin may list them
    out = [{"slug": slug, "name": name, "points": db.execute("SELECT COUNT(*) FROM points WHERE slug=?", (slug,)).fetchone()[0],
            **state(slug)} for slug, name in db.execute("SELECT slug,name FROM trips")]
    return sorted(out, key=lambda x: (x["ended"], -(x.get("t") or 0)))


@app.delete("/api/trips/{slug}")
async def delete_trip(slug: str, request: Request):
    admin(request)
    load_route(slug)  # 404 if unknown
    with db:
        db.execute("DELETE FROM points WHERE slug=?", (slug,))
        db.execute("DELETE FROM trips WHERE slug=?", (slug,))
    routes.pop(slug, None)
    for q in subs.pop(slug, ()):
        q.put_nowait(None)  # tells open viewer streams to stop
    return {"ok": True}


@app.post("/api/trips")
async def create_trip(request: Request, name: str = "", icon: str = "car", x_token: str = Header(None)):
    auth(request, x_token)
    if icon not in ICONS:
        raise HTTPException(400, "bad icon")
    body = await request.body()  # GPX = planned route; empty body = plain live tracking
    pts = parse_gpx(body) if body.strip() else None
    slug = secrets.token_urlsafe(12)
    db.execute("INSERT INTO trips(slug,name,route,icon) VALUES(?,?,?,?)", (slug, name, json.dumps(pts) if pts else None, icon))
    db.commit()
    return {"slug": slug, "path": f"/t/{slug}"}


@app.post("/api/trips/{slug}/points")
async def add_points(slug: str, b: Batch, request: Request, x_token: str = Header(None)):
    auth(request, x_token)
    load_route(slug)
    if b.icon in ICONS:
        db.execute("UPDATE trips SET icon=? WHERE slug=?", (b.icon, slug))
    db.executemany("INSERT OR IGNORE INTO points(slug,t,lat,lon,speed) VALUES(?,?,?,?,?)",
                   [(slug, p.t, p.lat, p.lon, p.speed) for p in b.points])
    db.commit()
    s = state(slug)
    for q in subs.get(slug, ()):
        q.put_nowait(s)
    return {"ok": len(b.points)}


@app.post("/api/trips/{slug}/end")
async def end_trip(slug: str, request: Request, x_token: str = Header(None)):
    auth(request, x_token)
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
    s = state(slug)
    trail = [] if s["ended"] or s["kind"] == "route" else [list(r) for r in db.execute(
        "SELECT lat,lon FROM (SELECT t,lat,lon FROM points WHERE slug=? ORDER BY t DESC LIMIT 500) ORDER BY t", (slug,))]
    return {"name": name, "trail": trail, "route": pts[::step] + ([pts[-1]] if (len(pts) - 1) % step else []), "state": s}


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
                    item = await asyncio.wait_for(q.get(), 15)
                except asyncio.TimeoutError:
                    yield ": ping\n\n"
                    continue
                if item is None:  # trip deleted
                    return
                yield f"data: {json.dumps(item)}\n\n"
        finally:
            subs.get(slug, set()).discard(q)

    return StreamingResponse(gen(), media_type="text/event-stream",
                             headers={"Cache-Control": "no-cache", "X-Accel-Buffering": "no"})


@app.get("/")
async def home():
    return FileResponse(WEB / "home.html")


@app.get("/t/{slug}")
async def page(slug: str):
    return FileResponse(WEB / "index.html")


if __name__ == "__main__":  # docker exec -it track-me python server/main.py set-password   (first set and any reset)
    import getpass, sys
    if sys.argv[1:] != ["set-password"]:
        sys.exit("usage: python server/main.py set-password")
    pw = getpass.getpass("New admin password (min 8 chars): ")
    if len(pw) < 8 or pw != getpass.getpass("Repeat: "):
        sys.exit("passwords differ or are shorter than 8 characters")
    set_password(pw)
    print("admin password set; every open admin session is now logged out")
