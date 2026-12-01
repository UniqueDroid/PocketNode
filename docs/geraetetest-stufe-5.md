# Gerätetest Stufe 5 – Pixel 7 Pro

Ergänzt [die Liste aus Stufe 4](geraetetest-stufe-4.md). Updates gehen ohne Deinstallation. Für Schritt 14 (CPU-Varianten) muss ein Profil mit Messung vorhanden sein; die Optimierung wird dort von Hand neu gestartet.

**Vorbereitung**

- APK aus dem letzten CI-Lauf (Artefakt `pocketnode-debug-apk`) per `adb install -r` über die alte Version
- Mindestens ein Modell vorhanden (z. B. `gemma-4-E2B-it`), Gerät nicht warm
- Logcat mitschneiden: `adb logcat -s PocketNode litert`
- PC im selben WLAN, `adb` verbunden, `curl`, `jq` und `ping` verfügbar; Skript `scripts/dauerlast.sh` (nutzt `curl` und `jq`)
- Die Übersicht hat jetzt die Thermik-Zeile „Thermik: <Stufe> · Akku <n> °C“. Die Akku-Temperatur ist die Zahl aus dem Android-Akku-Signal, kein Messwert vom Skript.
- Optionale `adb`-Befehle sind mit „(optional)“ markiert. Sie simulieren Akku-Zustände; danach immer `adb shell dumpsys battery reset` ausführen.

