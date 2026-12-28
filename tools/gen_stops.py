#!/usr/bin/env python3
"""
Erzeugt app/src/main/assets/stops.tsv aus den offenen Haltestellen-Daten der Wiener Linien
(Open Government Data, CC BY 4.0). Die App durchsucht diese Liste offline.

Aufruf:
  python3 tools/gen_stops.py              # lädt die CSVs von wienerlinien.at
  python3 tools/gen_stops.py ORDNER       # nimmt die CSVs aus ORDNER

Format (Tab-getrennt, UTF-8):
  S <Name> <Gemeinde> <Breite> <Länge>   eine Haltestelle (Gemeinde leer = Wien), WGS84
  P <RBL> <Linie> <Richtung>   ein Haltepunkt einer Linie, gehört zur Station darüber
"""
import csv
import io
import os
import re
import sys
import urllib.request
from collections import Counter, defaultdict

BASE = "https://www.wienerlinien.at/ogd_realtime/doku/ogd/"
FILES = ["haltepunkte", "fahrwegverlaeufe", "linien"]
OUT = os.path.join(os.path.dirname(__file__), "..", "app", "src", "main", "assets", "stops.tsv")


def load(name, folder):
    fname = f"wienerlinien-ogd-{name}.csv"
    if folder:
        with open(os.path.join(folder, fname), encoding="utf-8-sig") as f:
            text = f.read()
    else:
        req = urllib.request.Request(BASE + fname, headers={"User-Agent": "OeffiMonitor-Build"})
        with urllib.request.urlopen(req, timeout=60) as r:
            text = r.read().decode("utf-8-sig")
    rows = list(csv.DictReader(io.StringIO(text), delimiter=";"))
    if not rows:
        raise ValueError(f"Leere CSV-Datei: {fname}")
    return rows


def clean(s):
    t = " ".join((s or "").replace("\t", " ").split())
    # Richtungsmarker der Wiener Linien am Namensende entfernen: "Oper, Karlsplatz >", "Stadlau < >"
    return re.sub(r"(\s*[<>])+$", "", t)


def line_sort_key(line):
    # U1 < U6 < 1 < 2 < 13A < D < N25: zuerst U-Bahn, dann numerisch, dann Rest
    if line.startswith("U") and line[1:].isdigit():
        return (0, int(line[1:]), line)
    digits = "".join(c for c in line if c.isdigit())
    if digits and line[0].isdigit():
        return (1, int(digits), line)
    return (2, 0, line)


def main():
    folder = sys.argv[1] if len(sys.argv) > 1 else None
    stops, patterns_csv, lines_csv = (load(n, folder) for n in FILES)

    line_name = {r["LineID"]: clean(r["LineText"]) for r in lines_csv}
    stop = {r["StopID"]: r for r in stops}

    patterns = defaultdict(list)
    for r in patterns_csv:
        try:
            seq_no = int(r["StopSeqCount"])
        except (KeyError, ValueError):
            continue
        patterns[(r["LineID"], r["PatternID"], r["Direction"])].append((seq_no, r["StopID"]))

    # (RBL, Linie, Richtung) -> {Endhaltestelle: Länge des längsten Fahrwegs dorthin}
    ends = defaultdict(dict)
    for (line_id, _pat, direction), seq in patterns.items():
        seq.sort()
        ids = [s for _, s in seq]
        if len(ids) < 2 or line_id not in line_name:
            continue
        end = stop.get(ids[-1])
        if end is None:
            continue
        towards = clean(end["StopText"])
        # Sonder-Endpunkte wie "... U Ausstiegstelle 26A" -> "... U"
        cut = towards.lower().find(" ausstieg")
        if cut > 0:
            towards = towards[:cut]
        for rbl in ids[:-1]:  # an der Endstation fährt diese Fahrt nicht mehr ab
            if rbl not in stop:
                continue
            key = (rbl, line_name[line_id], direction)
            ends[key][towards] = max(ends[key].get(towards, 0), len(ids))

    # Haltepunkte nach Station (DIVA) gruppieren
    by_diva = defaultdict(list)
    for (rbl, line, _direction), targets in ends.items():
        own = clean(stop[rbl]["StopText"])
        # bis zu zwei Ziele, das des längsten Fahrwegs zuerst (z. B. Kurzführungen)
        names = [t for t, _ in sorted(targets.items(), key=lambda kv: -kv[1]) if t != own][:2]
        if not names:
            continue  # Richtung = eigene Station (Schleifen), wenig hilfreich
        by_diva[stop[rbl]["DIVA"]].append((rbl, line, " / ".join(names)))

    out = []
    for plats in by_diva.values():
        rbls = {p[0] for p in plats}
        name = Counter(clean(stop[r]["StopText"]) for r in rbls).most_common(1)[0][0]
        muni = Counter(clean(stop[r]["Municipality"]) for r in rbls).most_common(1)[0][0]
        if muni == "Wien":
            muni = ""
        uniq = sorted(set(plats), key=lambda p: (line_sort_key(p[1]), p[2], int(p[0]) if p[0].isdigit() else 0, p[0]))
        coords = []
        for r in rbls:
            try:
                coords.append((float(stop[r]["Latitude"]), float(stop[r]["Longitude"])))
            except (KeyError, ValueError):
                pass
        lat = f"{sum(c[0] for c in coords) / len(coords):.5f}" if coords else ""
        lon = f"{sum(c[1] for c in coords) / len(coords):.5f}" if coords else ""
        out.append((name, muni, uniq, lat, lon))

    if not out:
        raise ValueError("Keine Haltestellen erzeugt")

    out.sort(key=lambda s: (s[0].lower(), s[1]))
    os.makedirs(os.path.dirname(OUT), exist_ok=True)
    tmp_out = f"{OUT}.tmp"
    try:
        with open(tmp_out, "w", encoding="utf-8", newline="\n") as f:
            for name, muni, plats, lat, lon in out:
                f.write(f"S\t{name}\t{muni}\t{lat}\t{lon}\n")
                for rbl, line, towards in plats:
                    f.write(f"P\t{rbl}\t{line}\t{towards}\n")
        os.replace(tmp_out, OUT)
    except Exception:
        if os.path.exists(tmp_out):
            os.remove(tmp_out)
        raise
    print(f"{len(out)} Haltestellen, {sum(len(o[2]) for o in out)} Haltepunkte -> {os.path.normpath(OUT)}")


if __name__ == "__main__":
    main()
