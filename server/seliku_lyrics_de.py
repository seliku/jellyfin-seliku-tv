"""
Deutsche Übersetzung der Liedtexte für den Musikplayer der TV-App (Teil des Seerr-Vermittlers).

GET /liedtext/<item-id>  (mit Jellyfin-Token)
  {"zeilen": [...]}   Übersetzung, Zeile für Zeile wie Jellyfins /Audio/<id>/Lyrics
  {"deutsch": true}   Text ist schon deutsch
  {"wird": true}      wird gerade übersetzt (in ein paar Sekunden noch einmal fragen)
  {"fehlt": true}     kein Text oder Übersetzung gerade nicht möglich

Übersetzt wird mit Gemini (Schlüssel als systemd-Credential gemini.key) und einmal pro Lied gespeichert
(STATE_DIRECTORY/<id>.json). Nächtlich übersetzt liedtexte-uebersetzen.py vor und räumt Übersetzungen
gelöschter Lieder weg.
"""
import json
import os
import re
import threading
import time
import urllib.error
import urllib.request

JELLYFIN = "http://127.0.0.1:8096"
ORDNER = os.environ.get("STATE_DIRECTORY", "/var/lib/seliku-liedtexte")
ID = re.compile(r"/liedtext/([0-9a-f]{32})")
MODELLE = ("gemini-flash-lite-latest", "gemini-flash-latest")  # Aliase: überleben Modellwechsel bei Google; Lite antwortet in 2–5 s
FEHLER_PAUSE = 7 * 86400  # nach einem Fehlschlag frühestens in 7 Tagen wieder versuchen

_laeuft: set[str] = set()
_sperre = threading.Lock()      # schützt _laeuft
_gemini = threading.Lock()      # nur eine Übersetzung gleichzeitig (Gratis-Kontingent)
_voll_bis = 0.0                 # Kontingent erschöpft: bis dann nicht mehr fragen


def _schluessel() -> str:
    d = os.environ.get("CREDENTIALS_DIRECTORY")
    pfad = os.path.join(d, "gemini.key") if d else "/etc/seliku-seerr/gemini.key"
    return open(pfad).read().strip()


def handles(path: str) -> bool:
    return path.split("?")[0].startswith("/liedtext/")


def _json(h, code, daten):
    b = json.dumps(daten, ensure_ascii=False).encode()
    h.send_response(code)
    h.send_header("Content-Type", "application/json; charset=utf-8")
    h.send_header("Content-Length", str(len(b)))
    h.end_headers()
    h.wfile.write(b)


def _datei(item_id: str) -> str:
    return os.path.join(ORDNER, item_id + ".json")


def gespeichert(item_id: str):
    try:
        return json.load(open(_datei(item_id)))
    except Exception:
        return None


def _zeilen(item_id: str, token: str):
    req = urllib.request.Request(f"{JELLYFIN}/Audio/{item_id}/Lyrics", headers={"Authorization": f'MediaBrowser Token="{token}"'})
    try:
        with urllib.request.urlopen(req, timeout=20) as r:
            return [(l.get("Text") or "") for l in json.loads(r.read()).get("Lyrics") or []]
    except urllib.error.HTTPError:
        return None


ANWEISUNG = (
    "Du übersetzt Liedtexte für Leute, die auf dem Fernseher mitlesen wollen, was gesungen wird. "
    "Übersetze den Text Zeile für Zeile ins Deutsche (Schweizer Schreibweise: ss statt ß), sinngemäss und natürlich, "
    "nicht wörtlich und ohne Reime erzwingen. Gib genau gleich viele Zeilen in derselben Reihenfolge zurück; "
    "leere Zeilen bleiben leer, Ausrufe wie «Oh» oder «La la la» bleiben, wie sie sind. "
    "Ist der Text schon überwiegend deutsch, setze deutsch=true und gib keine Zeilen zurück."
)
SCHEMA = {
    "type": "OBJECT",
    "properties": {"deutsch": {"type": "BOOLEAN"}, "zeilen": {"type": "ARRAY", "items": {"type": "STRING"}}},
    "required": ["deutsch", "zeilen"],
}


class Kontingent(Exception):
    """Gemini-Gratiskontingent erschöpft (429)."""


# Ohne Denkphase ist die Übersetzung in ein paar Sekunden da. Die Einstellung heisst je Modell anders; lehnt Google
# sie ab (400, z. B. nach einem Modellwechsel hinter dem Alias), wird ohne sie gefragt.
DENKEN = {"gemini-flash-latest": {"thinkingBudget": 0}, "gemini-flash-lite-latest": {"thinkingLevel": "minimal"}}


