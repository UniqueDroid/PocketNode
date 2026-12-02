# Gerätetest Stufe 6 – Pixel 7 Pro

Ergänzt [die Liste aus Stufe 5](geraetetest-stufe-5.md). Updates gehen ohne Deinstallation.

**Vorbereitung**

- APK aus dem letzten CI-Lauf (Artefakt `pocketnode-debug-apk`) per `adb install -r` über die alte Version
- Ordner `AI-Modelle` im internen Speicher mit mindestens zwei `.litertlm`-Dateien (z. B. `gemma-4-E2B-it` und DeepSeek-R1 7B); mindestens ein Modell zusätzlich im App-Ordner (Import oder Download)
- Logcat mitschneiden: `adb logcat -s PocketNode litert`; die Protokoll-Zeilen stehen auch in der Diagnose
- PC im selben WLAN, `adb`, `curl` und `jq` verfügbar. Für die `curl`-Beispiele: `IP=<Adresse aus der Übersicht>` und `KEY=<API-Key>`
- Die Schritte 1 bis 13 betreffen den Modellordner, 14 bis 17 Optimierung und Testchat, 18 bis 23 die Benachrichtigung, 24 und 25 die Anzeige. Optionale Schritte sind mit „(optional)“ markiert.
- Beschriftungen stammen aus der App: „Zugriff erlauben“, „Ordner wählen“, „Entfernen“, „aus Ordner“, „Löschen“, „Starten“, „Stoppen“.

