"""Admin auth checks against a running server. Usage:
TRACK_TOKEN=... ADMIN_PW=... python check_admin.py [base_url] [--throttle]
Needs the admin password already set (docker exec ... set-password). --throttle locks this IP out for 10 min
(restart the server afterwards)."""
import http.cookiejar, json, os, sys, threading, urllib.error, urllib.request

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
