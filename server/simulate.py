"""Fake a drive along a GPX and assert the server's stats. Usage:
TRACK_TOKEN=... python simulate.py route.gpx [base_url] [kmh]
"""
import json, math, os, re, sys, time, urllib.request

gpx, base, kmh = sys.argv[1], (sys.argv[2] if len(sys.argv) > 2 else "http://localhost:8000"), float(sys.argv[3] if len(sys.argv) > 3 else 90)
hdr = {"X-Token": os.environ["TRACK_TOKEN"]}


def call(path, data=None, ctype="application/json"):
    r = urllib.request.Request(base + path, data=data, headers={**hdr, "Content-Type": ctype}, method="POST" if data is not None else "GET")
    return json.load(urllib.request.urlopen(r))


def hav(a, b):
    p1, p2 = math.radians(a[0]), math.radians(b[0])
    h = math.sin((p2 - p1) / 2) ** 2 + math.cos(p1) * math.cos(p2) * math.sin(math.radians(b[1] - a[1]) / 2) ** 2
    return 12742000 * math.asin(math.sqrt(h))


raw = open(gpx, "rb").read()
pts = [(float(a), float(b)) for a, b in re.findall(rb'<(?:trkpt|rtept)[^>]*lat="([^"]+)"[^>]*lon="([^"]+)"', raw)]
trip = call("/api/trips?name=sim", raw, "application/gpx+xml")
t0, d, batch = time.time() - 3600, 0.0, []
for i, p in enumerate(pts):
    d += hav(pts[i - 1], p) if i else 0
    batch.append({"t": t0 + d / (kmh / 3.6), "lat": p[0], "lon": p[1]})
for i in range(0, len(batch), 50):  # batches, like the phone's offline buffer
    call(f"/api/trips/{trip['slug']}/points", json.dumps({"points": batch[i:i + 50]}).encode())
s = call(f"/api/trips/{trip['slug']}")["state"]
print(trip["path"], s)
assert s["remaining_km"] < 0.05 and abs(s["done_km"] - s["total_km"]) < 0.05, s
assert abs(s["avg_kmh"] - kmh) < 1, s
call(f"/api/trips/{trip['slug']}/end", b"{}")
assert "lat" not in call(f"/api/trips/{trip['slug']}")["state"], "ended trip must hide position"
print("OK")
