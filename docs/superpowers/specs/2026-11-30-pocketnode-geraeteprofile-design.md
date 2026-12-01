# PocketNode – Stufe 4: Geräteprofile und Engine-Optimierung

Grundlage: [Haupt-Design](2026-11-27-pocketnode-design.md). Dieses Dokument ersetzt dort Abschnitt 9 („NPU-Test“) und die Zeile „Stufe 4 NPU-Test“ im Fahrplan (Abschnitt 12).

Kennzeichnung: **[Jan]** = von Jan entschieden, **[Vorschlag]** = Entscheidung des Designs, von Jan bestätigt, **[Umsetzer]** = bewusst offen.

## 1. Zweck

PocketNode soll nicht nur auf dem Pixel 7 Pro gut laufen. Wer die App auf einem anderen Gerät startet, soll ohne Handarbeit die beste Einstellung für die vorhandene Hardware bekommen. Wer mitmacht, soll sein Gerät dem Projekt bekannt machen können. **[Jan]**

Das Pixel 7 Pro (Tensor G2) bleibt das Referenzgerät. Andere Testgeräte gibt es noch nicht. **[Jan]**

Einsatz: Open WebUI nutzt PocketNode als lokalen KI-Agenten. Wofür genau, zeigt sich erst im Betrieb. Deshalb baut diese Stufe keine Embeddings und keine Nebenmodelle. **[Jan]**

### Ziele

1. **Bekanntes Gerät:** Die App bringt Profile mit. Passt eins zum Gerät, wird es beim Start angewendet. Keine Messung, keine Wartezeit, keine Wärme. **[Jan]**
2. **Unbekanntes Gerät:** Die App startet die Engine-Optimierung. Sie ermittelt, welche Recheneinheiten auf diesem Gerät mit diesem Modell möglich sind, misst nur diese und speichert das Ergebnis als Profil. Danach wird es bei jedem Start angewendet. **[Jan]**
3. **Teilen:** Ein gemessenes Profil lässt sich im Diagnose-Tab als Datei exportieren und per Pull Request ins Repo bringen. Ab der nächsten Version ist das Gerät bekannt. **[Jan]**
4. **Neu messen:** Jederzeit im Diagnose-Tab, auch auf bekannten Geräten (z. B. nach einem Android-Update). **[Vorschlag]**

### Nicht-Ziele

- Ein Modell auf mehrere Recheneinheiten aufteilen. LiteRT-LM bietet das nicht, und beim Erzeugen hängt die Geschwindigkeit an der Speicherbandbreite. **[Vorschlag]**
- Aufgaben verteilen (Chat auf GPU, Nebenmodell auf NPU). Es gibt nur den Chat. Das Profil speichert Ergebnisse aber pro Aufgabe, damit ein zweites Modell später dazukommen kann. **[Vorschlag]**
- NPU des G2 über NNAPI. Für Sprachmodelle gibt es dort keinen Weg, ein Nebenmodell gibt es nicht. Kommt erst zurück, wenn Embeddings gebraucht werden. **[Vorschlag]**
- Automatisches Hochladen von Profilen. Teilen geht nur über Export und Pull Request. **[Vorschlag]**

### Anti-Ziele

- Eine Messung, die bei jedem Start Zeit und Wärme kostet. **[Jan]**
- Eine Optimierung, die etwas Unmögliches misst (NPU ohne passende Bibliotheken) und dabei Minuten verliert.
- Ein exportiertes Profil, das persönliche Daten enthält (Seriennummer, IP, API-Key, Modellpfade).
- Ein Profil, das ein Gerät bremst: Liefert die Optimierung kein Ergebnis, gilt das Verhalten von heute (GPU, sonst CPU).

## 2. Ansätze

