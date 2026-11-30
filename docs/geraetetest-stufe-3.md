# Gerätetest Stufe 3 – Pixel 7 Pro

Ergänzt [die Liste aus Stufe 2](geraetetest-stufe-2.md). Wichtig: Der erste Build mit dem festen Debug-Schlüssel lässt sich **nicht** über eine ältere Version installieren, weil die alte einen anderen Schlüssel trägt. Vor Schritt 1 also die alte App einmal deinstallieren (Modelle vorher per `adb pull` sichern oder danach neu laden). Ab dann gehen Updates ohne Deinstallation.

**Vorbereitung**

- APK aus dem letzten CI-Lauf (Artefakt `pocketnode-debug-apk`)
- Logcat mitschneiden: `adb logcat -s PocketNode litert`
- PC im selben WLAN, `adb` verbunden

| # | Schritt | Erwartet | ✓ |
|---|---|---|---|
| 1 | Alte App deinstallieren, neue installieren, Server starten | Beim ersten Start fragt Android nach „Akku: uneingeschränkt“. Erlauben. Übersicht zeigt „Thermik: normal · Akku … °C“ | ☐ |
| 2 | Unter „Modelle“ → „Herunterladen“ den Link auf [`Qwen3-0.6B.litertlm`](https://huggingface.co/litert-community/Qwen3-0.6B/resolve/main/Qwen3-0.6B.litertlm) einfügen | Systembenachrichtigung zum Download, im Tab Fortschritt in MB, danach „… heruntergeladen“ und das Modell in der Liste | ☐ |
| 3 | Einen `http://`-Link oder einen Link auf eine `.task`-Datei eingeben | Meldung „Download nicht gestartet“, kein Download | ☐ |
| 4 | Download starten und im Flugmodus abbrechen lassen bzw. in der Systembenachrichtigung abbrechen | Meldung „fehlgeschlagen“, keine `.part`-Datei bleibt im Modellordner | ☐ |
| 4a | Download starten, im Tab „Abbrechen“ tippen | Fortschritt verschwindet, keine `.part`-Datei bleibt, derselbe Link lässt sich sofort neu starten | ☐ |
| 4b | Den Browser-Link mit `/blob/` statt `/resolve/` einfügen | Die App lädt trotzdem die Modelldatei (wandelt den Link um) | ☐ |
| 4c | Download starten, App aus den letzten Apps wischen, warten bis die Systembenachrichtigung „fertig“ meldet, App öffnen | Modell steht in der Liste | ☐ |
| 4d | Zugangsbeschränktes Modell (z. B. Gemma von `google/…`) mit Hugging-Face-Token laden | Download klappt. Falls „Fehler 400/403“: melden – dann leitet der DownloadManager den Token an das CDN weiter und die App muss die Weiterleitung selbst auflösen | ☐ |
| 5 | Ein Modell laden, das größer ist als der freie RAM (oder viele Apps öffnen) | Kein Absturz, Meldung mit benötigtem und freiem Speicher (`insufficient_memory`) | ☐ |
| 6 | 10 Minuten Dauerlast mit `bash scripts/dauerlast.sh <IP> <API-Key>` (braucht `curl` und `jq`), Übersicht beobachten | Thermik-Stufe steigt evtl.; ab „hoch“ antwortet der Server mit 503 `too_hot`, nach Abkühlen wieder normal. Token/s und höchste Stufe notieren | ☐ |
| 7 | Einstellungen: „Nach Neustart starten“ an, Server läuft, Telefon neu starten und entsperren | Nach dem Entsperren läuft der Server wieder, Modell wird geladen | ☐ |
| 8 | Server stoppen, Telefon neu starten | Server bleibt aus | ☐ |
| 9 | Einstellungen: „Modell im Leerlauf entladen“ auf 15 Min., 16 Minuten nichts senden | Übersicht: kein Modell geladen. Nächste Anfrage lädt es und antwortet | ☐ |
| 10 | Tab „Diagnose“ → „Kopieren“, in eine Notiz einfügen | Geräteprofil und Protokoll mit Uhrzeit | ☐ |
| 10a | Diagnose → „Modell testen“: eine Frage senden, während der Antwort einmal „Stopp“ testen | Antwort läuft Wort für Wort mit, darunter Messwerte; Token/s etwa wie in Schritt 6. Nach „Stopp“ ist der Server sofort wieder frei | ☐ |
| 10b | Server stoppen, „Modell testen“ erneut senden | Meldung „Der Server läuft nicht“, kein Absturz | ☐ |
| 11 | Bildschirm aus, 10 Minuten warten, erneut anfragen (Schritt 10 aus Stufe 2) | Antwortzeit notieren. Ein paar hundert Millisekunden Verzögerung sind normal; mehr als 2 s bitte melden | ☐ |
| 12 | Nächsten CI-Build über diesen installieren (`adb install -r`) | Installation ohne Deinstallation, Modelle bleiben | ☐ |

**Ergebnisse**

| Schritt | Beobachtung |
|---|---|
| 6 | höchste Thermik-Stufe: … · Token/s am Anfang/Ende: … |
| 11 | Antwortzeit mit Bildschirm aus: … |
