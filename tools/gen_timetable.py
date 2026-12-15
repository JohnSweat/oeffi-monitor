#!/usr/bin/env python3
"""
Erzeugt fahrplan.tsv.gz: die Fahrpläne (Plan-Abfahrtszeiten) aller Haltepunkte der Wiener Linien
für die nächsten Tage, aus den offenen GTFS-Daten der Wiener Linien (CC BY 4.0).

Die App lädt diese Datei täglich und zeigt daraus den „Busplan“ der gewählten Haltestellen.
Die Datei enthält ALLE Haltepunkte, damit beim Herunterladen nicht erkennbar ist, welche
Haltestellen am Gerät eingestellt sind.

Aufruf:
  python3 tools/gen_timetable.py AUSGABE [ORDNER]
    ORDNER mit gtfs.zip und den wienerlinien-ogd-*.csv; ohne ORDNER wird alles geladen.

Zuordnung GTFS → RBL: GTFS-Haltepunkte heißen „at:49:<DIVA-Rest>:0:<n>“ und kennen keine
RBL-Nummer. Zugeordnet wird über (Station, Linie, nächste Station), wie sie auch die
Fahrwegverläufe der Wiener Linien kennen; sonst über die kürzeste Entfernung.

Format (UTF-8, gzip):
  V 1
  D <JJJJMMTT> <JJJJMMTT> …         die Tage, Index 0, 1, …
  R <RBL> <Linie>                    ein Haltepunkt mit einer Linie
  T <Tagesindizes,kommagetrennt> <Minuten,kommagetrennt>
                                     Abfahrten an diesen Tagen, Minuten ab Mitternacht des
                                     Betriebstags (Werte ab 1440 = nach Mitternacht)
"""
import csv
import datetime as dt
import gzip
import io
import math
import os
import sys
import urllib.request
import zipfile
from collections import Counter, defaultdict

WL = "https://www.wienerlinien.at/ogd_realtime/doku/ogd/"
GTFS_URL = WL + "gtfs/gtfs.zip"
DAYS = 14
try:
    from zoneinfo import ZoneInfo
    VIENNA = ZoneInfo("Europe/Vienna")
except Exception:  # pragma: no cover
    VIENNA = dt.timezone(dt.timedelta(hours=1))


def fetch(url, target):
    req = urllib.request.Request(url, headers={"User-Agent": "OeffiMonitor-Build"})
    with urllib.request.urlopen(req, timeout=300) as r, open(target, "wb") as f:
        while True:
            chunk = r.read(1 << 20)
            if not chunk:
                break
            f.write(chunk)


def read_csv(path):
    with open(path, encoding="utf-8-sig", newline="") as f:
        return list(csv.DictReader(f, delimiter=";"))


def gtfs_rows(z, name):
    with z.open(name) as raw:
        yield from csv.DictReader(io.TextIOWrapper(raw, encoding="utf-8-sig", newline=""))


def minutes(t):
    try:
        h, m, _s = t.split(":")
        return int(h) * 60 + int(m)
    except ValueError:
        return None


def gtfs_diva(stop_id):
    # "at:49:1636:0:2" -> 60201636
    parts = stop_id.split(":")
    if len(parts) >= 3 and parts[1] == "49" and parts[2].isdigit():
        return str(60200000 + int(parts[2]))
    return None


def dist(a, b):
    # grobe Entfernung in Metern
    lat = math.radians((a[0] + b[0]) / 2)
    return math.hypot((a[0] - b[0]) * 111_000, (a[1] - b[1]) * 111_000 * math.cos(lat))