def _gemini_fragen(zeilen: list[str]) -> dict:
    inhalt = {
        "systemInstruction": {"parts": [{"text": ANWEISUNG}]},
        "contents": [{"role": "user", "parts": [{"text": json.dumps({"zeilen": zeilen}, ensure_ascii=False)}]}],
    }
    nur_kontingent = True
    for runde in range(2):
        for modell in MODELLE:
            for denken in (DENKEN.get(modell), None):
                cfg = {"temperature": 0.3, "responseMimeType": "application/json", "responseSchema": SCHEMA}
                if denken:
                    cfg["thinkingConfig"] = denken
                req = urllib.request.Request(
                    f"https://generativelanguage.googleapis.com/v1beta/models/{modell}:generateContent",
                    data=json.dumps({**inhalt, "generationConfig": cfg}).encode(),
                    headers={"Content-Type": "application/json", "x-goog-api-key": _schluessel()})
                try:
                    with urllib.request.urlopen(req, timeout=45) as r:
                        d = json.loads(r.read())
                    teile = d["candidates"][0]["content"]["parts"]
                    return json.loads("".join(t.get("text", "") for t in teile if not t.get("thought")))
                except urllib.error.HTTPError as e:
                    if e.code == 400 and denken:
                        continue          # ohne Denk-Einstellung noch einmal
                    if e.code in (429, 500, 503, 504):
                        nur_kontingent &= e.code == 429
                        break             # nächstes Modell
                    raise
        time.sleep(5)
    if nur_kontingent:
        raise Kontingent()
    raise RuntimeError("Gemini überlastet")


def uebersetzen(item_id: str, token: str, log=print) -> dict:
    """Übersetzt und speichert. Gibt das Gespeicherte zurück (oder {"fehlt": true})."""
    zeilen = _zeilen(item_id, token)
    if not zeilen or not any(z.strip() for z in zeilen):
        return {"fehlt": True}
    with _gemini:
        ergebnis = None
        for _ in range(2):
            try:
                a = _gemini_fragen(zeilen)
            except Kontingent:
                raise
            except Exception as e:
                log(f"Liedtext {item_id}: {e}")
                continue
            if a.get("deutsch"):
                ergebnis = {"deutsch": True}
                break
            z = [str(x) for x in (a.get("zeilen") or [])]
            if len(z) == len(zeilen):
                # leere Zeilen bleiben leer
                ergebnis = {"zeilen": [u if o.strip() else "" for o, u in zip(zeilen, z)], "anzahl": len(zeilen)}
                break
            log(f"Liedtext {item_id}: {len(z)} statt {len(zeilen)} Zeilen, noch einmal")
        if ergebnis is None:
            ergebnis = {"fehler": time.time()}
        ergebnis["quelle"] = len(zeilen)
        os.makedirs(ORDNER, exist_ok=True)
        tmp = _datei(item_id) + ".tmp"
        with open(tmp, "w", encoding="utf-8") as f:
            json.dump(ergebnis, f, ensure_ascii=False)
        os.replace(tmp, _datei(item_id))
        return ergebnis


def _antwort(g):
    if not g or "fehler" in g:
        return {"fehlt": True}
    return {"deutsch": True} if g.get("deutsch") else {"zeilen": g["zeilen"]}


def serve(h, token: str | None, signed_in: bool, log):
    m = ID.fullmatch(h.path.split("?")[0])
    if not m:
        return _json(h, 404, {"message": "not found"})
    if not signed_in or not token:
        return _json(h, 401, {"message": "Jellyfin sign-in missing"})
    item_id = m.group(1)
    g = gespeichert(item_id)
    if g is None:
        try:
            _schluessel()
        except OSError:
            return _json(h, 200, {"fehlt": True})  # ohne Gemini-Schlüssel keine Übersetzung
    if g and not ("fehler" in g and time.time() - g["fehler"] > FEHLER_PAUSE):
        return _json(h, 200, _antwort(g))
    if time.time() < _voll_bis:
        return _json(h, 200, {"fehlt": True})
    with _sperre:
        if item_id in _laeuft:
            return _json(h, 200, {"wird": True})
        _laeuft.add(item_id)

    def los():
        try:
            uebersetzen(item_id, token, log)
        except Kontingent:
            global _voll_bis
            _voll_bis = time.time() + 3600
            log(f"Liedtext {item_id}: Gemini-Kontingent erschöpft, eine Stunde Pause")
        except Exception as e:
            log(f"Liedtext {item_id}: {e}")
        finally:
            with _sperre:
                _laeuft.discard(item_id)

    threading.Thread(target=los, daemon=True).start()
    return _json(h, 200, {"wird": True})
