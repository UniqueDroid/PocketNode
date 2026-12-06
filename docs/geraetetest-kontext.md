# Gerätetest Kontextgröße und Fehlerdiagnose – Pixel 7 Pro

Ergänzt [die Liste aus Stufe 10](geraetetest-stufe-10.md). Updates gehen ohne Deinstallation. Geprüft wird die neue Einstellung „Kontextgröße“, die Behandlung von Modellen mit fester Größe, der ChatML-Ersatz für Modelle mit defekter Vorlage, „Trotzdem laden“ samt gemerktem Speicherbedarf und die bessere Fehlerdiagnose (Ursachenkette im Log, „Fehler · <Code>“ in „Letzte Anfragen“).

**Vorbereitung**

- APK aus dem letzten CI-Lauf (Artefakt `pocketnode-debug-apk`) per `adb install -r` über die alte Version
- Modelle (alle im Modellordner): `Gemma-4-E2B` (Kontext dynamisch), `DeepSeek-R1-Distill-Qwen-1.5B` mit `ekv4096` im Dateinamen (fester Kontext), `Qwen2.5_Coder_3B_It`, `qwen3_8b_mixed_int4`, `Qwen3.5-9B_mixed_int4_gpu_composite_v0200`, `Qwen3.5-4B_mixed_int4_gpu_composite_v0200`, `gemma-4-E4B-it`
- Geräte: Handy, PC (Laptop) im selben WLAN mit Browser, Open WebUI (Verbindung zu PocketNode wie bisher), `curl`
- Logcat mitschneiden: `adb logcat -s PocketNode litert`; die Protokoll-Zeilen stehen auch in der Weboberfläche unter „Log“ und in der App unter „Diagnose“. In der Weboberfläche zeigt ein Klick auf eine Protokollzeile die Details (Ursachenkette).
- In den Befehlen `<IP>` (Adresse aus der Übersicht), `<SCHLÜSSEL>` (ein API-Schlüssel) und `<MODELL-ID>` ersetzen. Port 8080, falls geändert.
- Beschriftungen: App, Tab „Einstellungen“: „Kontextgröße“ (Auswahl 4k, 8k, 16k, 32k, 64k, 128k; Hinweis „Gilt ab dem nächsten Laden eines Modells …“); Tab „Modelle“: Schaltfläche „Trotzdem laden“. Weboberfläche: Seite „Einstellungen“: „Kontextgröße“ (Werte „4096 Token“ bis „131072 Token“); Seite „Übersicht“: Zeile „Kontext <N> Token“, bei festem Wert zusätzlich „fest im Modell“, dazu „Speicher App + Modell“ und „Letzte Anfragen“; Seite „Modelle“: „Trotzdem laden“; Seite „Log“.
- Hinweis zur Anzeige: Die Kontextzeile steht nur in der **Weboberfläche** (Übersicht). In der App steht die Größe im Protokoll (Zeile „Model '…' loaded on … with a context of … tokens“, bei festem Wert „with a fixed context of … tokens“).
- Kontext-Test per curl (Schritte 4, 5, 13), langer Text mit etwa 6000 Token (das ist größer als 4096):

```bash
LONG=$(python3 -c "print('Das ist ein Satz zum Füllen des Kontexts. ' * 900)")
curl -s http://<IP>:8080/v1/chat/completions \
  -H "Authorization: Bearer <SCHLÜSSEL>" -H 'Content-Type: application/json' \
  -d "{\"model\":\"<MODELL-ID>\",\"max_tokens\":32,\"messages\":[{\"role\":\"user\",\"content\":\"$LONG Fasse zusammen.\"}]}"
```

- **Der gemerkte Speicherbedarf** (Schritt 11) hat keine eigene Anzeige. Er steckt im nächsten Ablehnungstext („N MB nötig, M MB frei“) und in der Protokollzeile von „Trotzdem laden“ (`Loading model '…' anyway, memory check skipped: N MB needed, M MB free`). Verglichen wird er mit „Speicher App + Modell“ der Übersicht nach dem Laden (Zunahme gegenüber dem Wert vor dem Laden).
- Die Schritte 1 bis 4 prüfen die Einstellung und feste Größen, 5 bis 6 lange Chats, 7 bis 8 die Vorlage, 9 bis 12 „Trotzdem laden“ und den gemerkten Bedarf, 13 bis 15 die Fehlerdiagnose.

