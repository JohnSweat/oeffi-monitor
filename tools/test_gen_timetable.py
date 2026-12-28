"""Prüft gen_timetable.py mit einem erfundenen Netz. Aufruf: python3 -m unittest discover tools"""
import contextlib
import datetime as dt
import gzip
import io
import os
import sys
import tempfile
import unittest
import zipfile
from unittest import mock

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import gen_timetable  # noqa: E402


class GleichstandTest(unittest.TestCase):
    """An Station 1 fahren zwei Haltepunkte (RBL 10 und 11) Linie 99A zur selben nächsten Station."""

    def rbl_for_stop(self, lat10, lat11):
        """RBL, dem die Abfahrten des GTFS-Haltepunkts bei 48.2000 zugeordnet werden."""
        day = dt.datetime.now(gen_timetable.VIENNA).strftime("%Y%m%d")
        with tempfile.TemporaryDirectory() as d:
            def write(name, text):
                with open(os.path.join(d, name), "w", encoding="utf-8") as f:
                    f.write(text)
            write("wienerlinien-ogd-haltepunkte.csv",
                  "StopID;DIVA;StopText;Longitude;Latitude\n"
                  f"10;60200001;Eins;16.4;{lat10}\n11;60200001;Eins;16.4;{lat11}\n20;60200002;Zwei;16.41;48.21\n")
            write("wienerlinien-ogd-linien.csv", "LineID;LineText\n1;99A\n")
            write("wienerlinien-ogd-fahrwegverlaeufe.csv",
                  "LineID;PatternID;StopSeqCount;StopID;Direction\n1;1;1;10;1\n1;1;2;20;1\n1;2;1;11;1\n1;2;2;20;1\n")
            with zipfile.ZipFile(os.path.join(d, "gtfs.zip"), "w") as z:
                z.writestr("stops.txt", "stop_id,stop_lat,stop_lon\nat:49:1:0:1,48.2000,16.4\nat:49:2:0:1,48.21,16.41\n")
                z.writestr("routes.txt", "route_id,route_short_name\nr,99A\n")
                z.writestr("trips.txt", "route_id,service_id,trip_id\nr,s,t\n")
                z.writestr("calendar_dates.txt", f"service_id,date,exception_type\ns,{day},1\n")
                z.writestr("stop_times.txt",
                           "trip_id,arrival_time,departure_time,stop_id,stop_sequence\n"
                           "t,08:00:00,08:00:00,at:49:1:0:1,1\nt,08:05:00,08:05:00,at:49:2:0:1,2\n")
            out = os.path.join(d, "out.gz")
            with mock.patch.object(sys, "argv", ["gen_timetable.py", out, d]), contextlib.redirect_stdout(io.StringIO()):
                gen_timetable.main()
            with gzip.open(out, "rt", encoding="utf-8") as f:
                return [line.split("\t")[1] for line in f if line.startswith("R\t")]

    def test_naechster_haltepunkt_gewinnt(self):
        self.assertEqual(["10"], self.rbl_for_stop("48.2001", "48.2009"))
        self.assertEqual(["11"], self.rbl_for_stop("48.2009", "48.2001"))

    def test_gleich_weit_immer_kleinste_nummer(self):
        self.assertEqual(["10"], self.rbl_for_stop("48.2001", "48.2001"))

    def test_haltepunkt_ohne_koordinaten_zuletzt(self):
        self.assertEqual(["11"], self.rbl_for_stop("", "48.2009"))


if __name__ == "__main__":
    unittest.main()
