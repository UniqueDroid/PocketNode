# Gerätetest Stufe 10 – Pixel 7 Pro

Ergänzt [die Liste aus Stufe 9](geraetetest-stufe-9.md). Updates gehen ohne Deinstallation. Stufe 10 bringt Bilder: Modelle mit Sehfähigkeit (Gemma 4 E2B) lesen Fotos, Screenshots und Diagramme, über Open WebUI, über den Chat der Weboberfläche und über die API. Neu ist auch der Schalter „Internetzugriff“, denn Bildlinks lädt PocketNode selbst herunter.

**Vorbereitung**

- APK aus dem letzten CI-Lauf (Artefakt `pocketnode-debug-apk`) per `adb install -r` über die alte Version
- Modelle: Gemma 4 E2B (mit Bildern), dazu mindestens ein Modell **ohne** Bilder (Qwen, DeepSeek oder granite)
- Geräte: Handy, PC (Laptop) im selben WLAN mit Chrome oder Firefox, `curl`, Open WebUI (Verbindung zu PocketNode wie bisher)
- Testbilder auf dem Laptop (und ein Foto auf dem Handy): `foto.jpg` (ein Foto mit klar erkennbaren Gegenständen, gern direkt von einer Handykamera, hochkant aufgenommen), `screenshot.png` (Screenshot mit viel Text, z. B. eine Webseite oder ein Terminal), `diagramm.png` (ein Balken- oder Flussdiagramm), vier weitere beliebige Bilder `b1.jpg` bis `b4.jpg`, `text.txt` (irgendeine Textdatei, benannt als `falsch.png`: `cp text.txt falsch.png`)
- Ein öffentlich erreichbarer Bildlink (`https://…/bild.jpg`, direkt auf die Bilddatei, kein HTML) und ein Link auf einen Webserver im Heimnetz (z. B. `http://<IP-Laptop>:8000/foto.jpg` mit `python3 -m http.server 8000` im Ordner der Testbilder)
- Logcat mitschneiden: `adb logcat -s PocketNode litert`; die Protokoll-Zeilen stehen auch in der Weboberfläche unter „Log“ und in der App unter „Diagnose“
- In den Befehlen `<IP>` (Adresse aus der Übersicht), `<SCHLÜSSEL>` (ein API-Schlüssel) und `<MODELL-ID>` ersetzen. Port 8080, falls geändert. Das Modell muss geladen sein, sonst dauert die erste Antwort länger.
- Beschriftungen: App, Tab „Einstellungen“: „Internetzugriff“ (Schalter, standardmäßig an); Tab „Modelle“: Marke „Bilder“ hinter Modellen mit Sehfähigkeit (nur sichtbar, solange der Server läuft). Weboberfläche: Seite „Einstellungen“: „Internetzugriff“; Seite „Modelle“: „Bilder“; Seite „Chat“: Schaltfläche „Bild hinzufügen“, Modellauswahl „<Modell> · Bilder“ (englisch „Images“, „Add image“).
- **Die curl-Prüfungen:**

