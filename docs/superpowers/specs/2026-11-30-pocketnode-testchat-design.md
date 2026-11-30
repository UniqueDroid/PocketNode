# PocketNode – Test-Chat im Diagnose-Tab

Kurzes Design für eine kleine Änderung. Grundlage: [Haupt-Design](2026-11-27-pocketnode-design.md).

## Zweck

Jan will Modelle und Server direkt am Pixel prüfen, ohne zweites Gerät, curl oder Open WebUI: beim Gerätetest, beim Debuggen und zur Diagnose. **[Jan]**

- **Ziel:** Eine Frage stellen, die Antwort live sehen, Messwerte ablesen. Funktioniert der Test-Chat, aber ein Client im WLAN nicht, liegt das Problem im Netz und nicht im Server.
- **Nicht-Ziel:** Ein Chat für den Alltag. Kein Verlauf, keine gespeicherten Gespräche, keine Formatierung (Markdown). Die App bleibt ein Server. **[Jan]**
- **Anti-Ziel:** Ein zweiter Weg zur Engine, der sich anders verhält als die API. Der Test muss genau das zeigen, was ein echter Client bekommt.

## Ansätze

| | Weg | Abwägung |
|---|---|---|
| A | Direkt an den `EngineManager` | Wenig Code, reine Modellleistung; prüft aber API-Key, JSON und Streaming nicht |
| **B** | **Über die eigene API auf `127.0.0.1`** | Verhält sich wie ein echter Client; etwas mehr Code, Server muss laufen |

**Gewählt: B.** **[Jan]** A fällt weg, weil Fehler in der API-Schicht unentdeckt blieben.

## Verhalten

- **Ort:** Karte „Modell testen“ im Diagnose-Tab, über dem Protokoll. **[Jan]**
- **Bedienung:** Ein Eingabefeld, „Senden“, während der Antwort „Stopp“. Die Antwort erscheint Token für Token. Jede Frage steht für sich (kein Verlauf).
- **Anfrage:** `POST http://127.0.0.1:<Port>/v1/chat/completions` mit `stream: true`, `stream_options.include_usage: true`, `max_tokens: 512`, ohne `model` (der Server nimmt das ausgewählte bzw. geladene Modell). Header `Authorization: Bearer <API-Key>` aus den Einstellungen, entfällt bei abgeschalteter Authentifizierung.
- **Messwerte unter der Antwort:** HTTP-Status, Modell (aus der Antwort), Zeit bis zum ersten Token, Gesamtzeit, Antwort-Token (aus `usage`), Token/s für die Erzeugung (Token ÷ Zeit ab dem ersten Token).
- **Stopp:** Bricht die Verbindung ab. Der Server beendet die Generierung dann wie bei jedem Client, der auflegt.
- **Fehler:**
  - Server läuft nicht oder keine Verbindung → „Server läuft nicht“.
  - OpenAI-Fehler (Status ≠ 200 oder Fehler-Ereignis im Stream) → Code und Meldung, z. B. `too_hot`, `no_model`, `insufficient_memory`.
- **Protokoll:** Jeder Test schreibt eine Zeile ins Protokoll: Status, Token, Token/s oder der Fehlercode.

## Vom Design festgelegt (meine Entscheidungen)

- Kein neues Paket: `HttpURLConnection` auf `Dispatchers.IO`, SSE-Zeilen selbst lesen. Der Kern (`:core`) bleibt unverändert.
- Ein `TestChatClient` in der App liefert die Antwort als `Flow` von Ereignissen (Text, Messwerte, Fehler). Ein eigenes `DiagnosisViewModel` hält den Zustand, damit eine laufende Antwort einen Tab-Wechsel übersteht.
- Getestet wird der Client gegen einen echten PocketNode-Server mit `FakeBackend` im JVM-Test, wie in den `ServerController`-Tests.
- `max_tokens` fest auf 512. Lange Antworten sind für einen Test nicht nötig und würden das Gerät unnötig aufheizen.

## Dem Umsetzer überlassen

Layout der Karte, Texte im Rahmen der bestehenden Strings, Name der Ereignis-Klassen.
