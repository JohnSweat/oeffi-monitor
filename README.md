# Öffi Monitor

Abfahrtsanzeige der Wiener Linien für ein älteres Android-Tablet (ab Android 7).
Die App zeigt im Vollbild die nächsten Abfahrten in Echtzeit, aktualisiert sich
alle 20 Sekunden und hält den Bildschirm an. Neue Versionen holt sie sich selbst
über WLAN (stündliche Prüfung der GitHub-Releases), ein PC wird nur für die
Ersteinrichtung gebraucht.

## Haltestellen einstellen

Im Code sind keine Haltestellen hinterlegt. Sie werden einmal am Tablet
ausgewählt und nur dort gespeichert, Updates behalten sie:

**Lange auf die Kopfzeile (Uhr/Datum) drücken** → Einstellungen →
„Haltestelle suchen und hinzufügen“. Die Suche verzeiht Tippfehler
(„stefansplaz“, „karlsplaz“, „schwedenpl“) und findet auch RBL-Nummern.
Nach einem Tipp auf die Station kreuzt man die gewünschten Linien und
Richtungen an. Die Reihenfolge der Tafeln lässt sich mit ↑ ändern.

Die Liste aller Haltestellen (`app/src/main/assets/stops.tsv`) erzeugt
`tools/gen_stops.py` bei jedem Build aus den offenen Daten der Wiener Linien.

Alternativ per ADB, solange noch keine eingestellt sind (z. B. über `install.bat`):
`adb shell am start -n at.oeffimonitor/.MainActivity --es rbls "1234,5678"`

Datenquelle: Wiener Linien, Echtzeitdaten über data.gv.at, Lizenz CC BY 4.0.

## APK herunterladen

Jeder Push auf `main` baut die App automatisch (GitHub Actions). Die fertige
Datei liegt unter **Releases → neueste Version → `oeffi-monitor.apk`**, dazu
`install.bat` für Windows.

## Einmalige Einrichtung am Tablet

1. **Entwickleroptionen freischalten:** Einstellungen → Telefoninfo/Tabletinfo →
   7× auf „Build-Nummer“ tippen.
2. **USB-Debugging einschalten:** Einstellungen → System → Entwickleroptionen →
   „USB-Debugging“ an. Bei manchen Herstellern zusätzlich „Nur Laden zulassen: ADB-Debugging“
   an, falls vorhanden.
3. **Für den Kiosk-Modus alle Konten entfernen:** Einstellungen → Konten →
   alle Konten (Google, Hersteller-Konto) entfernen. Android erlaubt den Kiosk-Modus
   (Device Owner) nur auf einem Gerät ohne Konten. Am einfachsten ist ein frisch
   zurückgesetztes Tablet, bei dem man die Kontoanmeldung überspringt.
4. **Energiesparen des Herstellers ausschalten** (damit die App nach dem
   Neustart startet), z. B. bei Huawei: Einstellungen → Akku → App-Start →
   „Öffi Monitor“ auf manuell verwalten und alle drei Schalter an.

## Installation vom Windows-PC (ohne Root)