| | Weg | Abwägung |
|---|---|---|
| A | Nur messen: jede Recheneinheit ausprobieren | Verlässlich überall; probiert aber auch Unmögliches, erste Messung dauert |
| B | Nur feste Regeln je Chip | Kostet nichts; rät auf unbekannten Geräten, veraltet |
| **C** | **Erst prüfen, dann messen; Ergebnis als Profil** | Misst nur Mögliches, funktioniert auf unbekannten Geräten, Profile machen bekannte Geräte sofort schnell |

**Gewählt: C**, erweitert um mitgelieferte und exportierbare Profile. **[Jan]**

## 3. Was ein Profil enthält

Eine JSON-Datei, Schema mit Versionsnummer. **[Vorschlag]**

**Kopf (Gerät):** Hersteller, Gerätemodell (`Build.MODEL`), Gerätekennung (`Build.DEVICE`), SoC-Hersteller und -Modell (`Build.SOC_MANUFACTURER`, `Build.SOC_MODEL`), RAM gesamt in MB, Android-API, App-Version, LiteRT-LM-Version, Messzeitpunkt (Datum, ohne Uhrzeit).

**Einstellungen pro Aufgabe** (vorerst nur `chat`): **[Jan]**

- Recheneinheit (`CPU`, `GPU`, `NPU`)
- CPU-Threads, wenn die CPU gewinnt
- Speicherfaktor: gemessener Speicherbedarf geteilt durch Dateigröße. Ersetzt den festen Faktor 1,2 der Speicherprüfung; der Puffer von 512 MiB bleibt.

**Messwerte als Nachweis, pro Modell und Kandidat:** Ladezeit, Token/s beim Lesen der Eingabe (Prefill), Token/s beim Erzeugen (Decode), Speicherzuwachs beim Laden, Fehlermeldung bei Misserfolg. Das Modell wird mit Dateiname und Größe benannt, nicht mit Pfad.

**Gerätevorgabe:** Aus den gemessenen Modellen leitet das Profil eine Vorgabe für alle anderen Modelle ab. Ein neues Modell auf einem bekannten Gerät braucht also keine eigene Messung. **[Vorschlag]** Regeln, wenn mehrere Modelle gemessen sind: **[Vorschlag nach Prüfung]**

- Recheneinheit: die, die bei den meisten Modellen gewonnen hat; bei Gleichstand die der jüngsten Messung. Scheitert eine Recheneinheit bei einem Modell nur am Speicher, zählt das nicht gegen sie: „zu wenig Speicher“ sagt nichts über die Geschwindigkeit.
- Threads: aus der jüngsten Messung, bei der die CPU gemessen wurde.
- Speicherfaktor: der höchste gemessene Wert (sicher statt knapp).
- Eine neue Messung eines Modells ersetzt nur dessen Eintrag; die Vorgabe wird danach aus allen Einträgen neu berechnet.

**Versionen:** App-, LiteRT-LM- und Android-Version stehen im Profil als Nachweis, nicht zum Abgleich. Wurde ein Profil mit einer anderen LiteRT-LM-Version (Haupt- oder Nebenversion) gemessen, zeigt die Diagnose den Hinweis „mit älterer Engine gemessen – neu messen empfohlen“. Es gibt keine automatische Neumessung deswegen, und der Rang des Profils ändert sich nicht. **[Vorschlag nach Prüfung]**

Nicht enthalten: Seriennummer, IP-Adressen, API-Key, Pfade, Einstellungen der App.

## 4. Welches Profil gilt

Reihenfolge beim Laden eines Modells: **[Vorschlag]**

1. Auf dem Gerät gemessenes Profil, Eintrag für genau dieses Modell
2. Auf dem Gerät gemessenes Profil, Gerätevorgabe
3. Mitgeliefertes Profil für genau dieses Gerätemodell (Hersteller + `Build.MODEL`)
4. Mitgeliefertes Profil für denselben SoC (`SOC_MANUFACTURER` + `SOC_MODEL`)
5. Kein Profil: Verhalten wie heute (GPU, sonst CPU; Threads aus der Kernzählung; Faktor 1,2)

