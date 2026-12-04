# Website

Source of https://uniquedroid.github.io/pocketnode/ – one static page, no build tools.

- `index.html`: the page (English, light and dark via `prefers-color-scheme`)
- `build.sh`: copies the page and `branding/` into `_site/`
- `.github/workflows/pages.yml` deploys on every push to `main` that touches `website/` or `branding/`

Local preview: `./website/build.sh && python3 -m http.server 8080 -d _site`