1. [Android SDK Platform-Tools](https://developer.android.com/tools/releases/platform-tools)
   für Windows herunterladen und entpacken.
2. `oeffi-monitor.apk` und `install.bat` aus dem Release in den entpackten
   Ordner `platform-tools` kopieren (dort liegt `adb.exe`).
3. Tablet per USB anschließen und am Tablet „USB-Debugging zulassen“ bestätigen.
4. `install.bat` doppelklicken. Das Skript installiert die App, stellt ein, dass
   der Bildschirm am Ladegerät anbleibt, fragt nach den Haltestellen, startet
   die App und fragt, ob der Kiosk-Modus eingerichtet werden soll.

Von Hand geht es so:

```
adb install -r oeffi-monitor.apk
adb shell settings put global stay_on_while_plugged_in 7
adb shell dpm set-device-owner at.oeffimonitor/.AdminReceiver
adb shell am start -n at.oeffimonitor/.MainActivity --es rbls "1234,5678"
```

Ohne Kiosk-Modus braucht das Selbst-Update ab Android 8 zusätzlich die Erlaubnis,
Apps zu installieren (macht `install.bat` automatisch):

```
adb shell appops set at.oeffimonitor REQUEST_INSTALL_PACKAGES allow
```

Nach der Einrichtung kann USB-Debugging wieder ausgeschaltet werden
(Entwickleroptionen). Updates laufen ohnehin über WLAN.

**Updates:** passieren automatisch. Die App prüft 2 Minuten nach dem Start und
danach stündlich das neueste Release dieses Repos. Ist dort eine höhere Version,
lädt sie die APK und installiert sie. Mit Kiosk-Modus (Device Owner) geschieht
das ohne Rückfrage, ohne Device Owner erscheint am Tablet einmal „Installieren?“.
Android nimmt das Update nur an, wenn es mit demselben Schlüssel signiert ist
wie die installierte App. Den Update-Status sieht man in den Einstellungen,
dort kann man auch sofort prüfen lassen.

Dafür muss das Repo **öffentlich** sein, sonst kann das Tablet die Releases
nicht ohne Zugangsdaten lesen. Von Hand geht ein Update weiterhin mit
`adb install -r oeffi-monitor.apk`.

## Wartung ohne USB-Kabel

- **Updates** kommen mit Kiosk-Rechten (Device Owner) von selbst, auch wenn der Kiosk pausiert ist.
  Jede Änderung wird vorher geprüft (Workflow „Prüfen“): Tests, Probe-Build und ein Start auf Android 7
  im Emulator. Ein Release mit falschem Schlüssel wird nicht veröffentlicht.
- **Läuft das Tablet?** Mit eingerichtetem Verspätungsprotokoll schreibt es stündlich die Seite
  `tablet.md` in das private Repo: Version, letztes Update, letzte Abfahrten, Akku, Abstürze, Ablauf
  des Schlüssels. Ist der Stand älter als 2 Stunden, ist das Tablet aus, ohne WLAN oder die App läuft nicht.
- **Wächter:** Alle 10 Minuten prüft Android, ob die App läuft. Nach einem Absturz oder wenn jemand sie
  mit der Home-Taste verlassen hat, holt er sie nach 5 bis 15 Minuten zurück.
- **Schlüssel:** Ein neuer Schlüssel für das Protokoll lässt sich nur am Tablet eintragen. Zwei Wochen vor
  dem Ablauf steht das in der Fußzeile. Auf GitHub kann man beim Erzeugen auch „No expiration“ wählen.

Ein USB-Kabel braucht es damit nur noch für die Ersteinrichtung und falls die App gar nicht mehr startet.

## Kiosk-Modus

Mit Device Owner (Schritt `dpm set-device-owner`) macht die App selbst:

- Sie heftet sich an (Lock Task): Home, Übersicht und Statusleiste sind gesperrt.
- Sie wird zum Startbildschirm und startet nach jedem Neustart automatisch.
- Der Sperrbildschirm wird übersprungen (wenn keine PIN gesetzt ist).
- Der Bildschirm bleibt am Ladegerät an.

**Wieder herauskommen:** lange auf die Uhrzeit drücken → „Kiosk pausieren“
(vorübergehend) oder „Device Owner aufheben“ (komplett entfernen).

Klappt `dpm set-device-owner` nicht (Meldung „already some accounts“ oder
„already provisioned“), gibt es den einfachen Kiosk ohne Device Owner:

1. Einstellungen → Sicherheit → Bildschirmfixierung einschalten.
2. In der App lange auf die Uhrzeit drücken → „Bildschirm anheften“ anhaken.
3. Beim Druck auf die Home-Taste „Öffi Monitor“ als Startbildschirm wählen
   („Immer“), damit sie nach einem Neustart wieder startet.

## Anzeige

Ruhige, dunkle Erdtöne (Torf, Rinde, Kalk), damit die Tafel im Vorzimmer nicht
blendet. Farbe trägt immer eine Bedeutung: Moosgrün = Echtzeit / nächste Fahrt /
jetzt losgehen, Ocker = Verspätung, Störung, Warnung. Schrift: Barlow Semi
Condensed (SIL Open Font License, `app/src/main/assets/fonts/OFL.txt`), mit
Tabellenziffern, damit Uhr und Minuten nicht springen.

- Kopfzeile: Uhr und Datum links, Wetter rechts. Lange auf die Uhr drücken
  öffnet die Einstellungen.
- Pro Linie und Richtung eine Tafel: links groß die Minuten bis zur nächsten
  Abfahrt (moosgrün = Echtzeit, hell = nur Fahrplan), rechts die zwei folgenden
  Abfahrten und darunter der Busplan.
- Jede Abfahrt sagt, ob ihre Zeit live ist: „15:35 pünktlich“, bei Verspätung ab
  1 Minute Planzeit, Abweichung in Ocker und neue Zeit („15:35 +3 15:38“), ohne
  eigene Prognose „15:35 laut Plan“. Zu früh steht als „15:35 −1 15:34“ da. Für
  spätere Fahrten schicken die Wiener Linien oft nur die Planzeit; eine Prognose
  kommt erst, wenn der Bus näher ist.
- Fährt ein Bus vor seiner Planzeit ab, melden die Wiener Linien danach bis zur Planzeit wieder die
  Planzeit. Die Tafel blendet ihn dann aus und zeigt den nächsten.
- Manchmal melden die Wiener Linien eine große Verspätung („+72“), hinter der kein fahrender Bus steht.
  Ab 20 Minuten zeigt die Tafel eine Verspätung nur, wenn sie zwischendurch auch einmal kleiner wird.
- Meldet eine Linie eine Störung, steht der offizielle Grund mit Veröffentlichungszeit auf ihrer Tafel
  („Linie 13A, gemeldet 19:55: Falschparker (…)“). Er gilt für die Linie, nicht für einen bestimmten Bus.
- Störungen der angezeigten Linien erscheinen als ockerfarbene Leiste unten,
  gemeldeter Stau steht direkt in der Tafel. Ist der Text zu lang für die Leiste,
  zeigt Antippen alle Meldungen ungekürzt.
- Rechts unten: Akkustand, ob Strom anliegt und seit wann („lädt seit 14:00“,
  „ohne Strom seit 22:00“), praktisch zum Einstellen einer Zeitschaltuhr.
  Ocker bei unter 20 % ohne Strom oder Akkutemperatur ab 40 °C.
- Ist wenig Platz (viele Tafeln, Störung), wird die große Zahl kleiner statt
  abgeschnitten; Busplanzeilen, die nicht ganz passen, fallen weg.
- Stürzt die App mehrmals hintereinander ab, zeigt sie die Fehlermeldung und
  sucht sofort und alle 4 Minuten nach einer reparierten Version.

## Busplan

Jede Tafel zeigt links die nächste Fahrt in Echtzeit (mit Verspätung), darüber
bei eingestellter Gehzeit, wann man losgehen muss. Rechts stehen die zwei folgenden
Fahrten in Echtzeit und darunter der Fahrplan wie am Haltestellenaushang: je Zeile
eine Stunde mit ihren Minuten. Der Fahrplan enthält nur Planzeiten. Die nächste
erreichbare Fahrt ist moosgrün hinterlegt, vergangene Fahrten sind blass.

Die Fahrplandaten erzeugt der Workflow „Fahrplan aktualisieren“ täglich aus den
GTFS-Daten der Wiener Linien (`tools/gen_timetable.py`) und legt sie im Release
`fahrplan` ab. Die Datei enthält alle Haltepunkte, daher verrät der Download
nicht, welche am Tablet gewählt sind. Die App lädt sie einmal am Tag.

## Verspätungsprotokoll

Die App schreibt aus den laufenden Abfragen mit, welche Fahrt wie viel zu spät gemeldet war und
welche Störung die Wiener Linien zur selben Zeit für die Linie gemeldet haben. Ohne weitere
Einrichtung bleibt das nur am Tablet. Mit einem eigenen **privaten** Repo überträgt sie es
stündlich dorthin, als lesbare Seite je Monat und als CSV mit allen Fahrten. In ein öffentliches
Repo überträgt die App nichts, weil die Haltestellen auf den Wohnort hinweisen.

1. Auf GitHub ein privates Repo anlegen, z. B. `oeffi-protokoll`.
2. Einen Schlüssel erzeugen: Settings → Developer settings → Personal access tokens →
   Fine-grained tokens. „Only select repositories“ mit nur diesem Repo, Berechtigung
   „Contents: Read and write“.
3. Am Tablet lange auf die Uhr drücken und unter „Verspätungsprotokoll“ Repo und Schlüssel
   eintragen, dann „Jetzt übertragen“.

Dazu kommt eine Seite `statistik.md` über die letzten 12 Wochen: je Linie, Wochentag und Planzeit die
typische Abweichung, wie viele Fahrten zu spät oder zu früh waren und welche Störungen gemeldet waren.
„Regelmäßig“ heißt eine Abweichung erst ab 4 Fahrten, wenn mehr als die Hälfte betroffen ist.

Was das Protokoll belegt und was nicht:

- Alle Werte sind die letzte Prognose vor der Abfahrt, keine gemessenen Abfahrten.
- Eine Störung zur selben Zeit muss nicht die Ursache sein. Ohne Meldung steht „kein Grund gemeldet“.
- Fährt ein Bus vor der Planzeit ab, meldet die Schnittstelle danach bis zur Planzeit wieder die
  Planzeit. Dann zählt die letzte Prognose davor; in der CSV ist die Abweichung negativ.
- Kam bis zur Abfahrt keine eigene Prognose, zählt die Fahrt weder als pünktlich noch als verspätet.
- Fahrten, die im Fahrplan stehen und live fehlen, heißen „ungeklärt“, nicht „ausgefallen“. Live-Daten
  und Fahrplandaten weichen auf manchen Linien durchgehend um 2 Minuten voneinander ab, deshalb
  gelten bis zu 5 Minuten Unterschied als dieselbe Fahrt.
- Aufgezeichnet wird rund um die Uhr, auch bei dunklem Bildschirm. Lücken gibt es ohne Strom oder WLAN
  und wenn die App nicht im Vordergrund läuft; die Beobachtungszeiten stehen bei jedem Tag.
- Alle offiziellen Störungsmeldungen zu den gewählten Linien stehen mit Grund, Wortlaut und
  Veröffentlichungszeit da, auch wenn kein Bus zu spät war.

Der Schlüssel liegt im privaten Speicher der App. Er gilt nur für dieses eine Repo und lässt sich
auf GitHub jederzeit löschen.

## Jetzt losgehen

In den Einstellungen lässt sich je Haltestelle die Gehzeit eintragen („Weg“).
Die Tafel zeigt dann „In 4 min losgehen, um 15:31“, in der letzten Minute „Jetzt
losgehen“, und blendet Abfahrten aus, die man zu Fuß nicht mehr erreicht. Auch die
zwei folgenden Fahrten zeigen ihre Losgehzeit („los 15:46“). Gerechnet wird Abfahrt
samt Verspätung minus Gehzeit.

**Erinnerung:** „Erinnern“ oder „los 15:46“ antippen, die Schaltfläche wird
moosgrün. Eine Minute vor dem spätesten Losgehen geht der Bildschirm an, „Jetzt
losgehen“ füllt die Anzeige und ein Ton läuft bis zum Antippen, höchstens 30
Sekunden. Ändert sich die Verspätung, verschiebt sich die Erinnerung mit, auch
nachts. Nochmal antippen schaltet sie aus. Es gibt immer nur eine. Die
Lautstärketasten stellen die Lautstärke (Wecker), probehören geht in den Einstellungen.

## Wetter

Rechts oben stehen Temperatur, Wetterlage und ob in den nächsten 8 Stunden
Regen oder Schnee kommt („Regen ab 17 Uhr (70 %)“). Quelle ist
[Open-Meteo](https://open-meteo.com) (ohne Schlüssel, CC BY 4.0). Als Standort
dient der Mittelpunkt der gewählten Haltestellen, auf 2 Nachkommastellen
gerundet (etwa 1 km). Abschaltbar in den Einstellungen.

## Bildschirm aus ohne Berührung

Nach 1 Minute ohne Berührung wird der Bildschirm schwarz und die Beleuchtung
geht auf das Minimum. Er bleibt dunkel, bis man ihn weckt: durch Antippen, die
Sperrtaste oder die Home-Taste (Home nur, wenn die App der Startbildschirm ist).
Das erste Antippen löst sonst nichts aus. Von selbst geht er nur für eine gestellte
Erinnerung an, auch nach einem Neustart oder automatischen Update bleibt er dunkel.
Die Abfahrten werden im Hintergrund weiter geladen und sind sofort aktuell. Die Zeit
ist in den Einstellungen wählbar (nie, 1 bis 30 Minuten).

Ganz ausgeschaltet wird das Display bewusst nicht, weil es dann nicht mehr auf
Berührung reagiert. Deshalb schaltet auch die Sperrtaste nur zwischen heller Anzeige
und schwarzem Bildschirm um. Solange die Einstellungen offen sind, bleibt er an.

## Nachtmodus

Einstellbares Zeitfenster (Standard 23 bis 6 Uhr). Der Bildschirm wird schwarz
oder nur stark gedimmt, optional auch dann, wenn in der nächsten Stunde nichts
fährt. Antippen zeigt die Anzeige für 2 Minuten. Die Abfahrten werden auch
nachts weiter abgefragt, damit das Verspätungsprotokoll keine Lücken hat.

## Verbindungen nach außen

Das Tablet baut nur ausgehende HTTPS-Verbindungen auf:
`www.wienerlinien.at` (Abfahrten alle 20 s, Störungen jede Minute), `api.open-meteo.com` (Wetter,
alle 15 min), `api.github.com` und GitHub-Downloads (Updates stündlich,
Fahrplan täglich, Verspätungsprotokoll stündlich, falls eingerichtet).

## Technik

- Kotlin, nur Android-Framework, keine weiteren Bibliotheken, minSdk 24.
- API: `https://www.wienerlinien.at/ogd_realtime/monitor?stopId=…&activateTrafficInfo=stoerungkurz&activateTrafficInfo=stoerunglang`,
  Störungen mit Zeiten: `https://www.wienerlinien.at/ogd_realtime/trafficInfoList?relatedLine=…`
- Android 7 kennt manche neueren Stammzertifikate nicht (z. B. Let’s Encrypt).
  Sie liegen deshalb unter `app/src/main/res/raw` bei.
- Signatur: Der Schlüssel liegt AES-256-verschlüsselt in
  `signing/oeffi-monitor.jks.enc`. Das Passwort steht nur im GitHub-Secret
  `SIGNING_PASSWORD` (Settings → Secrets and variables → Actions) und beim
  Besitzer im Passwortmanager. Beim allerersten Build erzeugt die CI den
  Schlüssel selbst und legt ihn verschlüsselt ins Repo. Ohne das Secret baut die
  CI nur zur Probe und veröffentlicht nichts. Geht das Passwort verloren, kann die installierte App
  keine Updates mehr annehmen: dann einmal per ADB deinstallieren, Schlüsseldatei
  löschen, neues Passwort setzen und neu einrichten.
