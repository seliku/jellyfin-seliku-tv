#!/usr/bin/env python3
"""
Seliku-Banner auf dem Server vorrechnen (alle 30 Minuten per Timer).

Für jeden Benutzer: Banner-Empfehlungen für die Startseite und für jede Film- bzw. Serien-Bibliothek, nach demselben
Verfahren wie die Apps (Sehverlauf-Genres, Favoriten, Sterne, «gefällt mir (nicht)», Ähnliches). Das Ergebnis liegt im
Jellyfin-Konto des Benutzers (DisplayPreferences «seliku-banner», Client «seliku»). TV, Handy und Web holen nur noch die
fertige Liste; fehlt sie oder ist sie zu alt, rechnen sie selbst wie bisher.

Schlüssel: /root/.jellyfin-token (Server-Skripte). Aufruf ohne Argumente; «-v» gibt die Auswahl aus.
"""
import json, random, sys, time, urllib.parse, urllib.request
from concurrent.futures import ThreadPoolExecutor
from datetime import datetime, timedelta, timezone

JF = "http://127.0.0.1:8096"
TOKEN = open("/root/.jellyfin-token").read().strip()
H = {"Authorization": f'MediaBrowser Token="{TOKEN}", Client="seliku-banner", Device="server", DeviceId="seliku-banner", Version="1"',
     "Content-Type": "application/json"}
ANZAHL = 6
SPERRE_STUNDEN = 12   # gerade Gezeigtes so lange auslassen (solange genug anderes da ist)
SPEZIAL = ["animation", "anime", "horror", "kinder", "familie", "family", "dokumentar", "documentary", "dokumentation", "reality", "musik", "music"]
LAUT = "-v" in sys.argv


def api(pfad, params=None, methode="GET", body=None):
    url = JF + pfad + ("?" + urllib.parse.urlencode({k: v for k, v in (params or {}).items() if v is not None}) if params else "")
    req = urllib.request.Request(url, method=methode, headers=H, data=json.dumps(body).encode() if body is not None else None)
    with urllib.request.urlopen(req, timeout=60) as r:
        t = r.read()
        return json.loads(t) if t else None


def items(uid, **p):
    p = {"userId": uid, "recursive": "true", **p}
    return api("/Items", p).get("Items", [])


def zeit(s):
    try:
        return datetime.strptime(s[:19], "%Y-%m-%dT%H:%M:%S").replace(tzinfo=timezone.utc)
    except Exception:
        return None


def praef(uid, pid):
    return api(f"/DisplayPreferences/{pid}", {"userId": uid, "client": "seliku"})


