"""Admin auth, expiry, path and battery checks against a running server. Usage:
TRACK_TOKEN=... ADMIN_PW=... python check_admin.py [base_url] [--throttle]
Needs the admin password already set (docker exec ... set-password). --throttle locks this IP out for 10 min
(restart the server afterwards)."""
import gzip, http.cookiejar, json, os, sys, threading, time, urllib.error, urllib.request

base = next((a for a in sys.argv[1:] if a.startswith("http")), "http://localhost:8010")
PW, TOKEN, PW2 = os.environ["ADMIN_PW"], os.environ["TRACK_TOKEN"], os.environ["ADMIN_PW"] + "-temp"


def client():
    return urllib.request.build_opener(urllib.request.HTTPCookieProcessor(http.cookiejar.CookieJar()))


def call(op, method, path, body=None, headers=None):
    r = urllib.request.Request(base + path, data=json.dumps(body).encode() if body is not None else None, method=method,
                               headers={"Content-Type": "application/json", **(headers or {})})
    try:
        with op.open(r, timeout=10) as x:
            return x.status, json.loads(x.read() or b"null")
    except urllib.error.HTTPError as e:
        return e.code, None


a, b = client(), client()
assert call(a, "GET", "/api/trips")[0] == 401, "list must need login"
assert call(a, "POST", "/api/admin/login", {"password": PW + "x"})[0] == 401
assert call(a, "POST", "/api/admin/login", {"password": PW})[0] == 200
assert call(b, "POST", "/api/admin/login", {"password": PW})[0] == 200  # second session
assert call(a, "GET", "/api/trips")[0] == 200

# a trip with a point and an open viewer stream, then delete it
tok = {"X-Token": TOKEN}
slug = call(client(), "POST", "/api/trips?name=check", headers=tok)[1]["slug"]
assert call(client(), "POST", f"/api/trips/{slug}/points", {"points": [{"t": 1.0, "lat": -25.4, "lon": -49.2}]}, tok)[0] == 200
stream, ended = urllib.request.urlopen(base + f"/api/trips/{slug}/stream", timeout=10), threading.Event()
stream.readline()
threading.Thread(target=lambda: (stream.read(), ended.set()), daemon=True).start()
assert call(client(), "DELETE", f"/api/trips/{slug}")[0] == 401, "delete must need login"
assert call(a, "DELETE", f"/api/trips/{slug}")[0] == 200
assert ended.wait(5), "open viewer stream must close after delete"
assert call(client(), "GET", f"/api/trips/{slug}")[0] == 404
assert call(a, "DELETE", f"/api/trips/{slug}")[0] == 404
assert slug not in [t["slug"] for t in call(a, "GET", "/api/trips")[1]]

# GPX upload with the admin session: never counted as a failed login; junk is a clean 400
def upload(data):
    try:
        with a.open(urllib.request.Request(base + "/api/trips?name=gpx", data=data, method="POST"), timeout=20) as x:
            return x.status, json.loads(x.read())["slug"]
    except urllib.error.HTTPError as e:
        return e.code, None


gpx = open(os.path.join(os.path.dirname(os.path.abspath(__file__)), "sample.gpx"), "rb").read()
made = [upload(gpx) for _ in range(7)]
assert all(c == 200 for c, _ in made), made
for bad in (b"not xml", b"<gpx/>", b'<gpx><trkpt lat="x" lon="1"/><trkpt/></gpx>'):
    assert upload(bad)[0] == 400, bad
with urllib.request.urlopen(urllib.request.Request(base + f"/api/trips/{made[0][1]}", headers={"Accept-Encoding": "gzip"})) as x:
    assert x.headers["Content-Encoding"] == "gzip" and len(json.loads(gzip.decompress(x.read()))["route"]) == 60
for _, m in made:
    assert call(a, "DELETE", f"/api/trips/{m}")[0] == 200


def new(q=""):
    return call(client(), "POST", "/api/trips?name=check" + q, headers=tok)[1]["slug"]