Bei 3 und 4 zeigt die Übersicht, welches Profil gilt und dass es mitgeliefert ist. Ein Profil eines anderen Geräts mit weniger RAM wird trotzdem angewendet; die Speicherprüfung schützt vor zu großen Modellen.

Die Einstellung „Recheneinheit“ wirkt wie bisher: „Automatisch“ folgt dem Profil, „GPU“ und „CPU“ übersteuern es. **[Vorschlag]**

## 5. Engine-Optimierung

### Wann sie läuft

- **Automatisch:** beim ersten Laden eines Modells auf einem Gerät, für das Schritt 1 bis 4 kein Profil finden. **[Jan]**
- **Von Hand:** Diagnose → „Optimierung starten“, für das ausgewählte Modell. Auch auf bekannten Geräten.
- **Nicht:** bei jedem Start, und nicht automatisch für weitere Modelle, sobald ein Gerätprofil existiert. **[Jan]**

Während der Optimierung antwortet die API mit 503 `optimizing` und `Retry-After: 30`; die Übersicht zeigt Fortschritt (Kandidat x von y). **[Vorschlag]**

**Wenn eine automatische Optimierung kein Profil ergibt** (pro Gerät und Modell gemerkt): **[Vorschlag nach Prüfung]**

| Ausgang | Nächster Start |
|---|---|
| Vom Nutzer abgebrochen | Keine automatische Messung mehr; nur von Hand |
| „Gerät zu warm“ | Neuer automatischer Versuch, höchstens 3 Versuche insgesamt |
| Prozess beendet mitten in der Messung (Absturz, Neustart) | Wie „zu warm“: neuer Versuch, höchstens 3 insgesamt |
| Alle Kandidaten gescheitert | Keine automatische Messung mehr; Ergebnis bleibt in der Diagnose sichtbar |

In allen Fällen gilt bis dahin Schritt 5 aus Abschnitt 4. Bereits gemessene Kandidaten eines unvollständigen Laufs werden in der Diagnose angezeigt, aber nicht als Profil verwendet.

### Prüfen: Welche Kandidaten sind möglich

- **CPU:** immer. Thread-Varianten: die empfohlene Zahl aus der Kernzählung und die Zahl aller Kerne außer den langsamsten, höchstens 8 (doppelte Werte entfallen).
- **GPU:** wenn eine OpenCL-Bibliothek des Herstellers vorhanden ist (`libOpenCL.so` bzw. `libOpenCL-pixel.so` in den Vendor-Verzeichnissen). Fehlt sie, wird die GPU nicht gemessen und im Ergebnis als „nicht vorhanden“ geführt.
- **NPU:** wenn LiteRT-LM für diesen SoC einen NPU-Weg hat und die Dispatch-Bibliothek des Herstellers im `nativeLibraryDir` der App liegt. Ob das Modell für diese NPU gebaut ist, zeigt erst der Ladeversuch; ein Fehlschlag dort ist ein normales Ergebnis („Modell nicht für diese NPU gebaut“).

### Messen

Für jeden Kandidaten, nacheinander, mit demselben Modell: **[Vorschlag]**

1. Freien Speicher merken, Modell laden **ohne Rückfall** auf eine andere Recheneinheit, Ladezeit messen, Speicherzuwachs messen.
2. Fester Mess-Prompt mit etwa 256 Eingabe-Token, 64 Ausgabe-Token, `topK = 1`. Prefill-Token/s aus Eingabe-Token und Zeit bis zum ersten Token, Decode-Token/s aus Ausgabe-Token ab dem ersten Token.
3. Zwei Durchläufe, der erste zählt nicht (Aufwärmen, Kernel-Caches).
4. Entladen.