def fuer_benutzer(u):
    uid = u["Id"]
    pool = ThreadPoolExecutor(8)
    # Geschmack (wie SelikuDaten.genreAnteile / bannerEmpfehlungen)
    gesehen_f = pool.submit(items, uid, includeItemTypes="Movie,Episode", filters="IsPlayed", sortBy="DatePlayed",
                            sortOrder="Descending", fields="Genres", limit=300)
    bewertet_f = pool.submit(items, uid, includeItemTypes="Movie,Series", sortBy="DatePlayed,Random", sortOrder="Descending",
                             enableUserData="true", limit=400)
    favoriten_f = pool.submit(items, uid, includeItemTypes="Movie,Series", filters="IsFavorite", enableUserData="true", limit=100)
    geschmack_f = pool.submit(lambda: (praef(uid, "seliku-geschmack").get("CustomPrefs") or {}))
    views_f = pool.submit(lambda: api(f"/Users/{uid}/Views").get("Items", []))
    gesehen = gesehen_f.result()
    serien = list(dict.fromkeys(i["SeriesId"] for i in gesehen if i.get("SeriesId")))[:40]
    serien_genres = [g for i in (items(uid, ids=",".join(serien), fields="Genres") if serien else []) for g in i.get("Genres", [])]
    zaehler = {}
    for g in [g for i in gesehen for g in i.get("Genres", [])] + serien_genres:
        zaehler[g] = zaehler.get(g, 0) + 1
    summe = max(sum(zaehler.values()), 1)
    anteile = {g: n / summe for g, n in zaehler.items()}
    bewertet, favoriten, geschmack = bewertet_f.result(), favoriten_f.result(), geschmack_f.result()
    rating = lambda i: (i.get("UserData") or {}).get("Rating") or 0
    gemocht = list({i["Id"]: i for i in favoriten + [i for i in bewertet if rating(i) >= 8]}.values())
    nicht = set(x for x in geschmack.get("mag_nicht", "").split(",") if x) | {i["Id"] for i in bewertet if 1 <= rating(i) <= 4}

    def aehnlich(ids, je):
        fs = [pool.submit(lambda i=i: api(f"/Items/{i}/Similar", {"userId": uid, "limit": je, "fields": "Genres,Overview"}).get("Items", [])) for i in ids]
        out = []
        for f in fs:
            try: out += f.result()
            except Exception: pass
        return out
    aehnlich_gemocht = aehnlich([i["Id"] for i in random.sample(gemocht, min(6, len(gemocht)))], 15)
    aehnlich_gemocht_ids = {i["Id"] for i in aehnlich_gemocht}
    aehnlich_nicht_ids = {i["Id"] for i in aehnlich(random.sample(sorted(nicht), min(4, len(nicht))), 10)} - aehnlich_gemocht_ids

    alt = praef(uid, "seliku-banner")
    alt_prefs = alt.get("CustomPrefs") or {}
    jetzt = time.time()
    gezeigt = {}
    for e in alt_prefs.get("gezeigt", "").split(","):
        if ":" in e:
            i, t = e.split(":", 1)
            if t.isdigit() and jetzt - int(t) < SPERRE_STUNDEN * 3600: gezeigt[i] = int(t)

    def empfehlen(typen, parent=None):
        def abfrage(sort, grenze):
            return items(uid, parentId=parent, includeItemTypes=typen, filters="IsUnplayed", imageTypes="Backdrop", sortBy=sort,
                         sortOrder="Descending", fields="Genres", enableUserData="true", limit=grenze)
        basis = [x for f in [pool.submit(abfrage, s, g) for s, g in (("CommunityRating", 300), ("DateCreated", 80), ("Random", 80))] for x in f.result()]
        tl = typen.split(",")
        dazu = [i for i in aehnlich_gemocht if i.get("Type") in tl and not (i.get("UserData") or {}).get("Played") and i.get("BackdropImageTags")] if parent is None else []
        kandidaten = [i for i in {i["Id"]: i for i in basis + dazu}.values() if i["Id"] not in nicht and i["Id"] not in aehnlich_nicht_ids]
        vor30 = datetime.now(timezone.utc) - timedelta(days=30)
        anteil = lambda g: anteile.get(g, 0.0)
        gewertet = []
        for k in kandidaten:
            g = k.get("Genres") or []
            neu = (zeit(k.get("DateCreated") or "") or datetime.min.replace(tzinfo=timezone.utc)) > vor30
            bonus = (0.25 if k["Id"] in aehnlich_gemocht_ids else 0) + (0.05 if neu else 0)
            cr = k.get("CommunityRating") or 6
            if not anteile: gewertet.append((k, bonus + cr / 100)); continue
            if not g:
                if bonus > 0.2: gewertet.append((k, bonus))
                continue
            if bonus < 0.2 and any(any(s in x.lower() for s in SPEZIAL) and anteil(x) < 0.03 for x in g): continue
            treffer = sum(anteil(x) for x in g)
            fremd = sum(1 for x in g if anteil(x) < 0.02)
            if treffer <= 0 and bonus < 0.2: continue
            gewertet.append((k, treffer - 0.08 * fremd + cr / 100 + bonus))
        gewertet = [k for k, _ in sorted(gewertet, key=lambda x: -x[1])]
        frisch = [k for k in gewertet if k["Id"] not in gezeigt]
        if len(frisch) < ANZAHL: frisch = gewertet
        top = frisch[:40]
        random.shuffle(top)
        return [k["Id"] for k in top[:ANZAHL]]

    neu = {"start": ",".join(empfehlen("Movie,Series"))}
    for v in views_f.result():
        typ = {"movies": "Movie", "tvshows": "Series"}.get(v.get("CollectionType"))
        if typ: neu[f"bib-{v['Id']}"] = ",".join(empfehlen(typ, v["Id"]))
    pool.shutdown()
    for liste in neu.values():
        for i in liste.split(","):
            if i: gezeigt[i] = int(jetzt)
    neu["gezeigt"] = ",".join(f"{i}:{t}" for i, t in sorted(gezeigt.items(), key=lambda x: x[1])[-400:])
    neu["zeit"] = str(int(jetzt * 1000))
    alt["CustomPrefs"] = {**alt_prefs, **neu}
    alt.setdefault("Id", "seliku-banner"); alt.setdefault("Client", "seliku")
    api("/DisplayPreferences/seliku-banner", {"userId": uid, "client": "seliku"}, "POST", alt)
    return {k: v for k, v in neu.items() if k not in ("gezeigt",)}


def main():
    for u in api("/Users"):
        if (u.get("Policy") or {}).get("IsDisabled"): continue
        try:
            t = time.time()
            r = fuer_benutzer(u)
            if LAUT: print(u["Name"], f"{time.time() - t:.1f}s", {k: len(v.split(",")) if k != "zeit" else v for k, v in r.items()})
        except Exception as e:
            print(f"{u.get('Name')}: {e}", file=sys.stderr)


if __name__ == "__main__":
    main()
