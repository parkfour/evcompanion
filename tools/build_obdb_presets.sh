#!/bin/sh
# Rebuild the OBDb-derived presets: assets/presets/<id>.csv + assets/vehicles/<id>.json.
# Each spec in tools/obdb_specs/ names its OBDb repo ("source"); its signal set is fetched fresh.
set -eu
cd "$(dirname "$0")/.."
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT
for spec in tools/obdb_specs/*.json; do
  id=$(basename "$spec" .json)
  source=$(python3 -I -c 'import json,sys; print(json.load(open(sys.argv[1]))["source"])' "$spec")
  curl -fsSL "https://raw.githubusercontent.com/OBDb/$source/main/signalsets/v3/default.json" -o "$tmp/$id.json"
  python3 -I tools/obdb_to_preset.py "$spec" "$tmp/$id.json" \
    "app/src/main/assets/presets/$id.csv" "app/src/main/assets/vehicles/$id.json"
  echo "built $id from OBDb/$source"
done
