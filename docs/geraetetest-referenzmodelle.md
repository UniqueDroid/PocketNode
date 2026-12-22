# Gerätetest Referenzmodelle – Pixel 7 Pro

Prüft die Abstimmung auf **Gemma 4 E2B** und **Qwen3.5 2B**: neue Messung, erhaltener Chat trotz Titel und Tags in Open WebUI, Werkzeuge für Qwen und die echte Kontextgröße. Das Update geht ohne Deinstallation.

**Ziele** (typische Anfrage: 1500 Token lesen, 300 schreiben): Gemma höchstens **18 s**, Qwen höchstens **35 s**. Bisher rechnerisch 22,5 s bei Gemma.

**Vorbereitung**

- Beide Dateien in den Modellordner legen. Die Größe muss genau stimmen, denn die ältere Gemma-Datei heißt gleich:
  - [gemma-4-E2B-it.litertlm](https://huggingface.co/litert-community/gemma-4-E2B-it-litert-lm/resolve/main/gemma-4-E2B-it.litertlm), 2.481.831.936 Bytes
  - [Qwen3.5-2B_int8_gpu_composite_v0200.litertlm](https://huggingface.co/litert-community/Qwen3.5-2B/resolve/main/Qwen3.5-2B_int8_gpu_composite_v0200.litertlm), 2.042.986.496 Bytes
- Den Dateinamen von Qwen nicht ändern: PocketNode erkennt das Modell am Anfang „Qwen3.5“.
- In den Einstellungen: Beschleuniger „Automatisch“, Kontextgröße 16k, „Gespräch weiterverwenden“ an.
- In Open WebUI: Titel-, Tag- und Folgefragen-Erzeugung **an**, Funktionsaufruf „Nativ“.
- Das Handy soll kühl sein und am Ladegerät hängen.

| # | Schritt | Erwartet | ✓ |
|---|---|---|---|
| 1 | **Gemma messen:** Tab „Diagnose“, „Engine-Optimierung“, Gemma wählen, „Optimierung starten“. Warten, bis sie fertig ist (länger als bisher, weil mehr gemessen wird) | Zeilen für CPU und GPU, danach der Gewinner „+ spekulatives Decoding“ und „+ adaptives spekulatives Decoding“. „typische Anfrage“ des Gewinners notieren (Ziel: höchstens 18 s) | ☐ |
| 2 | **Qwen messen:** dasselbe mit Qwen3.5 2B | GPU-Zeile mit Werten, „typische Anfrage“ notieren (Ziel: höchstens 35 s). Spekulatives Decoding ist „nicht verfügbar“, das ist richtig. Scheitert die GPU-Zeile, bitte den Text darunter notieren | ☐ |
| 3 | **Profil exportieren:** „Profil exportieren“ und die Datei hier im Projekt hochladen | Eine JSON-Datei mit beiden Modellen. Daraus wird das mitgelieferte Profil für das Pixel 7 Pro | ☐ |
| 4 | **Chat bleibt erhalten (Gemma):** Gemma laden. In Open WebUI einen neuen Chat beginnen, einen längeren Text einfügen und drei Fragen nacheinander stellen. Danach das Log ansehen | Vor der zweiten und dritten Antwort steht „Conversation reused: … history tokens not read again“, dazwischen „Conversation started separately (side request)“. Titel und Tags erscheinen in Open WebUI. Kein WARN „no second conversation“ | ☐ |
| 5 | **Vergleich ohne Wiederverwendung:** „Gespräch weiterverwenden“ ausschalten, denselben Ablauf wiederholen, danach wieder einschalten. Beide Male die Zeit bis zum ersten Wort der dritten Antwort stoppen | Mit Wiederverwendung höchstens ein Viertel der Zeit | ☐ |
| 6 | **Dasselbe mit Qwen:** Schritt 4 mit Qwen, Text höchstens eine Seite lang | Wie in Schritt 4. Stürzt die App ab oder steht „no second conversation“ im Log, bitte notieren | ☐ |
| 7 | **Kontext von Qwen:** Weboberfläche, „Übersicht“, während Qwen geladen ist | „4.096 Token · fest im Modell“, obwohl 16k eingestellt ist | ☐ |
| 8 | **Zu langer Text mit Qwen:** einen Text mit mehr als vier Seiten einfügen | Klare Meldung, dass die Eingabe länger als der Kontext ist (`context_length_exceeded`). Die nächste kurze Frage in einem neuen Chat funktioniert | ☐ |
| 9 | **Werkzeug mit Qwen:** „Diagnose“, Test-Chat, Schalter „Werkzeug testen“ an, fragen: „Wie spät ist es?“ | „Werkzeug aufgerufen: get_current_time“, dann eine Antwort mit der Uhrzeit. Kein `<tool_call>` im Text | ☐ |
| 10 | **Websuche mit Qwen (falls in Open WebUI eingerichtet):** eine aktuelle Frage mit eingeschalteter Websuche stellen | Open WebUI zeigt eine Suche an, danach folgt die Antwort. Bei langen Suchergebnissen kann der Kontext nicht reichen, dafür ist Gemma da | ☐ |
| 11 | **Gemma mit Werkzeug und Bild:** Schritt 9 mit Gemma, dazu im Web-Chat ein Foto beschreiben lassen | Funktioniert wie vorher | ☐ |
| 12 | **Tempo beim Schreiben (Gemma):** eine Programmieraufgabe und eine deutsche Erklärung stellen | Tokens/s je Antwort notieren | ☐ |

**Bitte zurückmelden:** die Zeiten aus 1, 2 und 5, die exportierte Datei aus 3 und alles, was anders war als erwartet.
