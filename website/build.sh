#!/usr/bin/env bash
# Builds the GitHub Pages site into _site/:
#   /        → website/index.html
#   /brand/  → branding/ (logos, icons)
# Test locally:  ./website/build.sh && python3 -m http.server 8080 -d _site
set -euo pipefail
cd "$(dirname "$0")/.."
OUT="${1:-_site}"
rm -rf "$OUT"
mkdir -p "$OUT/brand"
cp website/index.html "$OUT/"
cp branding/*.svg branding/*.png "$OUT/brand/"
touch "$OUT/.nojekyll"
echo "Site built in $OUT/"
