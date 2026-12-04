# Gerätetest Stufe 8 – Pixel 7 Pro

Ergänzt [die Liste aus Stufe 7](geraetetest-stufe-7.md). Updates gehen ohne Deinstallation. Stufe 8 bringt „Gespräch weiterverwenden“ (der Verlauf eines Chats wird bei Folgenachrichten nicht neu gelesen), eine zuverlässigere Speichermessung in der Optimierung und die Engine-Optionen „spekulatives Decoding“ und YNNPACK in der Optimierung.

**Vorbereitung**

- APK aus dem letzten CI-Lauf (Artefakt `pocketnode-debug-apk`) per `adb install -r` über die alte Version
- Modelle: Gemma 4 E2B (Hauptmodell für die Zeitmessungen), ein zweites Modell für Wechsel und Optimierung (z. B. Qwen3.5 4B oder Qwen3 4B Instruct), `granite-350m` (bekannt dafür, dass die Engine eine weiterverwendete Unterhaltung ablehnen kann) und, falls vorhanden, ein Modell mit MTP-Drafter für das spekulative Decoding
- Logcat mitschneiden: `adb logcat -s PocketNode litert`; die Protokoll-Zeilen stehen auch in der Diagnose. Die Zeilen, auf die es ankommt: INFO `Conversation reused: N history tokens not read again` oder `Conversation started fresh (<Grund>)` (je Anfrage genau eine), WARN `conversation reuse refused by the engine … reading the full history again`
- PC im selben WLAN, `curl` und `jq` verfügbar. In den Befehlen `<IP>` (Adresse aus der Übersicht), `<API-KEY>` und `<MODELL-ID>` (aus `curl -s -H "Authorization: Bearer <API-KEY>" http://<IP>:8080/v1/models | jq -r '.data[].id'`) ersetzen. Das Modell muss vorher geladen sein (Tab „Modelle“, „Laden“), sonst dauert die erste Antwort länger.
- Die Schritte 1 bis 4 prüfen die Weiterverwendung mit Open WebUI und `curl`, 5 bis 8 die Zeitmessung mit `curl`, 9 bis 13 weitere Open-WebUI-Fälle, 14 bis 15 die Modelle (granite und Wechsel), 16 bis 20 die Optimierung. Optionale Schritte sind mit „(optional)“ markiert.
- **Der Testchat (Diagnose → „Modell testen“) taugt nicht für die Weiterverwendung:** Er sendet pro Senden nur die aktuelle Nachricht ohne Verlauf und startet deshalb immer frisch. Ausnahme ist die Runde mit „Werkzeug testen“ (Aufruf plus Antwort auf das Werkzeugergebnis), die innerhalb ihrer Runde weiterverwenden kann. Mehrrundige Tests laufen deshalb über Open WebUI oder `curl`.
- Beschriftungen stammen aus der App: Einstellung „Gespräch weiterverwenden“ (Tab „Einstellungen“, standardmäßig an), Diagnose → „Modell testen“, Karte „Engine-Optimierung“ mit „Optimierung starten“, Tabs „Übersicht“, „Modelle“, „Diagnose“.
- **Zeitmessung mit `curl`:** Die Funktion misst die Zeit bis zum ersten Antwortteil (Time to first token) einer Folgenachricht nach einem langen Verlauf (etwa 1500 Token). Einmal in die PC-Shell einfügen (bash), danach `ttft` aufrufen:

```bash
export IP=<IP> KEY=<API-KEY> MODEL=<MODELL-ID>
LONG=$(for i in $(seq 1 120); do printf 'Ein Router verbindet Netzwerke miteinander und leitet Datenpakete anhand ihrer Zieladresse weiter. '; done)
post() { curl -sN "http://$IP:8080/v1/chat/completions" -H "Authorization: Bearer $KEY" -H 'Content-Type: application/json' -d "$1"; }
ttft() {
  # Runde 1: langer Verlauf, kurze Antwort ohne max_tokens (nur ein natürliches Ende wird weiterverwendet)
  local q1='Antworte danach nur mit dem Wort OK.'
  local b1; b1=$(jq -n --arg m "$MODEL" --arg l "$LONG $q1" '{model:$m,messages:[{role:"user",content:$l}]}')
  local a1; a1=$(post "$(echo "$b1" | jq '.stream=false')" | jq -r '.choices[0].message.content')
  echo "Antwort Runde 1: $a1"
  # Runde 2: Verlauf + Antwort + neue Frage, gemessen wird bis zum ersten Inhalts-Chunk
  local b2; b2=$(jq -n --arg m "$MODEL" --arg l "$LONG $q1" --arg a "$a1" \
    '{model:$m,stream:true,messages:[{role:"user",content:$l},{role:"assistant",content:$a},{role:"user",content:"Antworte jetzt nur mit dem Wort FERTIG."}]}')
  local t0; t0=$(date +%s.%N)
  post "$b2" | grep -m1 -E '"content":"[^"]' > /dev/null
  echo "Zeit bis zum ersten Token (Runde 2): $(echo "$(date +%s.%N) - $t0" | bc) s"
}
```

