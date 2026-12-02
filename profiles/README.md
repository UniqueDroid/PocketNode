# Device profiles

The bundled device profiles live here. During the build, all `*.json` files in this folder
are copied into the app as assets (not this README). From them, the app picks the matching
engine setting (CPU, GPU or NPU) as long as nothing has been measured on the device yet.

## Format

Each file is a JSON object (`schemaVersion` 1) with:

- `device`: manufacturer, model, device name and SoC (`manufacturer`, `model`, `device`, `socManufacturer`, `socModel`)
- `ramMb`, `androidApi`, `appVersion`, `litertlmVersion`, `measuredOn`
- `tasks`: for each task (currently `chat`) a device default `default` (accelerator, CPU threads, memory factor)
  and the measurements of individual models (`models`) with all tested candidates
- `error` of a candidate: a fixed English code (`gpu_unavailable`, `npu_libraries_missing`, `too_few_tokens`,
  `too_few_tokens: <n> tokens` with the number of tokens the run produced (older files carry the plain code),
  `insufficient_memory: … MiB required, … MiB free`) or the sanitized error text of the engine (without paths and IP addresses)

Files with an unknown schema version, broken JSON or implausible values are skipped by the app.
In every engine choice (`default` and `choice`), `cpuThreads` 1 to 16 and `memoryFactor` 1.0 to 4.0 are allowed;
`sizeBytes` must not be negative, nor may the tokens/s values (`prefillTps`, `decodeTps`).

## File name

`<manufacturer>-<model>.json`, lowercase, special characters and spaces as hyphens,
for example `google-pixel-7-pro.json`. The app generates the name itself on export.

## Contributing your own profile

1. In the app, start the optimization under Diagnosis ("Start optimization") and wait until it is done.
2. Choose "Export profile" and save the generated file.
3. Put the file into this folder and open a pull request.