def main():
    out_path = sys.argv[1]
    folder = sys.argv[2] if len(sys.argv) > 2 else None
    if folder is None:
        folder = os.path.join(os.environ.get("RUNNER_TEMP", "/tmp"), "wl-gtfs")
        os.makedirs(folder, exist_ok=True)
        for n in ("haltepunkte", "fahrwegverlaeufe", "linien"):
            fetch(f"{WL}wienerlinien-ogd-{n}.csv", os.path.join(folder, f"wienerlinien-ogd-{n}.csv"))
        fetch(GTFS_URL, os.path.join(folder, "gtfs.zip"))

    # ---- Wiener-Linien-Stammdaten
    hp = {r["StopID"]: r for r in read_csv(os.path.join(folder, "wienerlinien-ogd-haltepunkte.csv"))}
    line_name = {r["LineID"]: r["LineText"].strip() for r in read_csv(os.path.join(folder, "wienerlinien-ogd-linien.csv"))}
    patterns = defaultdict(list)
    for r in read_csv(os.path.join(folder, "wienerlinien-ogd-fahrwegverlaeufe.csv")):
        patterns[(r["LineID"], r["PatternID"], r["Direction"])].append((int(r["StopSeqCount"]), r["StopID"]))

    def coords(rbl):
        try:
            return float(hp[rbl]["Latitude"]), float(hp[rbl]["Longitude"])
        except (KeyError, ValueError):
            return None

    key_to_rbl = defaultdict(set)          # (DIVA, Linie, nächste DIVA) -> RBLs
    rbls_by_diva_line = defaultdict(set)   # (DIVA, Linie) -> RBLs
    for (line_id, _p, _d), seq in patterns.items():
        line = line_name.get(line_id)
        if not line:
            continue
        ids = [s for _, s in sorted(seq) if s in hp]
        for a, b in zip(ids, ids[1:]):
            key_to_rbl[(hp[a]["DIVA"], line, hp[b]["DIVA"])].add(a)
            rbls_by_diva_line[(hp[a]["DIVA"], line)].add(a)

    # ---- GTFS
    z = zipfile.ZipFile(os.path.join(folder, "gtfs.zip"))
    gstops = {}
    for r in gtfs_rows(z, "stops.txt"):
        try:
            gstops[r["stop_id"]] = (float(r["stop_lat"]), float(r["stop_lon"]))
        except (KeyError, ValueError):
            pass
    route_line = {r["route_id"]: r.get("route_short_name", "").strip() for r in gtfs_rows(z, "routes.txt")}
    trips = {}
    for r in gtfs_rows(z, "trips.txt"):
        trips[r["trip_id"]] = (route_line.get(r["route_id"], ""), r["service_id"])

    # Betriebstage: ab heute (Wien) DAYS Tage
    today = dt.datetime.now(VIENNA).date()
    dates = [today + dt.timedelta(days=i) for i in range(DAYS)]
    active = [set() for _ in dates]
    names = set(z.namelist())
    feed_first, feed_last = None, None  # Gültigkeit laut Kalender, nur für die Diagnose

    def seen(d):
        nonlocal feed_first, feed_last
        feed_first = d if feed_first is None or d < feed_first else feed_first
        feed_last = d if feed_last is None or d > feed_last else feed_last

    if "calendar.txt" in names:
        wd = ["monday", "tuesday", "wednesday", "thursday", "friday", "saturday", "sunday"]
        for r in gtfs_rows(z, "calendar.txt"):
            start = dt.datetime.strptime(r["start_date"], "%Y%m%d").date()
            end = dt.datetime.strptime(r["end_date"], "%Y%m%d").date()
            seen(start)
            seen(end)
            for i, d in enumerate(dates):
                if start <= d <= end and r[wd[d.weekday()]] == "1":
                    active[i].add(r["service_id"])
    if "calendar_dates.txt" in names:
        idx = {d.strftime("%Y%m%d"): i for i, d in enumerate(dates)}
        for r in gtfs_rows(z, "calendar_dates.txt"):
            if r["exception_type"] == "1":
                try:
                    seen(dt.datetime.strptime(r["date"], "%Y%m%d").date())
                except ValueError:
                    pass
            i = idx.get(r["date"])
            if i is None:
                continue
            if r["exception_type"] == "1":
                active[i].add(r["service_id"])
            elif r["exception_type"] == "2":
                active[i].discard(r["service_id"])
    needed = set().union(*active)
    print(f"GTFS: {len(trips)} Fahrten, Kalender {feed_first} bis {feed_last}; "
          f"Betriebstage {dates[0]} bis {dates[-1]}, davon mit Verkehr: "
          f"{sum(1 for a in active if a)}")

    # Abfahrten je (GTFS-Haltepunkt, Linie, service_id)
    events = defaultdict(list)
    votes = defaultdict(Counter)  # (GTFS-Haltepunkt, Linie) -> Counter(RBL)

    def flush(trip_id, rows):
        info = trips.get(trip_id)
        if not info or not rows:
            return
        line, service = info
        rows.sort()
        for (_, sid, dep), nxt in zip(rows, rows[1:]):
            # letzte Haltestelle einer Fahrt: dort fährt sie nicht mehr ab
            d1, d2 = gtfs_diva(sid), gtfs_diva(nxt[1])
            if d1 and d2:
                for rbl in key_to_rbl.get((d1, line, d2), ()):
                    votes[(sid, line)][rbl] += 1
            if service in needed and dep is not None:
                events[(sid, line, service)].append(dep)

    cur, buf = None, []
    seen_trips = set()
    for r in gtfs_rows(z, "stop_times.txt"):
        tid = r["trip_id"]
        if tid != cur:
            flush(cur, buf)
            if cur is not None:
                seen_trips.add(cur)
            if tid in seen_trips:
                print(f"Warnung: stop_times nicht nach Fahrt sortiert ({tid})", file=sys.stderr)
            cur, buf = tid, []
        try:
            seq = int(r["stop_sequence"])
        except ValueError:
            continue
        buf.append((seq, r["stop_id"], minutes(r.get("departure_time") or r.get("arrival_time") or "")))
    flush(cur, buf)

    # GTFS-Haltepunkt + Linie -> RBL
    def resolve(sid, line):
        v = votes.get((sid, line))
        if v:
            return v.most_common(1)[0][0]
        d = gtfs_diva(sid)
        cands = rbls_by_diva_line.get((d, line), ()) if d else ()
        here = gstops.get(sid)
        best, best_d = None, 1e9
        for rbl in cands:
            c = coords(rbl)
            if here and c:
                dd = dist(here, c)
                if dd < best_d:
                    best, best_d = rbl, dd
        return best if best_d < 300 else None

    per_rbl = defaultdict(lambda: [set() for _ in dates])  # (RBL, Linie) -> je Tag Minuten
    unmatched = 0
    for (sid, line, service), mins in events.items():
        rbl = resolve(sid, line)
        if rbl is None:
            unmatched += len(mins)
            continue
        for i in range(len(dates)):
            if service in active[i]:
                per_rbl[(rbl, line)][i].update(mins)

    lines_out = 0
    with gzip.open(out_path, "wt", encoding="utf-8", newline="\n", compresslevel=9) as f:
        f.write("V\t1\n")
        f.write("D\t" + "\t".join(d.strftime("%Y%m%d") for d in dates) + "\n")
        for (rbl, line) in sorted(per_rbl, key=lambda k: (int(k[0]), k[1])):
            days = per_rbl[(rbl, line)]
            groups = defaultdict(list)
            for i, mins in enumerate(days):
                if mins:
                    groups[tuple(sorted(mins))].append(i)
            if not groups:
                continue
            f.write(f"R\t{rbl}\t{line}\n")
            for mins, idxs in groups.items():
                f.write("T\t" + ",".join(map(str, idxs)) + "\t" + ",".join(map(str, mins)) + "\n")
                lines_out += 1
    print(f"{len(per_rbl)} Haltepunkt/Linie-Paare, {lines_out} Fahrplanzeilen, "
          f"{unmatched} Abfahrten ohne RBL, {os.path.getsize(out_path) // 1024} KB -> {out_path}")
    if not per_rbl:
        # Exit-Code 3: die Daten der Wiener Linien enthalten für den Zeitraum keine Abfahrten
        # (z. B. alter Fahrplan abgelaufen, neuer noch nicht veröffentlicht). Der Workflow
        # behält dann die bisherige Datei; andere Fehler enden mit Code 1.
        print("Keine Fahrpläne erzeugt", file=sys.stderr)
        sys.exit(3)


if __name__ == "__main__":
    main()