Gemessen wird nur Runde 2. `bc` muss installiert sein. `grep -m1` schließt den Stream früh, deshalb meldet die nächste Anfrage `started fresh (previous request did not finish)` (harmlos; betrifft Runde 1 des nächsten `ttft`-Aufrufs, nicht dessen Messung). Für „Wiederverwendung aus“ die Einstellung „Gespräch weiterverwenden“ ausschalten und `ttft` erneut aufrufen. Eine Runde 2 mit weiterverwendetem Verlauf ist im Protokoll an der Zeile `Conversation reused: … history tokens not read again` zu erkennen.

| # | Schritt | Erwartet | ✓ |
|---|---|---|---|
| 1 | **Mehrere Runden in Open WebUI, Weiterverwendung an:** Gemma 4 E2B laden (frisch geladen, damit Runde 1 sicher die erste Anfrage ist), Einstellung „Gespräch weiterverwenden“ prüfen (an). In Open WebUI einen neuen Chat beginnen, einen langen Text einfügen (etwa 1000 Wörter, z. B. einen Zeitungsartikel) mit der Bitte „Fasse das in drei Sätzen zusammen.“ Nach der Antwort Runde 2: „Und jetzt in einem Satz.“ Dauer beider Runden und die Protokoll-Zeilen notieren (alternativ `ttft` aus der Vorbereitung) | Runde 1: Protokoll `Conversation started fresh (first request)` (nur bei einem frisch geladenen Modell; sonst z. B. `history differs`). Runde 2: `Conversation reused: N history tokens not read again` mit N in der Größenordnung des langen Textes (hunderte bis über tausend Token). Runde 2 beginnt deutlich schneller als Runde 1 (Messung der Entwicklungsmaschine mit Gemma 4 E2B: 796 ms weiterverwendet gegenüber 3154 ms frisch; auf dem Handy mit langem Prompt ist der Unterschied größer). Die Antwort in Runde 2 passt inhaltlich zum Text. Falls Hintergrundanfragen von Open WebUI dazwischenkommen, siehe Schritt 10 | ☐ |
| 2 | **Weiterverwendung aus:** Einstellung „Gespräch weiterverwenden“ ausschalten (ohne Server-Neustart). In Open WebUI Schritt 1 mit neuem langen Text wiederholen (oder `ttft`) | Beide Runden `Conversation started fresh (reuse switched off)`, Runde 2 ist nicht schneller als Runde 1 (liest den ganzen Verlauf neu). Antworten wie vorher richtig. Danach Einstellung wieder einschalten und prüfen, dass Runde 2 wieder `Conversation reused` meldet (kein Neustart nötig) | ☐ |
| 3 | **Abbruch mitten in der Antwort:** In Open WebUI eine Anfrage mit langer Antwort starten („Schreibe eine lange Geschichte.“), nach einigen Sekunden mit dem Stopp-Knopf abbrechen, danach eine Folgefrage im selben Chat stellen | Folgeanfrage: `Conversation started fresh (previous request did not finish)`; die Antwort ist korrekt und bezieht sich nicht auf den abgebrochenen Rest. Kein Absturz, kein Fehler | ☐ |
| 4 | **Zwei Clients im Wechsel:** Open WebUI (Chat A) und `curl` (`ttft`, Gespräch B) abwechselnd: A1, B1 (`ttft`, beide Runden), A2, B2 (`ttft` erneut), A3. Alternativ zwei `curl`-Gespräche mit verschiedenen Texten | Jede Antwort passt zum eigenen Gespräch (kein Inhalt aus dem anderen Chat). Im Protokoll meldet jede Anfrage nach einem Wechsel `Conversation started fresh (history differs)`; Weiterverwendung gibt es nur, wenn zwei Anfragen desselben Gesprächs direkt aufeinander folgen. Der Speicher wächst nicht mit jedem Wechsel (Übersicht/Diagnose beobachten) | ☐ |
| 5 | **Zeit bis zum ersten Token, Weiterverwendung an:** Gemma 4 E2B laden, Einstellung an, in der PC-Shell den Block „Zeitmessung mit `curl`“ einfügen und `ttft` aufrufen (3 Mal, Werte notieren) | Protokoll bei Runde 2: `Conversation reused: N history tokens not read again`. Die Zeit bis zum ersten Token ist klein (ungefähr die Zeit, nur die neue Frage zu lesen) und schwankt zwischen den Wiederholungen kaum | ☐ |
| 6 | **Zeit bis zum ersten Token, Weiterverwendung aus:** Einstellung „Gespräch weiterverwenden“ ausschalten, `ttft` 3 Mal aufrufen, Werte notieren | Protokoll `Conversation started fresh (reuse switched off)` bei beiden Runden. Die Zeit bis zum ersten Token ist deutlich länger als in Schritt 5 (der Verlauf wird neu gelesen). Verhältnis Schritt 6 zu Schritt 5 notieren | ☐ |
| 7 | (optional) **Token-Zahl bleibt gleich:** Eine Anfrage wie Runde 2 nicht streamend senden und `usage` ansehen, einmal mit Weiterverwendung an, einmal aus | `usage.prompt_tokens` ist in beiden Fällen (nahezu) gleich: es zählt immer den ganzen Prompt, nicht nur die neue Nachricht | ☐ |
| 8 | (optional) **Kleines Modell:** Schritte 5 und 6 mit Qwen3.5 0.8B oder einem anderen kleinen Modell wiederholen | Gleiches Verhalten; der Abstand kann kleiner sein, weil das Lesen dort ohnehin schnell geht | ☐ |
| 9 | **Open WebUI, mehrere Runden:** Open WebUI mit PocketNode verbinden, Gemma 4 E2B wählen, einen neuen Chat beginnen, einen langen Text einfügen und 3 bis 4 Folgefragen stellen. Zeit bis zur ersten Antwort je Runde und die Protokoll-Zeilen notieren | Runde 1: `started fresh (first request)`. Spätere Chatrunden: `Conversation reused: N history tokens not read again`, N wächst von Runde zu Runde. Die Antworten sind richtig und beziehen sich auf den bisherigen Chat. Kommt trotz gleichem Verlauf `started fresh (history differs)`, den Verlauf (Anfrage-Inhalt, falls möglich) und die Runde notieren | ☐ |
| 10 | **Open WebUI, Hintergrundanfragen (Beobachtung):** Im selben Chat nach der ersten Antwort im Protokoll prüfen, ob Open WebUI zusätzliche Anfragen schickt (Chat-Titel, Tags, Folgefragen-Vorschläge). Sie laufen über dasselbe Modell und können die gemerkte Unterhaltung ersetzen. Notieren: Wie viele Anfragen kommen nach einer Antwort, und meldet die **nächste Chatrunde** danach `started fresh (history differs)` oder `started fresh (settings differ)` statt `Conversation reused`? | **Beobachtung für die Rückmeldung.** Wenn Hintergrundanfragen dazwischenkommen, startet die nächste Chatrunde frisch (Grund `history differs` oder `settings differ`; kein Fehler, nur kein Zeitgewinn). **Abhilfe:** In Open WebUI unter Admin → Einstellungen → Oberfläche ein eigenes „Aufgabenmodell“ („Task model“) wählen (z. B. ein kleines Modell oder ein anderes Modell) **oder** die Erzeugung von Titeln, Tags und Folgefragen ausschalten (dort derselbe Bereich). Danach Schritt 9 wiederholen: die nächste Chatrunde sollte wieder `Conversation reused` melden. Beide Ergebnisse (vorher/nachher) notieren | ☐ |
| 11 | **Open WebUI mit Werkzeugen:** Websuche einschalten (wie Stufe 7, Schritt 9) und eine Frage mit Suche stellen, danach eine Folgefrage | Die Suche funktioniert wie in Stufe 7. Die Folgeanfragen mit Werkzeugergebnissen laufen ohne Fehler; im Protokoll steht je Anfrage genau eine Zeile `reused` oder `started fresh (…)`. Die Antwort nach dem Werkzeugergebnis ist richtig | ☐ |
| 12 | **Chat bearbeiten (Open WebUI):** Eine frühere Nachricht im Chat bearbeiten oder eine Antwort neu erzeugen („Regenerate“) | Die Anfrage startet frisch (`started fresh (history differs)`), die Antwort ist richtig und bezieht sich nur auf den geänderten Verlauf, nicht auf den alten Stand | ☐ |
| 13 | **Langer Chat bis zum Kontextlimit (optional):** Den Chat so lange verlängern (oder sehr lange Texte einfügen), bis Verlauf und neue Nachricht nicht mehr in den Kontext passen | Im Protokoll `started fresh (context full)` bei der Anfrage, die nicht mehr passt; keine Fehlermeldung wegen der Weiterverwendung (ein evtl. Kontextfehler entspricht dem Verhalten ohne Weiterverwendung). Der Server läuft weiter | ☐ |
| 14 | **`granite-350m`, Ablehnung durch die Engine:** `granite-350m` laden und einen Chat mit mehreren Runden führen (Open WebUI oder `curl` mit Verlauf wie in `ttft`, mindestens 4 Runden). Danach das Protokoll nach der WARN-Zeile `conversation reuse refused by the engine … reading the full history again` durchsuchen und **zählen**, wie oft sie vorkommt (gesamt und pro Runde) | Alle Antworten kommen ohne Fehler, auch wenn die Engine die weiterverwendete Unterhaltung ablehnt: dann steht **eine** WARN-Zeile `reuse refused … reading the full history again`, und die Antwort kommt aus einer frischen Unterhaltung (kein 500, kein Abbruch, die Antwort ist richtig). Den Wortlaut des Fehlertextes in der WARN-Zeile notieren. **Bitte zurückmelden:** Anzahl der WARN-Zeilen je Modell (hier `granite-350m`, später auch Gemma 4 E2B und das zweite Modell) | ☐ |
| 15 | **WARN-Häufigkeit je Modell:** Mit Gemma 4 E2B und dem zweiten Modell jeweils einen Chat mit mindestens 5 Runden (Open WebUI oder `curl` mit Verlauf) führen und die WARN-Zeilen „reuse refused“ zählen | Bei Gemma 4 E2B sollte die WARN-Zeile **nie** vorkommen (die Messung auf der Entwicklungsmaschine lief ohne). Kommt sie bei einem Modell regelmäßig vor, ist das ein Hinweis, dass die Weiterverwendung bei diesem Modell nichts bringt (jede Runde liest dann zweimal an). Zahlen je Modell notieren | ☐ |
| 16 | **Optimierung, Speicherwerte:** Diagnose → Karte „Engine-Optimierung“ → „Optimierung starten“ (Gemma 4 E2B, Gerät vorher abkühlen lassen) und die Tabelle ansehen | Jede Zeile (auch die **CPU-Kandidaten**) zeigt einen Speicherwert „… MB“ größer als 0, nirgends „0 MB“ und nie ein negativer Wert. Die Werte sind plausibel (GPU und CPU in ähnlicher Größenordnung, mehrere hundert bis wenige tausend MB). Tabelle (Screenshot) notieren | ☐ |
| 17 | **Optimierung, Verfeinerung:** Nach dem Ende der Kandidaten zeigt die Tabelle weitere Zeilen für den Gewinner, z. B. „CPU · threads: 8 + spekulatives Decoding“ oder „… + YNNPACK“ (je nachdem, ob der Gewinner CPU oder GPU ist) | **Spekulatives Decoding:** nur bei einem Modell mit MTP-Drafter eine Messzeile mit Zeit; sonst die Zeile mit „nicht verfügbar“ (Ergebnis `UNAVAILABLE`, kein Fehler, kein Absturz). **YNNPACK:** nur bei einem CPU-Gewinner eine Zeile. **Wichtig, auf der Entwicklungsmaschine nicht prüfbar: YNNPACK-Ergebnis auf dem Handy notieren** (Zeile mit Zeit und „typische Anfrage … s“ im Vergleich zum Gewinner ohne Option: behalten / nicht schneller / nicht verfügbar). Das Ergebnis steht unter dem Gewinner: „Spekulatives Decoding an“ und/oder „YNNPACK an“ nur dann, wenn die Option mindestens 5 % schneller ist | ☐ |
| 18 | **Gewinner mit Optionen laden:** Falls in Schritt 17 eine Option behalten wurde: das Modell entladen und neu laden (oder Server neu starten), dann Diagnose → „Modell testen“ und eine Frage stellen. Die Geschwindigkeit (Token/s) mit der Zeile der Optimierung vergleichen | Das Modell lädt mit der Option (kein Fehler), die Antwort ist richtig, Geschwindigkeit entspricht in etwa der gemessenen. Wurde keine Option behalten: ohne Änderung wie bisher | ☐ |
| 19 | **Profil exportieren:** Karte „Engine-Optimierung“ → „Profil exportieren“. In der JSON-Datei prüfen, dass bei `choice` die Felder `speculativeDecoding` und `ynnpack` stehen, bei den Verfeinerungs-Kandidaten ebenfalls, und `refinementSkipped` | Felder wie in `profiles/README.md` beschrieben, `schemaVersion` bleibt 1. Datei (oder die relevanten Zeilen) notieren | ☐ |
| 20 | **Gerät zu warm (optional):** Optimierung direkt nach einer anderen langen Messung oder bei warmem Gerät starten, sodass die Verfeinerung nicht mehr abkühlen kann | Der Gewinner wird gespeichert, die Karte zeigt den Hinweis „Engine-Optionen nicht getestet – Gerät zu warm. Später erneut messen, um sie zu probieren.“, im Protokoll steht eine WARN-Zeile „engine options not tried: device too warm“. Später erneut messen, dann sollten die Optionen getestet werden. Ob der Hinweis kam: notieren | ☐ |