```bash
# Modellliste: Modelle mit Bildern tragen "capabilities":["vision"], die anderen kein Feld
curl -s -H "Authorization: Bearer <SCHLÜSSEL>" http://<IP>:8080/v1/models

# Winziges PNG (64x64, rot) mit einem Einzeiler erzeugen (python3) und als data:-URL senden
B64=$(python3 -c "import zlib,struct,base64;c=lambda t,d:struct.pack('>I',len(d))+t+d+struct.pack('>I',zlib.crc32(t+d));w=h=64;raw=b''.join(b'\\x00'+b'\\xff\\x00\\x00'*w for _ in range(h));print(base64.b64encode(b'\\x89PNG\\r\\n\\x1a\\n'+c(b'IHDR',struct.pack('>IIBBBBB',w,h,8,2,0,0,0))+c(b'IDAT',zlib.compress(raw))+c(b'IEND',b'')).decode())")
curl -s http://<IP>:8080/v1/chat/completions \
  -H "Authorization: Bearer <SCHLÜSSEL>" -H 'Content-Type: application/json' \
  -d "{\"model\":\"<MODELL-ID>\",\"messages\":[{\"role\":\"user\",\"content\":[{\"type\":\"text\",\"text\":\"Welche Farbe hat das Bild?\"},{\"type\":\"image_url\",\"image_url\":{\"url\":\"data:image/png;base64,$B64\"}}]}]}"

# Mit einem echten Foto als data:-URL (statt des winzigen PNG)
B64=$(base64 -w0 foto.jpg)   # macOS: base64 -i foto.jpg
curl -s http://<IP>:8080/v1/chat/completions \
  -H "Authorization: Bearer <SCHLÜSSEL>" -H 'Content-Type: application/json' \
  -d "{\"model\":\"<MODELL-ID>\",\"messages\":[{\"role\":\"user\",\"content\":[{\"type\":\"text\",\"text\":\"Beschreibe das Bild.\"},{\"type\":\"image_url\",\"image_url\":{\"url\":\"data:image/jpeg;base64,$B64\"}}]}]}"

# Bildlink (PocketNode lädt das Bild herunter)
curl -s http://<IP>:8080/v1/chat/completions \
  -H "Authorization: Bearer <SCHLÜSSEL>" -H 'Content-Type: application/json' \
  -d '{"model":"<MODELL-ID>","messages":[{"role":"user","content":[{"type":"text","text":"Was ist zu sehen?"},{"type":"image_url","image_url":{"url":"https://…/bild.jpg"}}]}]}'
```

Bei Fehlern antwortet die API mit HTTP 400 und `{"error":{"message":…,"type":…,"code":"…"}}`. Die Codes: `too_many_images`, `image_too_large`, `unsupported_image`, `image_download_failed`, `images_not_supported`, `internet_disabled`, `image_not_allowed_here`.

- Die Schritte 1 bis 3 prüfen Update und Modellmarken, 4 bis 8 Bilder über Open WebUI, 9 bis 14 den Chat der Weboberfläche, 15 bis 17 Bildlinks und den Internetschalter, 18 bis 21 Fehlerfälle und Grenzen, 22 bis 25 Wiederverwendung, Zeiten und Speicher, 26 die Kopierschaltfläche, 27 die Beobachtung der GPU. Optionale Schritte sind mit „(optional)“ markiert.