| # | Schritt | Erwartet | ✓ |
|---|---|---|---|
| 1 | Server starten, in der Übersicht auf „Servermodus“ tippen | Bildschirm wird schwarz, nur wenige kleine graue Zeilen: „Server läuft“, Adresse, Modell und Beschleuniger, Warteschlange (bzw. Token/s), „Thermik: … · Akku … °C“. Statusleiste und Navigationsleiste sind weg, der Bildschirm bleibt an (Schritt 3 prüft das länger), die Helligkeit ist auf dem Minimum | ☐ |
| 2 | Einmal irgendwo tippen und beobachten | Für etwa 5 Sekunden erscheint „Zum Beenden doppelt tippen“, dann verschwindet der Hinweis wieder | ☐ |
| 3 | Zwei Minuten nichts anfassen, den Textblock beobachten | Der Textblock springt ungefähr einmal pro Minute an eine andere Stelle und bleibt immer ganz im Bild. Der Bildschirm geht nicht aus (länger als die eingestellte Bildschirm-Zeit warten) | ☐ |
| 4 | Doppelt tippen (zweiter Tipp innerhalb von 5 Sekunden nach dem ersten) | Servermodus schließt, Übersicht ist zu sehen, Server läuft weiter (Status „Server läuft“). Ein zweiter Tipp erst nach mehr als 5 Sekunden schließt **nicht**, sondern zeigt den Hinweis erneut | ☐ |
| 5 | Servermodus öffnen und die Zurück-Geste bzw. -Taste benutzen | Servermodus schließt, Server läuft weiter | ☐ |
| 6 | Servermodus öffnen, Statusleiste von oben herunterziehen (Wischen vom Rand zeigt sie kurz) und in der Benachrichtigung „PocketNode KI-Server“ auf „Stoppen“ tippen (Beschriftung aus der Benachrichtigung) | Der Servermodus bleibt offen und zeigt „Server gestoppt“ statt der Adresse und der Modell-Zeilen; er schließt sich nicht von selbst. Doppeltes Tippen oder Zurück schließt ihn | ☐ |
| 7 | **Antwortzeit:** Mit Servermodus offen vom PC `ping -c 20 <IP>` und mehrfach `curl -s -o /dev/null -w '%{time_starttransfer}\n' http://<IP>:8080/health` (Zeit bis zur ersten Antwort). Danach den Bildschirm ausschalten (Ein-Taste), nach etwa 30 Sekunden dasselbe wiederholen | Mit Servermodus gleichmäßige Pings und eine kurze `curl`-Zeit; mit ausgeschaltetem Bildschirm einige hundert Millisekunden mehr beim ersten Treffer. Beide Mittelwerte notieren | ☐ |
| 8 | **Server mode on start:** In den Einstellungen „Servermodus öffnen, wenn der Server läuft“ einschalten, den Server mit „Stoppen“ anhalten, zur Übersicht, „Server starten“ | Nach dem Start öffnet sich der Servermodus von selbst, **einmal** | ☐ |
| 9 | Servermodus per Doppeltipp verlassen, in der Übersicht bleiben, kurz in andere Tabs und zurück wechseln | Der Servermodus öffnet sich **nicht** erneut, solange derselbe Serverlauf besteht. Nach „Stoppen“ und erneutem „Server starten“ öffnet er sich wieder (einmal) | ☐ |
| 10 | Einstellung „Nach Neustart starten (wenn er lief)“ einschalten, Server laufen lassen, Gerät neu starten, entsperren und **die App nicht öffnen** | Der Server startet per Boot-Start. Der Boot-Start selbst öffnet den Servermodus **nicht** (weder beim Boot noch beim Entsperren). Beim ersten manuellen Öffnen der App kann er sich einmal öffnen, weil der Serverlauf noch nicht als „geöffnet“ vermerkt ist; notieren, wie es sich verhält | ☐ |
| 11 | Akku-Temperatur live: Servermodus und Übersicht im Wechsel ansehen; während eine längere Antwort läuft (z. B. `curl` mit `max_tokens` 400) beide ansehen, nach einigen Minuten Last wieder | Die Zeile „Thermik: <Stufe> · Akku <n> °C“ steht in der Übersicht **und** im Servermodus. Der Wert ist plausibel (etwa Raumtemperatur bis 45 °C), steigt unter Last und fällt danach wieder | ☐ |
| 12 | **Dauerlast 30 Minuten im Servermodus:** Servermodus öffnen, am PC `bash scripts/dauerlast.sh <IP> <API-Key> 30`; alle paar Minuten auf das Gerät schauen (Servermodus) | Notieren: höchste Thermik-Stufe, höchste Akku-Temperatur (vom Gerät abgelesen, das Skript protokolliert sie nicht), Token/s am Anfang und am Ende (Spalte `token_pro_s` in der CSV), ob und wann `503 too_hot` kam (Spalte `http`) | ☐ |
| 13 | **Hitze-Warnung:** Falls Schritt 12 `too_hot` auslöst (Stufe „kritisch“ oder Akku ab 45 °C), die Übersicht ansehen. Dann den Server stoppen und abkühlen lassen (Gerät aus der Sonne, Hülle ab, Last weg) | Die rote Warnung „Gerät zu heiß (Stufe …, Akku … °C). Neue Anfragen werden abgelehnt, bis es abgekühlt ist.“ steht in der Übersicht, solange abgewiesen wird. Sie verschwindet erst, wenn die Stufe unter „kritisch“ liegt **und** der Akku höchstens 42 °C hat (nicht schon bei 44 °C). Das gilt auch, wenn der Server zwischendurch gestoppt wurde: Die Warnung wird auch ohne laufenden Server aktuell gehalten | ☐ |
| 13a | (optional, falls das Gerät nicht heiß genug wird) Stufe lesen: `adb shell dumpsys thermalservice` und die Zeile mit dem aktuellen Thermal-Status ansehen. Ein künstliches Aufheizen per `adb` gibt es nicht, einfach Schritt 12 bei Sonne oder mit Hülle wiederholen | Stufe entspricht der Übersicht (z. B. 4 = kritisch, 5 = Notfall) | ☐ |
| 14 | In der Diagnose „Optimierung starten“ (Gerät kühl, sonst wartet sie) und die Tabelle ansehen | CPU-Kandidaten **mit 4 und mit 8 Threads** erscheinen (zuvor nur 4), dazu GPU. Beide Werte und das Gewinner-Ergebnis notieren | ☐ |
| 15 | Ladehinweis: Ladegerät anschließen und warten, bis der Akku 90 % oder mehr hat (Alternative, optional: `adb shell dumpsys battery set status 2` und `adb shell dumpsys battery set level 95`) | In der Übersicht erscheint die Karte „Für den Dauerbetrieb die Ladung begrenzen: Einstellungen → Akku → Ladeoptimierung → auf 80 % begrenzen.“ mit „Akku-Einstellungen“ und „Ausblenden“. Unter 90 % (z. B. `adb shell dumpsys battery set level 85`) oder wenn der Akku nicht mehr lädt (`adb shell dumpsys battery set status 3`, entlädt) verschwindet sie | ☐ |
| 16 | „Akku-Einstellungen“ tippen | Die Android-Akku-Einstellungen öffnen sich. Ehrlich: Android lässt Apps in der Regel nicht lesen, ob die Ladegrenze schon aktiv ist; der Hinweis kann also auch erscheinen, wenn du sie schon eingestellt hast. Das ist kein Fehler | ☐ |
| 17 | „Ausblenden“ tippen, App beenden und neu öffnen | Die Karte ist weg und kommt auch nach einem App-Neustart und bei erneutem Laden über 90 % nicht wieder | ☐ |
| 18 | Aufräumen: `adb shell dumpsys battery reset` | Echte Akku-Werte werden wieder angezeigt | ☐ |

**Ergebnisse**

| Schritt | Beobachtung |
|---|---|
| 7 | Ping-Mittel und `curl`-Zeit mit Servermodus: … · mit Bildschirm aus: … |
| 10 | Verhalten nach Neustart (Servermodus offen oder nicht): … |
| 11 | Akku-Temperatur Start / unter Last: … |
| 12 | Höchste Stufe: … · höchste Akku-Temperatur: … · Token/s Anfang → Ende: … · `too_hot` ja/nein, ab Minute: … |
| 13 | Akku-Temperatur, bei der die Warnung erschien / wieder verschwand: … |
| 14 | Token/s 4 Threads · 8 Threads · GPU, Gewinner: … |