| # | Schritt | Erwartet | ✓ |
|---|---|---|---|
| 1 | **Erstes Öffnen ohne Berechtigung:** Falls „Zugriff auf alle Dateien“ schon erteilt ist, vorher entziehen (Systemeinstellungen → Apps → PocketNode → Zugriff auf alle Dateien, oder `adb shell appops set com.pocketnode.server MANAGE_EXTERNAL_STORAGE deny`). Dann Einstellungen öffnen und den Bereich „Modellordner“ ansehen | Der Bereich zeigt „Kein Ordner gewählt“ bzw. den Hinweis „Der Zugriff auf alle Dateien fehlt, deshalb wird der Ordner ignoriert.“ und den Knopf „Zugriff erlauben“ | ☐ |
| 2 | „Zugriff erlauben“ tippen, in der Systemseite den Schalter für PocketNode einschalten, zurück zur App | Die Systemseite „Zugriff auf alle Dateien“ für PocketNode öffnet sich. Nach der Rückkehr ändert sich der Zustand **ohne Neustart der App**: der Knopf „Zugriff erlauben“ ist weg, „Ordner wählen“ ist bedienbar | ☐ |
| 3 | „Ordner wählen“ tippen, im Systemdialog im internen Speicher `AI-Modelle` wählen und bestätigen | Der Pfad erscheint in den Einstellungen (z. B. `/storage/emulated/0/AI-Modelle`) ohne Fehlermeldung | ☐ |
| 4 | Tab „Modelle“ öffnen | Die Modelle aus `AI-Modelle` erscheinen in der Liste mit dem Zusatz „aus Ordner“ und **ohne** Knopf „Löschen“. Modelle aus dem App-Ordner haben weiterhin „Löschen“ und keinen Zusatz | ☐ |
| 5 | Server starten, ein Ordner-Modell mit „Laden“ laden, in der Diagnose im Testchat eine Frage senden | Das Modell lädt (Speicherprüfung wie bei App-Modellen), der Testchat antwortet mit Token/s. Danach `curl -s -H "Authorization: Bearer $KEY" http://$IP:8080/v1/models \| jq -r '.data[].id'` zeigt die Ordner-Modelle **und** die App-Modelle | ☐ |
| 6 | (optional, nur mit SD-Karte) Auf einer SD-Karte einen Ordner mit einem Modell anlegen, in den Einstellungen „Ordner wählen“ und diesen Ordner wählen | Pfad der Form `/storage/<Volume-ID>/<Ordner>` erscheint, die Modelle erscheinen mit „aus Ordner“. Danach wieder auf `AI-Modelle` zurückstellen | ☐ |
| 7 | „Ordner wählen“, im Auswahldialog links oben ein Google-Drive-Konto oder „Downloads“ öffnen und dort einen Ordner wählen | Hinweis „Dieser Ordner liegt nicht auf dem Gerätespeicher. Wähle einen Ordner im internen Speicher oder auf einer SD-Karte.“ Der bisherige Ordner bleibt unverändert eingetragen, nichts Neues wurde gespeichert | ☐ |
| 8 | **Gleicher Dateiname:** Eine Datei aus dem App-Ordner (z. B. `gemma-4-E2B-it.litertlm`) mit demselben Namen nach `AI-Modelle` kopieren: `adb shell cp /sdcard/Android/data/com.pocketnode.server/files/models/<name>.litertlm /sdcard/AI-Modelle/`. Tab „Modelle“ neu öffnen, mehrmals zwischen Tabs wechseln, dann Diagnose → Protokoll ansehen | Die Modell-ID erscheint **nur einmal**, und zwar die App-Variante (ohne „aus Ordner“). Im Protokoll steht **einmal** eine WARN-Zeile „Model '<id>' in the model folder is hidden by the imported model of the same name …“, kein Wiederholen bei jedem Aktualisieren, kein Hin- und Herspringen. Datei danach wieder aus `AI-Modelle` löschen (`adb shell rm /sdcard/AI-Modelle/<name>.litertlm`) | ☐ |
| 9 | **Berechtigung entziehen, während der Server läuft:** Ein Ordner-Modell laden, dann in den Systemeinstellungen den Zugriff auf alle Dateien für PocketNode ausschalten (oder `adb shell appops set com.pocketnode.server MANAGE_EXTERNAL_STORAGE deny`) | Ergebnis notieren: Beendet Android die App bzw. den Server (Neustart)? Läuft der Server weiter? Erwartet: Die Ordner-Modelle verschwinden aus der Liste, `/v1/models` zeigt nur App-Modelle, die Einstellungen zeigen den Grund („Der Zugriff auf alle Dateien fehlt, deshalb wird der Ordner ignoriert.“), App-Modelle lassen sich laden und antworten weiter. Kein Absturz. Danach Zugriff wieder erteilen und prüfen, dass die Ordner-Modelle zurückkommen | ☐ |
| 10 | **Geladenes Ordner-Modell auf dem Handy löschen oder umbenennen:** Ordner-Modell laden, dann `adb shell mv /sdcard/AI-Modelle/<name>.litertlm /sdcard/AI-Modelle/<name>.alt`, danach eine Anfrage senden. Dann ein anderes Modell laden und das Ordner-Modell erneut laden (falls es noch in der Liste steht) | Ergebnis notieren. Erwartet: Der Server läuft weiter, eine Anfrage an das geladene Modell wird weiter beantwortet oder schlägt mit einer Fehlermeldung (kein Absturz) fehl, das Modell verschwindet aus der Liste, das nächste Laden schlägt sauber mit einer Fehlermeldung fehl. Datei danach zurückbenennen | ☐ |
| 11 | In den Einstellungen „Entfernen“ tippen (Ordner entfernen) | Der Pfad verschwindet, „Kein Ordner gewählt“ erscheint, die Ordner-Modelle verschwinden aus der Modellliste **ohne** Server-Neustart (der Server bleibt „läuft“). `curl`-Aufruf aus Schritt 5 zeigt nur noch App-Modelle. Danach den Ordner wieder wählen | ☐ |
| 12 | **Leere Modellseite:** (optional, nur wenn praktikabel) Ordner entfernen und alle App-Modelle löschen bzw. die App-Daten löschen, Tab „Modelle“ öffnen | Der Hinweis nennt neben Import und `adb push` auch: „Du kannst auch in den Einstellungen einen Modellordner festlegen.“ | ☐ |
| 13 | Gewählten Ordner in Android-Dateien umbenennen oder löschen, während er eingetragen ist (optional: `adb shell mv /sdcard/AI-Modelle /sdcard/AI-Modelle2`), Einstellungen und Modelle ansehen | Einstellungen: „Der Ordner fehlt oder ist nicht lesbar und wird deshalb ignoriert.“ Keine Ordner-Modelle, App-Modelle funktionieren, kein Absturz. Danach zurückbenennen | ☐ |
| 14 | **Optimierung DeepSeek-R1 7B:** Das Modell laden, Diagnose → „Optimierung starten“ (Gerät kühl) und auf die Tabelle warten. Ein anderes Modell, das „zu wenige Token“ meldet, geht auch | Ein Kandidat zeigt „zu wenige Token für eine Messung (erzeugt: n)“ mit der echten Zahl n. Danach ist **wieder ein Modell geladen** (Übersicht bzw. Modelle zeigen „geladen“, `curl -s http://$IP:8080/health \| jq .` zeigt ein Modell und `status` `ok`). `n` und das Modell notieren | ☐ |
| 15 | Optimierung starten und nach wenigen Sekunden „Abbrechen“ tippen | „Optimierung abgebrochen.“ Danach ist das Modell wieder geladen (wie in Schritt 14) | ☐ |
| 16 | (optional) Optimierung bei warmem Gerät starten, bis „Abgebrochen: Das Gerät kühlte nicht rechtzeitig ab …“ erscheint | Danach ist wieder ein Modell geladen | ☐ |
| 17 | **Testchat, lange Antwort:** Diagnose → „Modell testen“, Frage z. B. „Schreibe eine ausführliche Geschichte mit mindestens 1500 Wörtern.“ senden | Die Antwort wird nicht bei 512 Token abgeschnitten, sondern läuft deutlich länger (bis höchstens 2048 Token); die Anzeige „… Token“ im Messwert-Text liegt über 512 | ☐ |
| 18 | **Stoppen in der App:** Server läuft, in der Übersicht „Stoppen“ tippen, Benachrichtigungsleiste ansehen | Genau **eine** Benachrichtigung „PocketNode KI-Server“ mit „Gestoppt“ und dem Knopf „Starten“ (kein Knopf „Stoppen“). Sie lässt sich wegwischen | ☐ |
| 19 | In dieser Benachrichtigung „Starten“ tippen | Der Server startet („Startet …“, dann „Läuft auf …“); die Benachrichtigung zeigt den **echten** Status und den Knopf „Stoppen“, nicht dauerhaft „Gestoppt“ | ☐ |
| 20 | In der Benachrichtigung „Stoppen“ tippen | Die Benachrichtigung wechselt auf „Gestoppt“ mit „Starten“, die Übersicht zeigt „Server gestoppt“. Es bleibt keine Benachrichtigung mit „Stoppen“ stehen | ☐ |
| 21 | **Schnell hintereinander:** „Stoppen“ und gleich „Starten“ in der Benachrichtigung bzw. in der App mehrmals abwechselnd tippen (etwa 10 Wechsel) | Am Ende zeigt die Benachrichtigung den Zustand, der zum echten Serverstatus passt (läuft → „Stoppen“, gestoppt → „Starten“, nie umgekehrt). `curl -s http://$IP:8080/health` bestätigt den Zustand. Keine doppelte Benachrichtigung | ☐ |
| 22 | **Belegter Port (optional):** Server stoppen, in den Einstellungen den Port auf einen belegten setzen (z. B. 5555 und auf dem PC/Handy etwas auf diesem Port laufen lassen, oder den Port eines anderen Dienstes wählen), Server starten | Die Übersicht zeigt „Port … ist belegt“ (Fehler); die Benachrichtigung zeigt „Fehler: …“ mit **„Starten“ und „Stoppen“**. „Stoppen“ beendet den Dienst, die Benachrichtigung wechselt auf „Gestoppt“ mit „Starten“; „Starten“ versucht es erneut. Port danach zurückstellen | ☐ |
| 23 | **Start nach Wegwischen der App:** Server stoppen, App in den letzten Apps wegwischen, in der Benachrichtigung „Gestoppt“ auf „Starten“ tippen | Der Server startet trotzdem (ohne die App zu öffnen), die Benachrichtigung zeigt „Läuft auf …“ mit „Stoppen“; `curl -s http://$IP:8080/health` antwortet. Ergebnis notieren, falls nicht | ☐ |
| 24 | **Servermodus-Schrift:** Servermodus öffnen und mit Stufe 5 vergleichen | Die grauen Zeilen sind sichtbar größer (16 sp statt 12 sp), weiter dunkelgrau auf Schwarz, der Text bleibt vollständig im Bild und springt weiter einmal pro Minute | ☐ |
| 25 | **Übersicht-Knöpfe:** Übersicht in Deutsch ansehen (Knopf „Servermodus“ usw.); optional Systemsprache Englisch und Schriftgröße „Groß“ ausprobieren | Kein Knopftext bricht in mehrere Zeilen um („Serv/erm/odus“ gibt es nicht mehr); reicht die Breite nicht, rutscht der Knopf in die nächste Zeile. Gilt auch auf Englisch („Server mode“) | ☐ |

**Ergebnisse**

| Schritt | Beobachtung |
|---|---|
| 2 | Zustand nach Rückkehr aktualisiert (ja/nein): … |
| 8 | Anzahl WARN-Zeilen im Protokoll: … |
| 9 | Verhalten beim Entziehen (App/Server neu gestartet? Ordner-Modelle weg? Grund in Einstellungen? App-Modelle laufen?): … |
| 10 | Verhalten bei gelöschtem/umbenanntem geladenem Modell (Server läuft? Anfrage? nächstes Laden?): … |
| 14 | Modell und angezeigte Zahl „erzeugt: n“; Modell danach geladen (ja/nein): … |
| 15 | Modell nach „Abbrechen“ wieder geladen (ja/nein): … |
| 17 | Angezeigte Tokenzahl der langen Antwort: … |
| 21 | Zustand nach schnellem Wechsel (Benachrichtigung = echter Status?): … |
| 22 | Verhalten bei belegtem Port („Starten“/„Stoppen“): … |
| 23 | Start nach Wegwischen der App (ja/nein): … |