| # | Schritt | Erwartet | ✓ |
|---|---|---|---|
| 1 | **Update:** APK installieren, App öffnen, Server starten, Gemma 4 E2B laden. Tab „Modelle“ ansehen. Danach den Server stoppen und die Liste wieder ansehen | Gemma 4 E2B trägt die Marke **„Bilder“**, Modelle ohne Sehfähigkeit (Qwen, DeepSeek, granite) nicht. Bei gestopptem Server fehlt die Marke (sie gilt nur, solange der Server läuft; das ist so gewollt). Nichts anderes hat sich geändert, Open WebUI antwortet auf eine Textfrage wie vorher | ☐ |
| 2 | **`/v1/models`:** `curl` auf `/v1/models` (siehe Vorbereitung) | Gemma 4 E2B hat `"capabilities":["vision"]`, die Modelle ohne Bilder haben **kein** Feld `capabilities`. Open WebUI listet weiter alle Modelle | ☐ |
| 3 | **Marken in der Weboberfläche:** Seite „Modelle“ und Seite „Chat“ (Modellauswahl) öffnen. Browser auf Englisch stellen und wiederholen (optional) | Gemma zeigt „Bilder“ (englisch „Images“), in der Auswahl steht „Gemma … · Bilder“. Modelle ohne Sehfähigkeit tragen nichts | ☐ |
| 4 | **Open WebUI, Vorbereitung:** In Open WebUI in den Einstellungen des Modells Gemma 4 E2B die Funktion „Vision“ einschalten (sonst bietet Open WebUI kein Bild-Hochladen an). Neuen Chat öffnen | Im Eingabefeld gibt es die Möglichkeit, ein Bild hochzuladen | ☐ |
| 5 | **Open WebUI, Foto:** `foto.jpg` hochladen, fragen „Beschreibe das Bild.“. Antwortzeit notieren | Die Antwort beschreibt die Gegenstände richtig (kein „ich sehe kein Bild“). Im Protokoll steht die Anfrage ohne Fehler; die erste Antwort mit Bild kann länger dauern (Schritt 22) | ☐ |
| 6 | **Open WebUI, Screenshot:** `screenshot.png` hochladen, fragen „Lies den Text im Bild vor.“ | Der Text wird im Wesentlichen richtig wiedergegeben (einzelne Fehler bei kleiner Schrift sind in Ordnung; notieren, wie gut) | ☐ |
| 7 | **Open WebUI, Diagramm:** `diagramm.png` hochladen, fragen „Erkläre das Diagramm.“ | Achsen, Beschriftungen und die Aussage werden sinnvoll wiedergegeben, Werte ungefähr (±10 %) | ☐ |
| 8 | **Open WebUI, mehrere Bilder:** In einer Nachricht `b1.jpg` und `b2.jpg` zusammen hochladen, fragen „Was haben die Bilder gemeinsam?“ | Die Antwort bezieht sich auf beide Bilder, kein Fehler | ☐ |
| 9 | **Web-Chat, Foto:** Weboberfläche → „Chat“ → „Neuer Chat“, Modell Gemma 4 E2B. Mit „Bild hinzufügen“ `foto.jpg` wählen, „Beschreibe das Bild.“ senden. Das Foto vorher hochkant aufgenommen: Vorschau und Antwort ansehen | Eine Vorschau (Chip) erscheint vor dem Senden, im Verlauf steht ein Vorschaubild. Das Bild steht **aufrecht** (EXIF-Ausrichtung ist angewendet), die Antwort passt. In „Letzte Anfragen“ steht „Web-Chat“ | ☐ |
| 10 | **Web-Chat, Screenshot und Diagramm:** `screenshot.png` und danach `diagramm.png` wie in Schritt 6 und 7, in je einem neuen Chat | Text und Diagramm werden wie bei Open WebUI gelesen. Die Ränder des Screenshots sind lesbar (Verkleinerung auf 1600 Pixel an der langen Seite verändert den Text nicht merklich) | ☐ |
| 11 | **Hineinziehen und Einfügen:** Ein Bild per Drag & Drop in das Chatfenster ziehen. Dann am Laptop einen Screenshot in die Zwischenablage kopieren und im Eingabefeld einfügen (Strg+V). Dann einen **Text mit Bild** aus einer Webseite kopieren und einfügen | Hineinziehen und Einfügen eines reinen Bildes erzeugen je einen Bild-Chip. Beim Einfügen von Webseitentext mit Bildern erscheint nur der **Text**, kein Chip | ☐ |
| 12 | **Chat am Handy:** Den Chat im Handy-Browser öffnen (nicht auf dem Pixel selbst, sondern auf einem zweiten Gerät oder auf dem Pixel) und ein Foto aus der Kamera oder Galerie wählen | Die Auswahl bietet Fotos an, das Bild wird verkleinert und beantwortet. Die Oberfläche läuft nicht über den Rand | ☐ |
| 13 | **Bilder bleiben im Browser:** Chat mit Bild führen, Seite neu laden. Danach den Chat über eine andere Adresse öffnen (z. B. IP statt Name oder anderer Port) | Nach dem Neuladen sind die Vorschaubilder noch da. Unter einer anderen Adresse (und im privaten Fenster) ist der Chat samt Bildern leer: Bilder liegen je Browser und je Adresse in IndexedDB. Ein Chat, dessen Bilder fehlen, zeigt „Bild nicht mehr in diesem Browser“ und die Meldung „Starte einen neuen Chat.“ | ☐ |
| 14 | **Chat über einfaches HTTP ohne IndexedDB (optional):** Den Chat in einem privaten Fenster eines Browsers öffnen, der IndexedDB dort sperrt (z. B. Firefox privat), und ein Bild senden | Das Bild lässt sich in dieser Sitzung senden, über der Eingabe steht ein Hinweis „Bilder werden nicht gespeichert: …“. Nach dem Neuladen sind die Bilder weg | ☐ |
| 15 | **Bildlink (Internet an):** Weboberfläche oder App: „Internetzugriff“ ist an. Mit curl einen Bildlink senden (siehe Vorbereitung, `https://…/bild.jpg`). Hinweis: Open WebUI lädt Bilder selbst hoch und schickt sie als `data:`; der Link-Download wird deshalb nur mit curl geprüft | Antwort beschreibt das Bild. Im Protokoll kein Fehler. Auch ein Link auf den Webserver im Heimnetz (`http://<IP-Laptop>:8000/foto.jpg`) funktioniert | ☐ |
| 16 | **Internet aus:** „Internetzugriff“ in der **App** ausschalten (Server läuft weiter, kein Neustart). Den Bildlink-curl wiederholen. Danach den `data:`-curl mit dem winzigen PNG | Bildlink: HTTP 400, `code` **`internet_disabled`** („Internet access is turned off on this server …“). `data:`-Bild: Antwort wie sonst. Den Schalter in der **Weboberfläche** wieder einschalten (Seite „Einstellungen“) und den Link erneut senden: geht wieder, ohne Neustart. App und Weboberfläche zeigen denselben Stand | ☐ |
| 17 | **Internet aus im Web-Chat:** Schalter aus, im Chat ein Bild senden (der Chat sendet das Bild als `data:`) | Läuft normal. Das zeigt: der Schalter betrifft nur Links | ☐ |
| 18 | **Modell ohne Bilder:** Ein Modell ohne Sehfähigkeit (Qwen, DeepSeek, granite) laden. In Open WebUI (Vision in den Modelleinstellungen an) und im Web-Chat ein Bild senden. Danach per curl mit einem Bildlink und mit dem `data:`-Bild | Antwort 400 `images_not_supported`: „This model cannot read images“ (Web-Chat auf Deutsch: „Dieses Modell kann keine Bilder lesen.“). Im Web-Chat zeigt schon die Modellauswahl den Hinweis „… kann keine Bilder lesen. Wähle ein Modell mit „Bilder“ oder entferne die Bilder.“ und blockiert das Senden. Bei Bildlink: **kein** Download (Protokoll ohne Download), das Modell wird nicht neu geladen. Mit Modellwechsel durch die Anfrage (Gemma geladen, Anfrage nennt Qwen mit Bild): Antwort `images_not_supported`, Gemma bleibt geladen | ☐ |
| 19 | **Fünftes Bild:** Im Web-Chat `b1.jpg` bis `b4.jpg` auf einmal (oder nacheinander in einem Chat) senden, danach ein fünftes Bild. In Open WebUI in einem Chat nacheinander vier Nachrichten mit je einem Bild, dann die fünfte. Per curl fünf Bilder in einer Anfrage | Web-Chat: vor dem Senden ein Dialog mit dem Titel „Zu viele Bilder“ und dem Text „Eine Anfrage darf höchstens 4 Bilder enthalten. Der bisherige Verlauf geht jedes Mal mit, er hat schon N Bilder – mit dieser Nachricht wären es M. Schicke die Bilder in einem neuen Chat oder entferne welche.“. Open WebUI und curl: 400 `too_many_images`, die Meldung nennt die Anzahl („The request contains 5 images, at most 4 are allowed (images in earlier messages count too)“). Der Chat in Open WebUI braucht dann einen **neuen Chat** (der Verlauf geht jedes Mal mit) | ☐ |
| 20 | **Falsche und zu große Bilder:** `falsch.png` (eigentlich Text) im Web-Chat wählen. Per curl `falsch.png` als `data:image/png;base64,…`. Per curl ein Bild über 10 MB als `data:` (`printf '\xff\xd8\xff' > gross.jpg; head -c 11000000 /dev/zero >> gross.jpg; B64=$(base64 -w0 gross.jpg)`; die Anfrage ist dann etwa 15 MB groß, das ist erlaubt) | Web-Chat: „falsch.png ließ sich nicht als Bild lesen.“ bzw. „… Nur JPEG, PNG, WebP und GIF.“. curl: `unsupported_image` (die Bytes entscheiden, nicht der Dateiname) und beim großen Bild `image_too_large` („An image is larger than 10 MB“) | ☐ |
| 21 | **Link-Fehler:** curl mit einem Link auf eine Seite, die HTML liefert, mit einem toten Link (`https://example.invalid/x.jpg`), mit einem Link auf `ftp://…` und mit `file:///…`. Zeiten notieren | HTML: `unsupported_image`. Toter Link: `image_download_failed` (innerhalb von 15 s). `ftp://`/`file://`: `unsupported_image` („must be an http(s) link or a base64 data URL“). Währenddessen antwortet ein anderer Client (zweites Terminal, Textfrage) ohne Verzögerung | ☐ |
| 22 | **Erstes Laden mit Bildern (Zeit!):** Gemma 4 E2B **frisch entladen**. **Zwingend vorher den App-Cache leeren** (Android: App-Info → Speicher → „Cache leeren“; der LiteRT-Cache liegt im Cache-Ordner der App unter `litert`, nur so ist der Start kalt). Lud das Modell trotzdem schnell, bitte genau das notieren. Modell laden und die **Zeit bis „geladen“** stoppen. Dann das erste Bild senden und die Zeit bis zur Antwort stoppen. Danach das Modell entladen und wieder laden | Das erste Laden mit Sehfähigkeit baut einmalig einen Cache auf und kann **lange** dauern (auf dem Entwicklungsrechner 100 s); die Folgeladungen sind kurz. Beide Zeiten (erstes und zweites Laden) und die Zeit bis zur ersten Bildantwort notieren | ☐ |
| 23 | **Sekunden pro Bild auf dem Pixel:** Gemma 4 E2B mit **GPU** (Einstellung „Beschleuniger“: GPU), `foto.jpg` fünfmal nacheinander in neuen Chats beschreiben lassen (Web-Chat zeigt Zeit/Token). Dasselbe mit **CPU**. Zeit bis zum ersten Token und Gesamtdauer notieren; zum Vergleich eine reine Textfrage | Notieren: Sekunden bis zum ersten Token mit einem Bild (GPU / CPU), mit zwei Bildern, und mit nur Text. Erwartung (Entwicklungsrechner, CPU, 2 Threads): ≈ 3 s pro Bild für den Bild-Encoder, ≈ 1 bis 1,5 s bis zum ersten Token danach | ☐ |
| 24 | **Folgefrage, Wiederverwendung:** Einstellung „Gespräch weiterverwenden“ an. Im Web-Chat (und in Open WebUI) ein Bild senden, nach der Antwort eine reine Textfrage dazu („Und welche Farbe hat der Gegenstand links?“). Protokoll ansehen. Danach ein **anderes** Bild im selben Chat senden | Die zweite Nachricht (Text) zeigt „Gespräch weiterverwendet“, das Protokoll `Conversation reused: N history tokens not read again`: das Bild aus dem Verlauf wird mitgeschickt, aber nicht noch einmal gelesen. Mit einem **geänderten** Bild im Verlauf beginnt das Gespräch neu (`Conversation started fresh (history differs)`). Dauer bis zum ersten Token notieren | ☐ |
| 25 | **Speicher vor und nach dem ersten Bild:** Gemma 4 E2B laden, die **Übersicht** ansehen (Speicher/RSS der App) und notieren. Dann das erste Bild senden, danach den Wert erneut ablesen. Mehrere Bilder (4 in einer Anfrage, je ≈ 5 MB) senden und beobachten, ob die App stabil bleibt. Dann **2 bis 3 maximale Bildanfragen (je 4 Bilder) gleichzeitig** senden (z. B. mehrere Terminals mit curl oder mehrere Tabs) und den Wert „Speicher App + Modell“ in der Übersicht ablesen | Notieren (Übersichtsanzeige „Speicher App + Modell“): Speicher vor dem Bild, nach dem ersten Bild (Entwicklungsrechner: etwa 0,9 GB mehr), nach vier Bildern. Kein Absturz, kein `OutOfMemory`, keine Meldung `insufficient_memory`. Eine Anfrage mit vier Bildern von je ≈ 8 MB als `data:` (große Anfrage, bis zu 56 MiB) läuft oder endet mit einem Fehlercode, die App stürzt nie ab | ☐ |
| 26 | **Kopierschaltfläche für Code:** Im Web-Chat fragen „Schreibe eine kurze Python-Funktion für Fibonacci in einem Code-Block.“ Auf „Kopieren“ am Code-Block tippen und den Text in einen Editor einfügen. Mit zwei Code-Blöcken wiederholen. Auch über `http://<IP>:8080/admin/` (einfaches HTTP) prüfen | Jeder Code-Block hat die Schaltfläche „Kopieren“; kurz danach steht „Kopiert“. Der eingefügte Text ist der reine Code **ohne** Sprachbezeichnung, bei mehreren Blöcken jeweils der eigene. Funktioniert auch ohne HTTPS | ☐ |
| 27 | **GPU: Sehfehler beobachten:** Mit Beschleuniger „GPU“ mehrere Bildanfragen in Folge, auch mit zwei Bildern, danach eine reine Textfrage. Protokoll auf WARN/ERROR achten, besonders `cannot read images … text-only until it is loaded again` und `vision` | **Beobachtungspunkt:** Läuft der Bild-Encoder auf der GPU des Pixel 7 Pro? Fällt er aus, protokolliert PocketNode ein WARN, das Modell gilt bis zum nächsten Laden als „nur Text“ und Bildanfragen liefern `images_not_supported`; die Textantworten gehen weiter. Wird das Modell neu geladen, geht es wieder. Notieren: ob das passiert, nach wie vielen Bildern, mit welcher Protokollzeile, und ob es mit CPU nie auftritt | ☐ |