| # | Schritt | Erwartet | ✓ |
|---|---|---|---|
| 1 | **Standardwert:** Update installieren, App öffnen, Tab „Einstellungen“ ansehen. Server starten, `Gemma-4-E2B` laden (Beschleuniger wie gewohnt). Weboberfläche → „Übersicht“ und Protokoll ansehen | Die Einstellung „Kontextgröße“ steht auf **16k** (Weboberfläche: „16384 Token“) mit dem Hinweis „Gilt ab dem nächsten Laden …“. Die Übersicht zeigt „Kontext 16.384 Token“ **ohne** „fest im Modell“. Das Protokoll hat eine INFO-Zeile „Model 'Gemma-4-E2B' loaded on … with a context of 16384 tokens“ | ☐ |
| 2 | **Auf 32768 stellen:** Kontextgröße auf **32k** stellen. Die Übersicht noch einmal ansehen, **ohne** neu zu laden. Dann das Modell entladen und wieder laden | Vor dem Neuladen zeigt die Übersicht weiter 16.384 (die Einstellung gilt erst ab dem nächsten Laden). Nach dem Neuladen steht dort „Kontext 32.768 Token“, im Protokoll „with a context of 32768 tokens“. Den Wert dieser Einstellung in App und Weboberfläche vergleichen: beide zeigen dasselbe | ☐ |
| 3 | **Fester Kontext:** `DeepSeek-R1-Distill-Qwen-1.5B` (`ekv4096`) laden, die Einstellung steht auf 32k. Übersicht und Protokoll ansehen | Übersicht: **„Kontext 4.096 Token · fest im Modell“**. Protokoll: „loaded on … with a fixed context of 4096 tokens“. Kein WARN wegen einer Verkleinerung (die Einstellung wird bei diesem Modell nicht angewendet) | ☐ |
| 4 | **Zu langer Chat bei festen 4096 (provozierter Fehler):** Mit `DeepSeek-R1-Distill-Qwen-1.5B` den Kontext-Test per curl senden (langer Text, siehe Vorbereitung). Danach „Letzte Anfragen“ in der Übersicht und das Protokoll ansehen | HTTP 400 mit `code` **`context_length_exceeded`**. In „Letzte Anfragen“ steht die Zeile mit **„Fehler · context_length_exceeded“**. Im Protokoll genau **eine** WARN-Zeile „Request failed at /v1/chat/completions: context_length_exceeded (model …)“ (WARN, weil 400), nicht zwei und kein ERROR. Das Modell bleibt geladen | ☐ |
| 5 | **Langer Chat in Open WebUI mit Qwen3.5-4B:** Einstellung auf 16k oder 32k, `Qwen3.5-4B_mixed_int4_gpu_composite_v0200` laden. Übersicht ansehen. In Open WebUI einen langen Chat führen (z. B. einen langen Text einfügen, der über 4096 Token liegt, danach 2 bis 3 Folgefragen) | **Ist die Datei dynamisch** (Übersicht ohne „fest im Modell“): der Chat läuft ohne `context_length_exceeded`, die Übersicht zeigt die gewählte Größe oder, nach Verkleinerung (Schritt 6), die erreichte. **Ist die Datei fest** („fest im Modell“ steht dort): Fehler ab dem Überschreiten ist dann richtig; Wert der festen Größe notieren | ☐ |
| 6 | **Verkleinerung („step-down“):** Einstellung auf **128k** (131072) stellen. Nacheinander `Qwen3.5-4B…` und `gemma-4-E4B-it` laden. Bei jedem Protokoll und Übersicht ansehen. Danach mit CPU wiederholen (Einstellung „Beschleuniger“: CPU) | Reicht der Speicher oder die Engine für 131072 nicht, steht je Schritt ein **WARN** „Model '…' did not start on <GPU/CPU> with a context of 131072 tokens; trying 65536“ (und weiter 32768 …), pro Beschleuniger wird einzeln verkleinert. Die INFO-Zeile „loaded on …“ nennt die **erreichte** Größe, die Übersicht zeigt sie ebenfalls. Notieren: Modell, Beschleuniger, erreichte Größe, Anzahl der WARN-Zeilen. Kein Absturz der App | ☐ |
| 7 | **Qwen2.5-Coder, ChatML-Ersatz:** Einstellung wieder auf 16k. `Qwen2.5_Coder_3B_It` laden. In Open WebUI oder im Web-Chat zwei bis drei Fragen stellen (z. B. „Schreibe eine Python-Funktion für Fibonacci.“) | Das Modell antwortet sinnvoll (kein Fehler `internal_error`). Im Protokoll steht **genau ein** WARN „Model '…': its chat template does not work with this runtime; using the built-in ChatML template until it is unloaded“. Bei der zweiten und dritten Frage erscheint er **nicht** noch einmal | ☐ |
| 8 | **ChatML-Ersatz bleibt bis zum Entladen:** Das Modell aus Schritt 7 entladen und wieder laden, danach eine Frage stellen. Danach ein anderes Modell mit gewöhnlicher Vorlage (z. B. Gemma-4-E2B) laden und fragen | Nach dem erneuten Laden meldet das Protokoll den WARN **einmal neu** (der Ersatz wird erst beim ersten Fehler wieder nötig). Gemma-4-E2B zeigt **keinen** Vorlagen-WARN | ☐ |
| 9 | **Zu wenig Speicher, beide Zahlen:** Genug App-Speicher belegen (z. B. andere große Apps im Hintergrund offen lassen) und `Qwen3.5-9B_mixed_int4_gpu_composite_v0200` laden (App: Tab „Modelle“; Weboberfläche: Seite „Modelle“). Falls es von selbst passt, `qwen3_8b_mixed_int4` oder mehr Apps im Hintergrund versuchen | Das Laden wird abgelehnt mit „Nicht genug freier Speicher für „<Modell>“: N MB nötig, M MB frei“ (**beide Zahlen**, in App und in der Weboberfläche gleich). Daneben steht die Schaltfläche **„Trotzdem laden“** mit dem Hinweis „Kann fehlschlagen, wenn der Speicher wirklich nicht reicht.“. Über die API: `503 insufficient_memory` (Meldung mit denselben Zahlen) | ☐ |
| 10 | **„Trotzdem laden“:** In der App „Trotzdem laden“ antippen. Nach dem Laden: Übersicht, Protokoll. Eine Frage stellen | Das Modell lädt (oder scheitert mit einer klaren Meldung statt Absturz; dann Meldung notieren). Das Protokoll enthält vorher „Loading model '…' anyway, memory check skipped: N MB needed, M MB free“, danach „loaded on …“. Wiederholen mit `qwen3_8b_mixed_int4` in der **Weboberfläche** (Seite „Modelle“, „Trotzdem laden“): gleiches Verhalten | ☐ |
| 11 | **Gemerkter Speicherbedarf (Vergleich):** Vor dem Laden in der Übersicht „Speicher App + Modell“ notieren (A). Das Modell aus Schritt 10 (9B oder 8B) mit „Trotzdem laden“ laden und den Wert danach ablesen (B); Zunahme = B − A. Dann entladen und **erneut laden ohne „Trotzdem“** (Schritt 12): wenn dabei wieder abgelehnt wird, ist die Zahl „N MB nötig“ der **gemerkte Wert**; sonst die Zahl aus einer späteren Ablehnung (anderes Modell nach Neustart, Speicher wieder belegen) nehmen | Die Zahl „N MB nötig“ nach dem ersten Laden ist **nahe an der gemessenen Zunahme B − A** (Abweichung bis etwa 10 bis 15 %, gern notieren), und deutlich anders als die erste Schätzung aus Schritt 9, falls diese sich unterschied. Der Wert bleibt auch nach einem App-Neustart (Schritt 12, zweiter Teil) gleich | ☐ |
| 12 | **Beim nächsten Mal ohne Schaltfläche:** Nach Schritt 10 das Modell entladen und über das normale „Laden“ erneut laden. Danach die App ganz beenden (aus der Aufgabenliste wischen), starten, Server starten und noch einmal laden | Das Modell lädt **ohne** Ablehnung und ohne „Trotzdem laden“ (der gemerkte Wert zeigt, dass es passt); nach dem App-Neustart ebenfalls (der Wert liegt im DataStore, Schlüssel `measured_memory`). Reicht der Speicher in einer anderen Lage wieder nicht, erscheint die Ablehnung mit dem Wert aus Schritt 11 | ☐ |
| 13 | **Fehlerdiagnose Gemma-4-E4B (Ursachenkette):** `gemma-4-E4B-it` mit Beschleuniger **GPU** laden; scheitert das Laden (oder die Verkleinerung auf CPU), in der Weboberfläche unter „Log“ die Fehlerzeile anklicken und die **Details** lesen. Auch in der App unter „Diagnose“ ansehen | Die Details zeigen die **Ursachenkette** (mehrere Einträge „Caused by …“ oder gleichwertig), darunter die **Ursache des CPU-Versuchs** (nicht nur die GPU-Meldung und nicht nur eine allgemeine Hülle). Die Fehlerzeile erscheint nicht doppelt. Notieren: Wortlaut der letzten Ursache. Lädt das Modell wider Erwarten ohne Fehler, Schritt mit GPU und Kontext 128k wiederholen | ☐ |
| 14 | **Eine Zeile je fehlgeschlagene Anfrage, Pegel:** Mit einem Modell geladen (Gemma-4-E2B) nacheinander: (a) Anfrage mit unbekanntem Modellnamen (`"model":"gibt-es-nicht"`), (b) Anfrage ohne `messages`, (c) Anfrage mit falschem API-Schlüssel, (d) wenn möglich einen 5xx (z. B. Modell mit Absicht entladen und `no_model` abwarten oder heißes Gerät). Danach das Protokoll ansehen | Je Anfrage **genau eine** Zeile „Request failed at <Pfad>: <Code> (model …)“. **WARN** bei 4xx (a bis c: `model_not_found`, `messages_required`, `invalid_api_key`), **ERROR** bei 5xx (d: z. B. `no_model`). In „Letzte Anfragen“ steht jeweils „Fehler · <Code>“ (englisch „error · <code>“). Erfolgreiche und abgebrochene Anfragen zeigen **keinen** Code | ☐ |
| 15 | **Englische Oberfläche:** Browser auf Englisch stellen, Weboberfläche neu laden. Übersicht, Einstellungen, Modelle ansehen. App-Sprache auf Englisch stellen und „Einstellungen“ ansehen (optional) | „Context size“ mit Hinweis „Takes effect the next time a model is loaded …“, „… tokens“, „fixed by the model“ bei festem Kontext, „Load anyway“, Ablehnung „Not enough free memory for '<model>': N MB needed, M MB free“. Alles ohne abgeschnittenen Text oder Überlauf (Handy) | ☐ |