**Thermik:** Vor jedem Kandidaten muss die Stufe unter `MODERATE` liegen; sonst wartet die Optimierung bis zu 2 Minuten und bricht dann mit „Gerät zu warm“ ab. Ein Ergebnis unter Drosselung wäre falsch. **[Vorschlag]**

### Gewinner

- Es gewinnt die kürzeste Gesamtzeit einer typischen Anfrage: 1500 Token lesen (Prefill) und 300 Token schreiben (Decode). **[Jan, nach Gerätetest 2026-12-01]** Begründung: Als Agent hinter Open WebUI sind Systemprompt, Verlauf und Tool-Beschreibungen lang; auf dem Pixel 7 Pro schreibt die CPU zwar 10 % schneller (18,1 gegen 16,2 tok/s), die GPU liest aber doppelt so schnell (376 gegen 183 tok/s) und beantwortet die typische Anfrage in 22,5 statt 24,8 s. Fehlt bei einem Kandidaten die Prefill-Rate, zählt für alle nur die Schreibzeit. Die Diagnose zeigt die Zeit der typischen Anfrage je Kandidat.
- Die Toleranzen unten gelten für das Tempo der typischen Anfrage.
- Liegt die NPU höchstens 10 % hinter dem Besten, gewinnt sie trotzdem: sie braucht weniger Strom und wird weniger warm, das zählt im Dauerbetrieb. **[Vorschlag]**
- Bei sonst Gleichstand (unter 3 %) gewinnt die GPU vor der CPU, um CPU-Kerne für den Server frei zu halten.
- Scheitern alle Kandidaten, wird kein Profil gespeichert und die Meldung im Protokoll und in der Diagnose gezeigt.

Danach wird der Gewinner geladen, und der Server nimmt wieder Anfragen an.

## 6. Mitgelieferte Profile und Export

- **Ablage im Repo:** `profiles/<hersteller>-<modell>.json` (Kleinbuchstaben, Bindestriche). Der Build kopiert den Ordner in die App-Assets. **[Vorschlag]**
- **Erstes Profil:** Pixel 7 Pro. Es entsteht, indem Jan die Optimierung auf dem Gerät laufen lässt und exportiert; die Datei kommt per Commit ins Repo. Bis dahin gibt es kein mitgeliefertes Profil und das Pixel misst beim ersten Start einmal. **[Vorschlag]**
- **Export:** Diagnose → „Profil exportieren“ öffnet das Teilen-Menü von Android mit der JSON-Datei. **[Vorschlag]**
- **README:** Abschnitt „Geräteprofil beitragen“ mit den drei Schritten (Optimierung laufen lassen, exportieren, Pull Request).
- **Prüfung beim Einlesen:** Ein Profil mit unbekannter Schema-Version oder kaputtem JSON wird übersprungen und im Protokoll genannt, nie ein Absturz.

## 7. NPU-Bibliotheken

Die NPU-Wege von LiteRT-LM brauchen herstellerspezifische Bibliotheken in der App (Qualcomm: Dispatch-Bibliothek und QNN-Laufzeit; MediaTek: NeuroPilot; Tensor G5: Google-Tensor-Dispatch), dazu ein für genau diesen SoC gebautes Modell. Das LiteRT-LM-Paket bringt diese Bibliotheken nicht mit.

**Entscheidung:** Die App liefert keine NPU-Bibliotheken mit (kleine App, keine Weitergabe fremder Herstellerdateien, kein ungetesteter Weg). Wer ein Gerät mit NPU hat, fügt die Bibliotheken **in der App** hinzu. **[Jan]**

**Bibliotheken hinzufügen (Diagnose → „NPU-Bibliotheken“):** **[Vorschlag]**

