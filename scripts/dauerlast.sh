#!/usr/bin/env bash
# Sustained-load test for PocketNode (device test stage 3, step 6).
# Sends requests one after another and logs status, duration, tokens/s and thermal level per request.
#
# Usage:   bash dauerlast.sh <IP> <API-KEY> [minutes=10] [port=8080]
# Needs:   curl, jq
# Result:  dauerlast-<date>.csv in the current folder and a summary at the end.
set -u

if [ $# -lt 2 ]; then
    echo "Usage: bash dauerlast.sh <IP> <API-KEY> [minutes=10] [port=8080]"
    exit 1
fi
for tool in curl jq; do
    command -v "$tool" >/dev/null || { echo "$tool is missing (e.g. sudo pacman -S $tool)"; exit 1; }
done

ip=$1
key=$2
minutes=${3:-10}
port=${4:-8080}
base="http://$ip:$port"
out="dauerlast-$(date +%Y%m%d-%H%M).csv"
# The prompt is deliberately German (model input); it stays unchanged so runs remain comparable.
body='{"messages":[{"role":"user","content":"Erzähle eine ausführliche Geschichte über einen Leuchtturmwärter. Mindestens 300 Wörter."}],"max_tokens":400}'
levels=(none light moderate severe critical emergency shutdown)

# Position of a thermal level in the list, -1 if unknown.
rank() {
    local i
    for i in "${!levels[@]}"; do [ "${levels[$i]}" = "$1" ] && { echo "$i"; return; }; done
    echo -1
}

# Check up front that the server is reachable.
health=$(curl -s --noproxy '*' -m 5 "$base/health")
if [ -z "$health" ]; then
    echo "No response from $base/health. Check IP, port and Wi-Fi."
    exit 1
fi
echo "Server: $(echo "$health" | jq -c '{status, model, accelerator, thermal}')"
echo "Duration: $minutes minutes, log: $out"
echo "nr;time;http;seconds;tokens;tokens_per_s;thermal;error" > "$out"

end=$(( $(date +%s) + minutes * 60 ))
nr=0
max_level=none
tmp=$(mktemp)
trap 'rm -f "$tmp"' EXIT

while [ "$(date +%s)" -lt "$end" ]; do
    nr=$((nr + 1))
    # %{http_code} and %{time_total} come from curl itself, the response body lands in $tmp.
    read -r code secs < <(curl -s --noproxy '*' -m 300 -o "$tmp" -w '%{http_code} %{time_total}' \
        -H "Authorization: Bearer $key" -H 'Content-Type: application/json' \
        -d "$body" "$base/v1/chat/completions")
    tokens=$(jq -r '.usage.completion_tokens // 0' "$tmp" 2>/dev/null || echo 0)
    error=$(jq -r '.error.code // ""' "$tmp" 2>/dev/null || echo "")
    tps=$(awk -v t="$tokens" -v s="$secs" 'BEGIN { if (s > 0) printf "%.1f", t / s; else print 0 }')
    thermal=$(curl -s --noproxy '*' -m 5 "$base/health" | jq -r '.thermal // "?"' 2>/dev/null)

    # Remember the highest thermal level seen.
    if [ "$(rank "$thermal")" -gt "$(rank "$max_level")" ]; then max_level=$thermal; fi

    now=$(date +%H:%M:%S)
    echo "$nr;$now;$code;$secs;$tokens;$tps;$thermal;$error" >> "$out"
    LC_NUMERIC=C printf "%3d  %s  HTTP %s  %6.1f s  %4s tokens  %5s tok/s  thermal: %-9s %s\n" \
        "$nr" "$now" "$code" "$secs" "$tokens" "$tps" "$thermal" "$error"

    # On too_hot wait as long as the server asks (Retry-After = 30 s).
    if [ "$error" = too_hot ]; then
        echo "     Device too hot, waiting 30 s …"
        sleep 30
    fi
done

echo
echo "=== Summary ==="
echo "Requests:            $nr"
echo "HTTP 200:            $(awk -F';' 'NR>1 && $3==200' "$out" | wc -l)"
echo "503 too_hot:         $(awk -F';' 'NR>1 && $8=="too_hot"' "$out" | wc -l)"
echo "Other errors:        $(awk -F';' 'NR>1 && $3!=200 && $8!="too_hot"' "$out" | wc -l)"
echo "Tokens/s first 3:    $(awk -F';' 'NR>1 && $3==200 {print $6}' "$out" | head -3 | paste -sd, -)"
echo "Tokens/s last 3:     $(awk -F';' 'NR>1 && $3==200 {print $6}' "$out" | tail -3 | paste -sd, -)"
echo "Highest thermal:     $max_level"
echo "Log:                 $out"
