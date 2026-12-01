# Gerätetest Stufe 4 – Pixel 7 Pro

Ergänzt [die Liste aus Stufe 3](geraetetest-stufe-3.md). Schritt 1 und 11 brauchen eine frische Installation: Alte App vorher deinstallieren (Modelle vorher per `adb pull` sichern oder danach neu laden), sonst gilt ein vorhandenes Profil und es startet keine Messung. Sonst gehen Updates ohne Deinstallation.

**Vorbereitung**

- APK aus dem letzten CI-Lauf (Artefakt `pocketnode-debug-apk`), im Repo liegt noch **kein** `profiles/google-pixel-7-pro.json`
- Mindestens ein Modell vorhanden (z. B. `gemma-4-E2B-it`), Akku über 50 %, Gerät nicht warm
- Logcat mitschneiden: `adb logcat -s PocketNode litert`
- PC im selben WLAN, `adb` verbunden, `curl` verfügbar

| # | Schritt | Erwartet | ✓ |
|---|---|---|---|
| 1 | Alte App deinstallieren, neue installieren, Modell bereitstellen, „Server starten“. Übersicht beobachten | Die Optimierung startet von selbst. Übersicht: „Profil: Optimierung läuft (x/y)“. Gesamtdauer, Gewinner und Token/s je Kandidat (Tabelle in Diagnose) notieren | ☐ |
| 2 | Während der Optimierung: `curl -i http://<IP>:8080/v1/chat/completions -H "Authorization: Bearer <Key>" -H "Content-Type: application/json" -d '{"model":"<id>","messages":[{"role":"user","content":"Hi"}]}'` | `503` mit Code `optimizing` und `Retry-After: 30` | ☐ |
| 3 | Währenddessen `curl -s http://<IP>:8080/health` | `"status":"unavailable"` und `"profile":"optimizing"` | ☐ |
| 4 | Nach dem Ende der Optimierung `curl -s http://<IP>:8080/health` und dieselbe Chat-Anfrage | `"profile":"measured"`, Anfrage wird beantwortet. Übersicht: „Profil: gemessen am …“, Gewinner läuft (GPU oder CPU laut Übersicht) | ☐ |
| 5 | Diagnose → Karte „Engine-Optimierung“ ansehen | Tabelle mit Kandidat, Laden, Prefill, Decode, Speicher, Ergebnis; Zeile „Gewinner: …, Speicherfaktor …“. NPU erscheint als „nicht verfügbar“ (keine Bibliotheken). Tokens/s je Kandidat hier eintragen | ☐ |
| 6 | „Optimierung starten“, nach dem ersten Kandidaten „Abbrechen“ | Meldung „Optimierung abgebrochen.“, Server antwortet wieder normal (kein dauerhaftes 503), das bisherige Profil bleibt aktiv | ☐ |
| 7 | „Optimierung starten“ noch einmal, diesmal bis zum Ende laufen lassen | Ergebnis ersetzt das alte, „gemessen am“ zeigt das heutige Datum | ☐ |
| 8 | Server stoppen, „Optimierung starten“ (Server bleibt aus), währenddessen in der Übersicht „Server starten“ | Optimierung läuft ohne Server. Der Start wartet, Hinweis „Server wartet: Eine Optimierung läuft. Er startet danach von selbst.“; nach dem Ende startet der Server ohne weiteres Tippen | ☐ |
| 9 | Frische Installation (Schritt 1) wiederholen und die App während der ersten automatischen Optimierung aus den letzten Apps wischen; Server erneut starten (höchstens 3 Versuche insgesamt) | Neuer automatischer Versuch beim nächsten Start. Optional: Wiederholen bis zum dritten Versuch, danach läuft nichts mehr von selbst | ☐ |
| 10 | Diagnose → „Profil exportieren“, Datei an Jan schicken (Teilen-Menü) | Teilen-Menü öffnet sich mit einer JSON-Datei, erwarteter Dateiname **`google-pixel-7-pro.json`**. Inhalt ansehen: keine Seriennummer, IP, API-Key, Pfade. Jan legt sie als `profiles/google-pixel-7-pro.json` ins Repo | ☐ |
| 11 | Neuer CI-Build mit dieser Datei im Repo: per `adb install -r` drüberinstallieren, dann das gemessene Profil löschen (`adb shell run-as com.pocketnode.server rm files/profiles/local.json files/profiles/attempts.json`), App beenden und neu öffnen, Server starten (Deinstallieren ginge auch, löscht aber die Modelle) | Übersicht „Profil: Google Pixel 7 Pro (mitgeliefert)“ (bzw. Gerätename aus der Datei), `/health` meldet `"profile":"bundled"`, **keine** Messung, Modell lädt sofort mit dem Gewinner | ☐ |
| 12 | Auf der frischen Installation aus Schritt 11 „Profil exportieren“ | Der Knopf „Profil exportieren“ ist ausgegraut (Export nur mit gemessenem Profil). „Optimierung starten“ misst von Hand, ersetzt danach das mitgelieferte Profil durch „gemessen am …“ und schaltet den Export frei | ☐ |
| 13 | Diagnose → „NPU-Bibliotheken“ → „Hinzufügen“ | Warnung „Nur vertrauenswürdige Bibliotheken verwenden“ erscheint, mit „Verstanden, Dateien wählen“ geht der Dateidialog auf | ☐ |
| 14 | Eine beliebige Nicht-ELF-Datei wählen (z. B. ein Foto oder `.txt` mit der Endung `.so`) | Meldung „Keine passende Bibliothek: Es werden nur .so-Dateien für arm64-v8a angenommen.“, die Liste bleibt leer | ☐ |
| 15 | Eine ZIP-Datei wählen, die einen Eintrag mit `../` im Pfad enthält (z. B. `python3 -c "import zipfile; z=zipfile.ZipFile('boese.zip','w'); z.writestr('../x.so', b'x'); z.writestr('ok.so', b'x')"`, per `adb push` ins Download-Verzeichnis) | Meldung „Die ZIP-Datei enthält unsichere Dateipfade und wurde abgelehnt.“, auch `ok.so` wird **nicht** übernommen | ☐ |
| 16 | Eine gültige arm64-`.so` hinzufügen (z. B. `libc++_shared.so` aus dem APK: `unzip -j app-debug.apk lib/arm64-v8a/libc++_shared.so`) | Liste zeigt Name, Größe und SHA-256; Meldung „Bibliotheken hinzugefügt … gelten ab dem nächsten Serverstart.“ Es startet **keine** Messung | ☐ |
| 17 | Diagnose → Karte „Engine-Optimierung“ nach Schritt 16 | Hinweis „NPU-Bibliotheken geändert – neu messen empfohlen“. Nach erneutem „Optimierung starten“ (erfolgreich) verschwindet er | ☐ |
| 18 | „Alle entfernen“ | Liste leer, Meldung „Alle Bibliotheken entfernt …“, Hinweis wie in Schritt 17 erscheint wieder (Bibliotheken geändert) | ☐ |
| 19 | Mess-Prompt prüfen: Er soll etwa 256 Eingabe-Token haben. Die Oberfläche zeigt die Token-Zahl **nicht**; optional in Logcat (`adb logcat -s PocketNode`) nach der Optimierung nach der Token-Zahl der Eingabe suchen, falls geloggt, sonst überspringen | Etwa 256 (200 bis 320 sind in Ordnung). Prefill-Token/s in der Tabelle sind dann plausibel (deutlich höher als Decode) | ☐ |
| 20 | Server stoppen, „Optimierung starten“, sofort zum Startbildschirm wechseln, nach einigen Sekunden zurück in die App | Optimierung ist beendet, Hinweis „Optimierung abgebrochen, weil die App in den Hintergrund ging …“; kein neues Profil („gemessen am“ unverändert), der Server bleibt aus | ☐ |
| 21 | App neu installieren, **ohne** Modell „Server starten“ (keine Messung), dann ein Modell bereitstellen und in „Modelle“ auf „Laden“ tippen | Jetzt startet die Optimierung von selbst (wie Schritt 1), danach ist der Gewinner geladen. Eine Chat-Anfrage per `curl` statt „Laden“ würde **keine** Messung auslösen | ☐ |

**Ergebnisse**

| Schritt | Beobachtung |
|---|---|
| 1 | Gesamtdauer der Optimierung: … · Gewinner: … |
| 5 | Kandidat · Laden (ms) · Prefill (tok/s) · Decode (tok/s) · Speicher (MB): … |
| 9 | Versuche bis zum Stopp (optional): … |
| 19 | Eingabe-Token des Mess-Prompts: … |