- Auswahl über den Dateidialog: eine ZIP-Datei oder mehrere `.so`-Dateien.
- Die App nimmt nur ELF-Dateien für `arm64-v8a` an (Kopf prüfen), sonst Meldung „keine passende Bibliothek“.
- Ablage im internen App-Speicher (`files/npu/`), nicht im Modellordner: externer Speicher erlaubt kein Ausführen von Code. Die Dateien werden nach dem Kopieren schreibgeschützt markiert (Vorgabe ab Android 14 für dynamisch geladenen Code).
- Die Karte listet jede Datei mit Größe und SHA-256, dazu „Alle entfernen“.
- Vor dem ersten Hinzufügen ein deutlicher Hinweis: Die Bibliotheken laufen mit allen Rechten der App, auch mit Zugriff auf den API-Key. Nur Dateien aus vertrauenswürdiger Quelle (SDK des Chipherstellers) verwenden.
- Danach gilt die NPU als Kandidat: `Backend.NPU(nativeLibraryDir = files/npu)`. Die Optimierung startet nicht automatisch; der Nutzer startet sie von Hand.
- Ändern sich die Bibliotheken, bekommt die Diagnose den Hinweis „NPU-Bibliotheken geändert – neu messen empfohlen“.

**Grenze, offen bis zum ersten Gerät:** Qualcomms NPU lädt einen Teil ihres Codes auf dem Signalprozessor über einen eigenen Suchpfad (`ADSP_LIBRARY_PATH`). Ob das aus dem App-Speicher heraus klappt, ist ohne Gerät nicht prüfbar. Der Umsetzer setzt den Pfad vor dem Laden der Engine auf `files/npu`; scheitert es trotzdem, ist das ein ehrliches Ergebnis („NPU: Laden fehlgeschlagen“) und kein Absturz. Die README nennt das ausdrücklich.

**README:** Abschnitt „NPU-Bibliotheken“: woher sie kommen (LiteRT-NPU-Laufzeit bzw. SDK des Herstellers), welche Dateien je Hersteller nötig sind, soweit bekannt, und dass ein für den SoC gebautes Modell nötig ist.

## 8. Bedienung

- **Übersicht:** Zeile „Profil: Pixel 7 Pro (mitgeliefert)“, „gemessen am …“ oder „keins – Optimierung läuft“ mit Fortschritt.
- **Diagnose:** Karte „Engine-Optimierung“ mit Ergebnistabelle (Kandidat, Ladezeit, Prefill, Decode, Speicher, Fehler), dem Gewinner, Knöpfen „Optimierung starten“, „Abbrechen“ (während sie läuft) und „Profil exportieren“. Der Text aus „Kopieren“ enthält das aktive Profil.
- **API:** `/health` meldet `profile` (`bundled`, `measured`, `none`, `optimizing`).

## 9. Rand

- **Speicher:** Reicht der Speicher für einen Kandidaten nicht, ist das ein Ergebnis („zu wenig Speicher“), kein Abbruch der ganzen Optimierung.
- **Server aus:** Die Optimierung von Hand braucht keinen laufenden Server; sie nutzt dieselbe Engine-Sperre, damit sie nie parallel zu einer Anfrage läuft.
- **Leerlauf-Entladen und Hitzeschutz** bleiben aktiv; die Optimierung zählt als laufende Arbeit.
- **Speicherfaktor:** Ein gemessener Faktor unter 1,0 wird auf 1,0 angehoben (mmap zählt nicht immer als belegt).

## 10. Dem Umsetzer überlassen

- Erkennung der OpenCL- und Dispatch-Bibliotheken im Detail (Pfade, Namen je Hersteller).
- Genauer Mess-Prompt (fester Text, deutsch oder englisch), solange die Token-Zahlen ungefähr stimmen.
- Aufteilung auf Klassen; reine Regeln (Abgleich, Gewinner, Faktor, JSON) gehören nach `:core` und werden dort getestet.
- Wie die Optimierung die Engine bekommt (eigener Zustand im `EngineManager` oder eigener Dienst mit derselben Sperre).
- Layout der Karten.

## 11. Offen für Jan

Nichts. (Abschnitt 7 entschieden: nicht mitliefern, in der App hinzufügbar.)
