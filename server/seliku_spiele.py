"""
Spiele for the Seliku apps (section «Spiele»): which games the gaming PC offers and whether it is free.

GET /spiele  (Jellyfin token)  ->  {"rechner", "uuid", "zustand", "spieler", "spiele": [...]}
The apps start a game by handing rechner/uuid and the Sunshine app name to Moonlight.

The list comes from /etc/seliku-seerr/spiele.json, written by the bridge on the gaming PC (later) or by hand:
  {"rechner": "Spielerechner", "uuid": "", "zustand": "frei|besetzt|aus|unbekannt", "spieler": null,
   "nur_benutzer": ["name", ...]   (optional: only these accounts see the section, e.g. while testing),
   "spiele": [{"id", "name", "app", "plattform", "poster", "hero", "jahr", "pegi", "zuletzt", "text"}]}
Accounts with a Jellyfin age limit (Policy.MaxParentalRating, treated as age) only see games up to that PEGI.
"""
import json
import os
import threading
import time
import urllib.request

JELLYFIN = os.environ.get("JELLYFIN_URL", "http://127.0.0.1:8096")
FILE = "/etc/seliku-seerr/spiele.json"

_lock = threading.Lock()
_me: dict[str, tuple[dict, float]] = {}   # token -> (Users/Me, time)


def handles(path: str) -> bool:
    return path.split("?")[0] == "/spiele"


def _user(token: str) -> dict | None:
    with _lock:
        c = _me.get(token)
        if c and time.time() - c[1] < 600:
            return c[0]
    req = urllib.request.Request(f"{JELLYFIN}/Users/Me", headers={"Authorization": f'MediaBrowser Token="{token}"'})
    try:
        with urllib.request.urlopen(req, timeout=10) as r:
            me = json.load(r)
    except Exception:
        return None
    with _lock:
        _me[token] = (me, time.time())
    return me


def _json(h, code: int, data: dict):
    b = json.dumps(data, ensure_ascii=False).encode()
    h.send_response(code)
    h.send_header("Content-Type", "application/json; charset=utf-8")
    h.send_header("Content-Length", str(len(b)))
    h.end_headers()
    h.wfile.write(b)


def serve(h, token: str | None, log):
    me = _user(token) if token else None
    if not me:
        return _json(h, 401, {"message": "Jellyfin sign-in missing"})
    try:
        with open(FILE, encoding="utf-8") as f:
            d = json.load(f)
    except FileNotFoundError:
        return _json(h, 404, {"message": "no games"})
    except Exception as e:
        log(f"spiele.json unreadable: {e}")
        return _json(h, 500, {"message": "games list unreadable"})
    only = d.get("nur_benutzer")
    if only and me.get("Name") not in only:
        return _json(h, 404, {"message": "no games"})
    limit = (me.get("Policy") or {}).get("MaxParentalRating")
    games = [s for s in d.get("spiele", []) if s.get("app") and (limit is None or (s.get("pegi") or 0) <= limit)]
    if not games:
        return _json(h, 404, {"message": "no games"})
    _json(h, 200, {"rechner": d.get("rechner", ""), "uuid": d.get("uuid", ""), "zustand": d.get("zustand", "unbekannt"),
                   "spieler": d.get("spieler"), "spiele": games})
