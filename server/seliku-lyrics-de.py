#!/usr/bin/env python3
"""
Liedtexte nachts vorübersetzen (Deutsch, für den Musikplayer der TV-App) und Übersetzungen gelöschter Lieder wegräumen.

Zuerst Lieder, die jemand schon gehört hat (zuletzt gehörte zuerst), dann der Rest. Höchstens GRENZE pro Nacht,
damit das Gemini-Gratiskontingent für das Übersetzen auf Abruf (Vermittler) reicht. Was fehlt, übersetzt der
Vermittler, sobald das Lied im Player läuft.
"""
import json
import os
import sys
import time
import urllib.parse
import urllib.request

os.environ.setdefault("STATE_DIRECTORY", "/var/lib/seliku-liedtexte")
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import seliku_lyrics_de as L  # noqa: E402

GRENZE = int(os.environ.get("GRENZE", "150"))
TOKEN = os.environ.get("JELLYFIN_API_KEY") or open("/root/.jellyfin-token").read().strip()
H = {"Authorization": f'MediaBrowser Token="{TOKEN}", Client="liedtexte", Device="claude", DeviceId="liedtexte-de", Version="1"'}


def jf(pfad, **q):
    url = L.JELLYFIN + pfad + ("?" + urllib.parse.urlencode(q) if q else "")
    with urllib.request.urlopen(urllib.request.Request(url, headers=H), timeout=120) as r:
        return json.loads(r.read())


def main():
    alle = [i["Id"] for i in jf("/Items", Recursive="true", IncludeItemTypes="Audio")["Items"]]
    gehoert = []
    for u in jf("/Users"):
        gehoert += [i["Id"] for i in jf(f"/Users/{u['Id']}/Items", Recursive="true", IncludeItemTypes="Audio",
                                          Filters="IsPlayed", SortBy="DatePlayed", SortOrder="Descending")["Items"]]
    reihe = list(dict.fromkeys(gehoert + alle))
    neu = deutsch = 0
    for item_id in reihe:
        if neu + deutsch >= GRENZE:
            break
        g = L.gespeichert(item_id)
        if g and not ("fehler" in g and time.time() - g["fehler"] > L.FEHLER_PAUSE):
            continue
        try:
            e = L.uebersetzen(item_id, TOKEN)
        except L.Kontingent:
            print("Gemini-Kontingent erschöpft, Schluss für heute")
            break
        if e.get("deutsch"):
            deutsch += 1
        elif "zeilen" in e:
            neu += 1
        time.sleep(7)  # Gratis-Kontingent: höchstens ~10 Anfragen pro Minute
    # Aufräumen: Übersetzungen von Liedern, die es nicht mehr gibt
    da = set(alle)
    weg = 0
    if len(da) > 100:  # Jellyfin hat wirklich geantwortet
        for d in os.listdir(L.ORDNER) if os.path.isdir(L.ORDNER) else []:
            if d.endswith(".json") and d[:-5] not in da:
                os.remove(os.path.join(L.ORDNER, d)); weg += 1
    fertig = len([d for d in os.listdir(L.ORDNER) if d.endswith(".json")]) if os.path.isdir(L.ORDNER) else 0
    print(f"{time.strftime('%F %T')} übersetzt: {neu}, schon deutsch: {deutsch}, weggeräumt: {weg}, gespeichert insgesamt: {fertig}")


if __name__ == "__main__":
    main()
