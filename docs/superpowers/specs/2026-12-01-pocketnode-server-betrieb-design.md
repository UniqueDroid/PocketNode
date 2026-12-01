# PocketNode – Stufe 5: Dedizierter Server-Betrieb

Grundlage: [Haupt-Design](2026-11-27-pocketnode-design.md), [Geräteprofile](2026-11-30-pocketnode-geraeteprofile-design.md).
Kennzeichnung: **[Jan]** = von Jan entschieden, **[Vorschlag]** = Entscheidung des Designs, **[Umsetzer]** = bewusst offen.

## 1. Zweck

PocketNode läuft auf Handys, die sonst niemand mehr benutzt. Sie liegen in einer Ecke am Ladegerät und sind nur noch Server. Sie dürfen an ihre Leistungsgrenze gehen, solange die Temperatur vertretbar bleibt. **[Jan]**

Bisher war die App vorsichtig ausgelegt, für ein Handy, das man nebenbei noch benutzt. Diese Stufe verschiebt die Vorgaben in Richtung Dauerleistung. Referenz bleibt das Pixel 7 Pro; der Tensor G2 gilt als thermisch eher schwach. Was sich bewährt, zeigt der Gerätetest. **[Jan]**

### Ziele

1. **Server-Modus mit Bildschirm an:** schwarzer, stark gedimmter Bildschirm, der an bleibt, damit die WLAN-Sperre für kurze Antwortzeiten greift und Android die App nicht drosselt.
2. **Hitzegrenzen für Dauerbetrieb:** Ablehnen erst ab `CRITICAL` statt `SEVERE`, dafür zusätzlich eine Grenze für die Akkutemperatur. **[Jan]**
3. **Mehr CPU-Varianten in der Optimierung:** auch alle Kerne messen, nicht nur die schnellen.
4. **Ladegrenze empfehlen:** Hinweis, die Ladung in den Android-Einstellungen auf 80 % zu begrenzen.

### Nicht-Ziele

- Hitzegrenzen pro Gerät im Profil. Erst zeigt der Gerätetest, ob das nötig ist. **[Vorschlag]**
- `setSustainedPerformanceMode`: drosselt die Spitzenleistung zugunsten gleichmäßiger Werte; ob das hilft, ist offen. Kommt nur nach Messung. **[Vorschlag]**
- Selbst die Ladegrenze setzen. Android erlaubt das normalen Apps nicht.

### Anti-Ziele

- Ein Akku, der dauerhaft heiß am Ladegerät hängt (Gefahr des Aufblähens).
- Einbrennen des OLED-Bildschirms durch eine feste Anzeige.
- Ein Server-Modus, aus dem man nicht mehr herauskommt.

## 2. Server-Modus

- **Starten:** Knopf „Server-Modus“ in der Übersicht, nur bei laufendem Server. Einstellung „Server-Modus beim Start“ (aus als Vorgabe) startet ihn nach dem Serverstart und nach dem Autostart nach dem Booten, sobald die App sichtbar ist. **[Vorschlag]**
- **Anzeige:** Vollbild, schwarzer Hintergrund, Systemleisten ausgeblendet, Helligkeit des Fensters auf das Minimum (`screenBrightness` ≈ 0,01), Bildschirm bleibt an (`FLAG_KEEP_SCREEN_ON`). Kleine graue Statuszeilen: Adresse, Modell und Recheneinheit, Warteschlange, Thermik-Stufe und Akkutemperatur, Token/s der letzten Antwort. **[Vorschlag]**
- **Gegen Einbrennen:** Die Statuszeilen wandern jede Minute an eine zufällige Stelle innerhalb des Bildschirms. **[Vorschlag]**
- **Beenden:** Tippen irgendwo zeigt für 5 s den Hinweis „Zum Beenden doppelt tippen“; Doppeltippen oder die Zurück-Geste verlässt den Modus. Der Server läuft weiter. **[Vorschlag]**
- **Wirkung:** Solange der Server-Modus sichtbar ist, ist die App im Vordergrund mit eingeschaltetem Bildschirm. Damit gilt die WLAN-Sperre `WIFI_MODE_FULL_LOW_LATENCY`, und Doze greift nicht.

## 3. Hitzegrenzen

| Bedingung | Bisher | Neu |
|---|---|---|
| Neue Anfragen ablehnen (503 `too_hot`) | ab `SEVERE` | ab `CRITICAL` **oder** Akku ≥ 45 °C **[Jan / Vorschlag 45 °C]** |
| Laufende Antwort abbrechen | ab `CRITICAL` | ab `EMERGENCY` **oder** Akku ≥ 50 °C **[Vorschlag]** |
| Wieder annehmen | Stufe sinkt unter `SEVERE` | Stufe unter `CRITICAL` **und** Akku ≤ 42 °C (3 °C Abstand gegen Pendeln) **[Vorschlag]** |

- Die Akkutemperatur kommt aus dem Akku-Broadcast (`EXTRA_TEMPERATURE`), wie heute in der Übersicht, und wird bei jeder Änderung neu bewertet.
- Die Optimierung (Stufe 4) wartet weiter, bis die Stufe unter `MODERATE` liegt; gemessen wird nur am kühlen Gerät. **[Vorschlag]**
- Protokoll: eine Zeile, wenn eine Grenze greift oder wieder frei gibt, mit Stufe und Akkutemperatur.
- Die Werte stehen als Konstanten an einer Stelle; Einstellungen dafür gibt es noch nicht. Der Gerätetest entscheidet, ob sie verschoben werden. **[Vorschlag]**

## 4. CPU-Varianten

Bisher: empfohlene Threads (nur schnelle Kerne) und alle Kerne außer den langsamsten. Auf dem Pixel 7 Pro ergab beides 4.

Neu zusätzlich: **alle Kerne**, höchstens 8. Auf dem Pixel 7 Pro also 4 und 8. Doppelte Werte entfallen. **[Vorschlag]**

Ein vorhandenes gemessenes Profil bleibt gültig; die neue Variante wird erst bei der nächsten Optimierung gemessen.

## 5. Ladegrenze

- Hinweis-Karte in der Übersicht, wenn das Gerät am Ladegerät hängt und der Akku mindestens 90 % hat: „Für den Dauerbetrieb die Ladung begrenzen: Einstellungen → Akku → Ladeoptimierung → auf 80 % begrenzen.“ Knopf „Akku-Einstellungen“ öffnet `ACTION_BATTERY_SAVER_SETTINGS` bzw. die Akku-Übersicht; Knopf „Ausblenden“ blendet ihn dauerhaft aus. **[Vorschlag]**
- Kann Android den Ladestatus „begrenzt“ melden (`BatteryManager`, Ladepolitik), entfällt der Hinweis dann. Ob das ohne Sonderrecht lesbar ist, prüft der Umsetzer. **[Umsetzer]**

## 6. Dem Umsetzer überlassen

- Layout der Server-Modus-Anzeige, solange sie dunkel, klein und wandernd ist.
- Wie der Server-Modus technisch umgesetzt wird (eigene Activity oder Vollbild-Zustand der bestehenden), solange Zurück und Doppeltippen zuverlässig herausführen.
- Wo die Akkutemperatur in die Thermik-Bewertung einfließt (eigener Fluss neben `ThermalMonitor` oder dort zusammengeführt); die Regeln selbst gehören als reine Funktionen nach `:core` und werden dort getestet.