**Ergebnisse**

| Schritt | Beobachtung |
|---|---|
| 1 | Standard 16k (ja/nein), Übersicht „16.384“ (ja/nein), Protokollzeile (ja/nein): … |
| 2 | Übersicht vor dem Neuladen noch alt (ja/nein), nach dem Neuladen 32.768 (ja/nein): … |
| 3 | DeepSeek „fest im Modell“ (ja/nein), Protokoll „fixed context“ (ja/nein), kein Verkleinerungs-WARN (ja/nein): … |
| 4 | `context_length_exceeded` (ja/nein), „Fehler · …“ in der Tabelle (ja/nein), genau ein WARN (ja/nein): … |
| 5 | Qwen3.5-4B dynamisch oder fest, langer Chat ohne Fehler (ja/nein), Größe: … |
| 6 | Modell/Beschleuniger, erreichte Größe, Anzahl WARN, Absturz (nein erwartet): … |
| 7 | Qwen2.5-Coder antwortet (ja/nein), ein WARN (ja/nein), kein weiterer bei Folgefragen (ja/nein): … |
| 8 | WARN nach Neuladen wieder (ja/nein), Gemma ohne Vorlagen-WARN (ja/nein): … |
| 9 | Ablehnung mit beiden Zahlen: N … MB, M … MB, „Trotzdem laden“ sichtbar (ja/nein), App und Web gleich (ja/nein): … |
| 10 | Geladen mit „Trotzdem“ (ja/nein, sonst Meldung), Protokollzeile „anyway“ (ja/nein), Weboberfläche gleich (ja/nein): … |
| 11 | A … MB, B … MB, Zunahme … MB, gemerkter Wert „N MB nötig“ … MB, Abweichung … %: … |
| 12 | Zweites Laden ohne Schaltfläche (ja/nein), nach App-Neustart (ja/nein): … |
| 13 | Ursachenkette sichtbar (ja/nein), CPU-Ursache enthalten (ja/nein), letzte Ursache im Wortlaut: … |
| 14 | Je Anfrage eine Zeile (ja/nein), WARN bei 4xx / ERROR bei 5xx (ja/nein), Codes in der Tabelle (ja/nein): … |
| 15 | Englische Texte vollständig (ja/nein), Layout am Handy (ja/nein): … |

**Bitte zurückmelden:**

1. **Kontextgröße (Schritte 1 bis 3, 6):** Standard 16k, Wechsel auf 32k nach dem Neuladen, feste Größe beim DeepSeek, erreichte Größen und WARN-Zeilen bei 128k (Modell, Beschleuniger).
2. **Langer Chat (Schritte 4, 5):** `context_length_exceeded` bei 4096 mit „Fehler · …“ und genau einem WARN; ob Qwen3.5-4B dynamisch ist und der lange Chat ohne Fehler lief.
3. **Vorlage (Schritte 7, 8):** Qwen2.5-Coder antwortet, ein WARN, nach Neuladen wieder.
4. **Speicher (Schritte 9 bis 12):** beide Zahlen in der Ablehnung, „Trotzdem laden“ in App und Web, A, B, Zunahme und gemerkter Wert (Abweichung), Verhalten beim nächsten Laden und nach App-Neustart.
5. **Diagnose (Schritte 13, 14):** Ursachenkette von Gemma-4-E4B mit CPU-Ursache (Wortlaut), Pegel WARN/ERROR und eine Zeile je Anfrage.
6. **Texte und Layout (Schritt 15):** Ungereimtheiten in Deutsch, Englisch und am Handy.
