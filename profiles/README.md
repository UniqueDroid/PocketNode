# Geräteprofile

Hier liegen die mitgelieferten Geräteprofile. Beim Build werden alle `*.json`-Dateien dieses Ordners
als Assets in die App kopiert (diese README nicht). Die App wählt daraus die passende
Engine-Einstellung (CPU, GPU oder NPU), solange auf dem Gerät noch nichts gemessen wurde.

## Format

Jede Datei ist ein JSON-Objekt (`schemaVersion` 1) mit:

- `device`: Hersteller, Modell, Gerätename und SoC (`manufacturer`, `model`, `device`, `socManufacturer`, `socModel`)
- `ramMb`, `androidApi`, `appVersion`, `litertlmVersion`, `measuredOn`
- `tasks`: je Aufgabe (derzeit `chat`) eine Gerätevorgabe `default` (Beschleuniger, CPU-Threads, Speicheranteil)
  und die Messungen einzelner Modelle (`models`) mit allen getesteten Kandidaten
- `error` eines Kandidaten: ein fester englischer Code (`gpu_unavailable`, `npu_libraries_missing`, `too_few_tokens`,
  `insufficient_memory: … MiB required, … MiB free`) oder der bereinigte Fehlertext der Engine (ohne Pfade und IP-Adressen)

Dateien mit unbekannter Schemaversion, kaputtem JSON oder unplausiblen Werten werden von der App übersprungen.
Erlaubt sind in jeder Engine-Wahl (`default` und `choice`) `cpuThreads` 1 bis 16 und `memoryFactor` 1.0 bis 4.0;
`sizeBytes` darf nicht negativ sein, Token/s (`prefillTps`, `decodeTps`) nicht negativ.

## Dateiname

`<hersteller>-<modell>.json`, kleingeschrieben, Sonderzeichen und Leerzeichen als Bindestrich,
zum Beispiel `google-pixel-7-pro.json`. Die App erzeugt den Namen beim Export selbst.

## Eigenes Profil beitragen

1. In der App unter Diagnose die Optimierung starten ("Optimierung starten") und warten, bis sie fertig ist.
2. "Profil exportieren" wählen und die erzeugte Datei speichern.
3. Die Datei in diesen Ordner legen und einen Pull Request öffnen.