**Ergebnisse**

| Schritt | Beobachtung |
|---|---|
| 1, 2, 3 | Marke „Bilder“ nur bei Gemma (ja/nein), bei gestopptem Server weg (ja/nein), `capabilities` in `/v1/models` (ja/nein): … |
| 4 | Open WebUI bietet Bild-Upload nach „Vision“ an (ja/nein): … |
| 5 | Foto: beschrieben (ja/nein), Antwortzeit: … |
| 6 | Screenshot: Text gelesen (gut/teils/schlecht): … |
| 7 | Diagramm erklärt (ja/nein), Werte ungefähr (ja/nein): … |
| 8 | Zwei Bilder in einer Nachricht (ja/nein): … |
| 9 | Web-Chat Foto, Ausrichtung aufrecht (ja/nein): … |
| 10 | Screenshot und Diagramm im Web-Chat (ja/nein): … |
| 11 | Drop und Einfügen (ja/nein), Webseitentext fügt nur Text ein (ja/nein): … |
| 12 | Handy-Browser, Auswahl und Layout (ja/nein): … |
| 13 | Bilder nach Neuladen da (ja/nein), unter anderer Adresse leer (ja/nein): … |
| 14 | (optional) Hinweis ohne IndexedDB (ja/nein): … |
| 15 | Bildlink aus dem Internet (ja/nein), aus dem Heimnetz (ja/nein): … |
| 16 | Internet aus: `internet_disabled` (ja/nein), `data:` geht (ja/nein), ohne Neustart (ja/nein), App und Web gleich (ja/nein): … |
| 17 | Web-Chat-Bild bei „Internet aus“ (ja/nein): … |
| 18 | Textmodell: `images_not_supported` (ja/nein), kein Download (ja/nein), Hinweis in der Auswahl (ja/nein): … |
| 19 | Fünftes Bild: Dialog (Web-Chat) / `too_many_images` (Open WebUI, curl) (ja/nein): … |
| 20 | `unsupported_image` / `image_too_large` (ja/nein): … |
| 21 | HTML / toter Link / ftp: Codes, Zeiten, anderer Client ohne Verzögerung (ja/nein): … |
| 22 | Zeit erstes Laden (mit Bild-Cache) … s, zweites Laden … s, erste Bildantwort … s: … |
| 23 | Zeit bis zum ersten Token mit 1 Bild: GPU … s / CPU … s, mit 2 Bildern: …, nur Text: …: … |
| 24 | Folgefrage „Gespräch weiterverwendet“ (ja/nein), geändertes Bild beginnt neu (ja/nein), Zeiten: … |
| 25 | Speicher App + Modell vor …, nach erstem Bild …, nach vier Bildern …, bei 2 bis 3 gleichzeitigen Vierer-Anfragen …; App blieb stabil (ja erwartet): … |
| 26 | „Kopieren“ am Code-Block, Text ohne Sprachbezeichnung, auch über HTTP (ja/nein): … |
| 27 | GPU-Sehfehler (ja/nein), Protokollzeile, nach wie vielen Bildern, CPU betroffen (nein erwartet): … |