**Ergebnisse**

| Schritt | Beobachtung |
|---|---|
| 1 | Modell, Dauer Runde 1 / Runde 2, N bei „reused“: … |
| 2 | Beide Runden „started fresh (reuse switched off)“ (ja/nein), danach wieder „reused“ (ja/nein): … |
| 3 | Grund in der Protokoll-Zeile nach dem Abbruch, Antwort richtig (ja/nein): … |
| 4 | Antworten richtig, Gründe der Wechsel-Anfragen: … |
| 5 | Zeit bis zum ersten Token, Weiterverwendung an (3 Werte): … |
| 6 | Zeit bis zum ersten Token, Weiterverwendung aus (3 Werte): … |
| 7 | `prompt_tokens` an / aus: … |
| 9 | Dauer je Runde, Protokoll-Zeilen (reused / fresh mit Grund): … |
| 10 | Hintergrundanfragen nach einer Antwort (Anzahl, Art), nächste Runde danach „fresh“ (ja/nein); nach Aufgabenmodell bzw. Abschalten: wieder „reused“ (ja/nein): … |
| 11 | Suche funktioniert, Protokoll-Zeilen: … |
| 12 | Bearbeiten/Regenerate startet frisch, Antwort richtig (ja/nein): … |
| 14 | `granite-350m`: Anzahl WARN „reuse refused“, Wortlaut, Antworten richtig (ja/nein): … |
| 15 | Anzahl WARN „reuse refused“ je Modell (Gemma 4 E2B, zweites Modell): … |
| 16 | Speicherwerte je Kandidat (kein „0 MB“, nie negativ): … |
| 17 | Spekulatives Decoding (behalten / nicht schneller / nicht verfügbar); **YNNPACK** (behalten / nicht schneller / nicht verfügbar) mit Zeiten „typische Anfrage“ des Gewinners ohne und mit Option: … |
| 18 | Gewinner mit Option lädt und antwortet richtig (ja/nein), Token/s: … |
| 19 | Felder im exportierten Profil vorhanden (ja/nein): … |
| 20 | Hinweis „Gerät zu warm“ erschienen (ja/nein): … |

