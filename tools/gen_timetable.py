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
Fahrwegverläufe der Wiener Linien kennen. Passen mehrere oder keiner, zählt die kürzeste Entfernung.

Format (UTF-8, gzip, Tab-getrennt):
  V	1
  D	<JJJJMMTT>	<JJJJMMTT> …       die Tage, Index 0, 1, …
  R	<RBL>	<Linie>                  ein Haltepunkt mit einer Linie
  T	<Tagesindizes,kommagetrennt>	<Minuten,kommagetrennt>
                                     Abfahrten an diesen Tagen, Minuten ab Mitternacht des
                                     Betriebstags (Werte ab 1440 = nach Mitternacht)
"""
import csv
import datetime as dt
import gzip
import io
import itertools
import math
import os
import sys
import urllib.request
import zipfile
from collections import Counter, defaultdict

WL = "https://www.wienerlinien.at/ogd_realtime/doku/ogd/"
GTFS_URL = WL + "gtfs/gtfs.zip"
DAYS = 14
MAX_FALLBACK_DIST_M = 300
METERS_PER_DEGREE_LAT = 111_000
VIENNA: dt.tzinfo
try:
    from zoneinfo import ZoneInfo, ZoneInfoNotFoundError
    VIENNA = ZoneInfo("Europe/Vienna")
except (ImportError, ZoneInfoNotFoundError):  # pragma: no cover
    VIENNA = dt.timezone(dt.timedelta(hours=1))


def fetch(url, target):
    tmp = f"{target}.tmp"
    req = urllib.request.Request(url, headers={"User-Agent": "OeffiMonitor-Build"})
    try:
        with urllib.request.urlopen(req, timeout=300) as r, open(tmp, "wb") as f:
            total = 0
            while True:
                chunk = r.read(1 << 20)
                if not chunk:
                    break
                f.write(chunk)
                total += len(chunk)
        if total == 0:
            raise ValueError(f"Leere Antwort von {url}")
        os.replace(tmp, target)
    except Exception:
        if os.path.exists(tmp):
            os.remove(tmp)
        raise


def read_csv(path):
    with open(path, encoding="utf-8-sig", newline="") as f:
        return list(csv.DictReader(f, delimiter=";"))


def gtfs_rows(z, name):
    with z.open(name) as raw:
        yield from csv.DictReader(io.TextIOWrapper(raw, encoding="utf-8-sig", newline=""))


def minutes(t):
    try:
        h, m, _s = t.split(":")
        hi, mi = int(h), int(m)
        if hi < 0 or mi < 0 or mi >= 60 or hi > 48:
            return None
        return hi * 60 + mi
    except (AttributeError, ValueError):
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
    return math.hypot(
        (a[0] - b[0]) * METERS_PER_DEGREE_LAT,
        (a[1] - b[1]) * METERS_PER_DEGREE_LAT * math.cos(lat),
    )


def nearest(here, cands, coords):
    """Nächstgelegener RBL aus [cands] samt Entfernung. Gleich weit: der mit der kleinsten Nummer,
    damit jeder Lauf dasselbe Ergebnis liefert. RBL ohne Koordinaten kommen zuletzt."""
    def rank(rbl):
        c = coords(rbl)
        return (dist(here, c) if here and c else math.inf, int(rbl) if rbl.isdigit() else math.inf, rbl)
    best = min(cands, key=rank, default=None)
    return best, (rank(best)[0] if best is not None else math.inf)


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
        try:
            seq_no = int(r["StopSeqCount"])
        except (KeyError, ValueError):
            continue
        patterns[(r["LineID"], r["PatternID"], r["Direction"])].append((seq_no, r["StopID"]))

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
        for a, b in itertools.pairwise(ids):
            key_to_rbl[(hp[a]["DIVA"], line, hp[b]["DIVA"])].add(a)
            rbls_by_diva_line[(hp[a]["DIVA"], line)].add(a)

    # ---- GTFS
    today = dt.datetime.now(VIENNA).date()
    dates = [today + dt.timedelta(days=i) for i in range(DAYS)]
    active = [set() for _ in dates]
    events = defaultdict(list)
    votes = defaultdict(Counter)  # (GTFS-Haltepunkt, Linie) -> Counter(RBL)

    with zipfile.ZipFile(os.path.join(folder, "gtfs.zip")) as z:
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

        names = set(z.namelist())
        feed_first, feed_last = None, None  # Gültigkeit laut Kalender, nur für die Diagnose

        def seen(d):
            nonlocal feed_first, feed_last
            feed_first = d if feed_first is None or d < feed_first else feed_first
            feed_last = d if feed_last is None or d > feed_last else feed_last

        if "calendar.txt" in names:
            wd = ["monday", "tuesday", "wednesday", "thursday", "friday", "saturday", "sunday"]
            for r in gtfs_rows(z, "calendar.txt"):
                try:
                    start = dt.datetime.strptime(r["start_date"], "%Y%m%d").date()
                    end = dt.datetime.strptime(r["end_date"], "%Y%m%d").date()
                except (KeyError, ValueError):
                    continue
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
        def flush(trip_id, rows):
            info = trips.get(trip_id)
            if not info or not rows:
                return
            line, service = info
            rows.sort(key=lambda x: x[0])
            for (_, sid, dep), nxt in itertools.pairwise(rows):
                # letzte Haltestelle einer Fahrt: dort fährt sie nicht mehr ab
                d1, d2 = gtfs_diva(sid), gtfs_diva(nxt[1])
                if d1 and d2:
                    for rbl in key_to_rbl.get((d1, line, d2), ()):
                        votes[(sid, line)][rbl] += 1
                if service in needed and dep is not None:
                    events[(sid, line, service)].append(dep)

        cur, buf = None, []
        seen_trips = set()
        is_unsorted = False
        for r in gtfs_rows(z, "stop_times.txt"):
            tid = r["trip_id"]
            if tid != cur:
                if cur is not None:
                    flush(cur, buf)
                    seen_trips.add(cur)
                if tid in seen_trips:
                    print(f"Warnung: stop_times nicht nach Fahrt sortiert ({tid}), gruppiere vollständig", file=sys.stderr)
                    is_unsorted = True
                    break
                cur, buf = tid, []
            try:
                seq = int(r["stop_sequence"])
            except (KeyError, ValueError):
                continue
            buf.append((seq, r["stop_id"], minutes(r.get("departure_time") or r.get("arrival_time") or "")))
        if not is_unsorted and cur is not None:
            flush(cur, buf)
        elif is_unsorted:
            events.clear()
            votes.clear()
            by_trip = defaultdict(list)
            for r in gtfs_rows(z, "stop_times.txt"):
                try:
                    seq = int(r["stop_sequence"])
                except (KeyError, ValueError):
                    continue
                by_trip[r["trip_id"]].append(
                    (seq, r["stop_id"], minutes(r.get("departure_time") or r.get("arrival_time") or ""))
                )
            for tid, rows in by_trip.items():
                flush(tid, rows)

    # GTFS-Haltepunkt + Linie -> RBL (mit Cache)
    resolved_cache = {}

    def resolve(sid, line):
        key = (sid, line)
        if key in resolved_cache:
            return resolved_cache[key]
        here = gstops.get(sid)
        v = votes.get(key)
        if v:
            # Oft fahren an einer Station mehrere Haltepunkte dieselbe Linie zur selben nächsten Station,
            # dann sind die Stimmen gleich verteilt und die Entfernung entscheidet
            most = max(v.values())
            res, _ = nearest(here, [rbl for rbl, n in v.items() if n == most], coords)
        else:
            d = gtfs_diva(sid)
            res, away = nearest(here, rbls_by_diva_line.get((d, line), ()) if d else (), coords)
            if away >= MAX_FALLBACK_DIST_M:
                res = None
        resolved_cache[key] = res
        return res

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

    if not per_rbl:
        # Exit-Code 3: die Daten der Wiener Linien enthalten für den Zeitraum keine Abfahrten
        # (z. B. alter Fahrplan abgelaufen, neuer noch nicht veröffentlicht). Der Workflow
        # behält dann die bisherige Datei; andere Fehler enden mit Code 1.
        print("Keine Fahrpläne erzeugt", file=sys.stderr)
        sys.exit(3)

    lines_out = 0
    tmp_out = f"{out_path}.tmp"
    try:
        with gzip.open(tmp_out, "wt", encoding="utf-8", newline="\n", compresslevel=9) as f:
            f.write("V\t1\n")
            f.write("D\t" + "\t".join(d.strftime("%Y%m%d") for d in dates) + "\n")
            for (rbl, line) in sorted(per_rbl, key=lambda k: (int(k[0]) if k[0].isdigit() else 0, k[0], k[1])):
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
        os.replace(tmp_out, out_path)
    except Exception:
        if os.path.exists(tmp_out):
            os.remove(tmp_out)
        raise
    print(f"{len(per_rbl)} Haltepunkt/Linie-Paare, {lines_out} Fahrplanzeilen, "
          f"{unmatched} Abfahrten ohne RBL, {os.path.getsize(out_path) // 1024} KB -> {out_path}")


if __name__ == "__main__":
    main()