def send(slug, pts, **extra):
    return call(client(), "POST", f"/api/trips/{slug}/points", {"points": [dict(t=t, lat=la, lon=lo) for t, la, lo in pts], **extra}, tok)[0]


# battery, stop detection and the line broken where signal was lost (0.001 deg lat is about 111 m)
s = new()
assert send(s, [(0, -25.0, -49.0), (60, -25.01, -49.0)]) == 200  # old app: no battery field
assert call(client(), "GET", f"/api/trips/{s}")[1]["state"]["bat"] is None
assert send(s, [(60 + 60 * i, -25.02, -49.0) for i in range(1, 12)], bat=57, chg=True) == 200  # 10 min still
assert send(s, [(400, -25.03, -49.0)]) == 200  # one stray fix in the middle must not split the stop
assert send(s, [(780, -25.03, -49.0), (4000, -25.2, -49.0), (4060, -25.21, -49.0)]) == 200  # 54 min silent, 19 km on
assert send(s, [(4061, -25.21, -49.0)], bat=101) == 422
d = call(client(), "GET", f"/api/trips/{s}")[1]
assert (d["state"]["bat"], d["state"]["chg"]) == (57, True)
assert len(d["trail"]) == 2 and d["trail"][1] == [[-25.2, -49.0], [-25.21, -49.0]], d["trail"]
assert len(d["stops"]) == 1 and d["stops"][0][2:] == [120, 600], d["stops"]

# live updates still arrive one by one with gzip on offer
live = urllib.request.urlopen(urllib.request.Request(base + f"/api/trips/{s}/stream", headers={"Accept-Encoding": "gzip"}), timeout=5)
live.readline(), live.readline()
assert send(s, [(4100, -25.22, -49.0)]) == 200
assert json.loads(live.readline()[6:])["lat"] == -25.22
assert call(a, "DELETE", f"/api/trips/{s}")[0] == 200

# time limit: position hidden, uploads refused, open page told
assert call(client(), "POST", "/api/trips?hours=0", headers=tok)[0] == 422
s = new("&hours=0.0008")  # ~3 s
assert send(s, [(1, -25.0, -49.0)]) == 200
live = urllib.request.urlopen(base + f"/api/trips/{s}/stream", timeout=25)
assert not json.loads(live.readline()[6:])["ended"]
time.sleep(3.5)
d = call(client(), "GET", f"/api/trips/{s}")[1]
assert d["state"]["ended"] and "lat" not in d["state"] and not d["trail"] and not d["stops"], d
assert send(s, [(2, -25.0, -49.0)]) == 410
live.readline()
end = json.loads(live.readline()[6:])
assert end["ended"] and "lat" not in end, end
assert call(a, "DELETE", f"/api/trips/{s}")[0] == 200

# password change: wrong current fails, right one works, old fails, other sessions are logged out
assert call(a, "POST", "/api/admin/password", {"current": PW + "x", "new": PW2})[0] == 401
assert call(a, "POST", "/api/admin/password", {"current": PW, "new": "short"})[0] == 422
assert call(a, "POST", "/api/admin/password", {"current": PW, "new": PW2})[0] == 200
assert call(a, "GET", "/api/trips")[0] == 200, "changing session stays logged in"
assert call(b, "GET", "/api/trips")[0] == 401, "other sessions must be logged out"
assert call(client(), "POST", "/api/admin/login", {"password": PW})[0] == 401
assert call(a, "POST", "/api/admin/password", {"current": PW2, "new": PW})[0] == 200  # restore
assert call(a, "POST", "/api/admin/logout", {})[0] == 200
assert call(a, "GET", "/api/trips")[0] == 401
print("admin checks OK")

if "--throttle" in sys.argv:
    c = client()
    codes = [call(c, "POST", "/api/admin/login", {"password": "nope"})[0] for _ in range(7)]
    assert codes[-1] == 429 and 401 in codes, codes
    assert call(c, "POST", "/api/admin/login", {"password": PW})[0] == 429, "right password also blocked while locked out"
    print("throttle OK (restart the server to clear the lockout)")