**Bitte zurückmelden:**

1. Die Zeiten bis zum ersten Token aus Schritt 5 und 6 (je 3 Werte, Weiterverwendung an und aus) mit Modell und ungefährer Prompt-Länge, dazu die Zeiten aus Schritt 1.
2. Den Protokoll-Auszug mit den Zeilen `Conversation reused …` und `Conversation started fresh (…)` aus den Schritten 1, 3, 4 und 9, vor allem Fälle, in denen ein erwartetes „reused“ als „fresh (history differs)“ erschien.
3. **Open WebUI (Schritt 10):** ob Titel-, Tag- und Folgefragen-Anfragen die Unterhaltung ersetzen (nächste Chatrunde „fresh“) und ob das Aufgabenmodell bzw. das Abschalten dieser Funktionen es behebt.
4. **Anzahl der WARN-Zeilen „reuse refused“ je Modell** (Schritte 14 und 15), mit dem Wortlaut des Fehlertextes.
5. **YNNPACK-Ergebnis auf dem Handy** (Schritt 17): behalten, nicht schneller oder nicht verfügbar, mit den Zeiten; ebenso für das spekulative Decoding (und ob das Modell einen MTP-Drafter hat).
6. Screenshot der Optimierungs-Tabelle (Schritt 16 und 17) mit den Speicherwerten und den Verfeinerungs-Zeilen, dazu das exportierte Profil (Schritt 19).
7. Ob der Hinweis „Gerät zu warm“ bei der Optimierung erschien (Schritt 20) und die ausgefüllte Ergebnis-Tabelle.