**Bitte zurückmelden:**

1. **Erstes Laden mit Bildern (Schritt 22):** wie lange das erste Laden von Gemma 4 E2B dauerte (Cache wird aufgebaut), wie lange das zweite, und wann die erste Bildantwort kam.
2. **Sekunden pro Bild auf dem Pixel (Schritt 23):** Zeit bis zum ersten Token mit einem und mit zwei Bildern, mit GPU und mit CPU, im Vergleich zu reinem Text.
3. **Speicher (Schritt 25):** der Wert „Speicher App + Modell“ der Übersicht vor und nach dem ersten Bild, nach vier Bildern und bei 2 bis 3 gleichzeitigen Anfragen mit je vier Bildern; ob die App oben blieb.
4. **GPU und Sehfehler (Schritt 27):** ob der Bild-Encoder auf der GPU lief, ob ein Sehfehler im Protokoll stand (`text-only until it is loaded again`) und wann.
5. **Qualität (Schritte 5 bis 10):** Foto, Screenshot-Text und Diagramm über Open WebUI und über den Web-Chat, wie gut gelesen.
6. **Internetschalter (Schritte 15 bis 17):** Bildlink aus dem Internet und aus dem Heimnetz, mit Schalter aus `internet_disabled`, `data:`-Bilder weiter möglich.
7. **Textmodell und Grenzen (Schritte 18 bis 21):** die Meldung beim Textmodell (auch ohne Download und ohne Neuladen), das fünfte Bild (Dialog im Web-Chat, `too_many_images` in Open WebUI) und die Fehler für falsche, große und tote Bilder.
8. **Wiederverwendung (Schritt 24):** ob die Textfrage nach einem Bild „Gespräch weiterverwendet“ zeigte und die Zeit bis zum ersten Token.
9. **Web-Chat (Schritte 9 bis 14, 26):** Ausrichtung des Fotos, Einfügen und Hineinziehen, Speicherung im Browser, Kopierschaltfläche; dazu die ausgefüllte Ergebnis-Tabelle und alle Ungereimtheiten in Layout (Handy) und Texten.
