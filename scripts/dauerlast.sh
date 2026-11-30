#!/usr/bin/env bash
# Dauerlast-Test für PocketNode (Gerätetest Stufe 3, Schritt 6).
# Schickt nacheinander Anfragen und protokolliert je Anfrage Status, Dauer, Token/s und Thermik-Stufe.
#
# Aufruf:  bash dauerlast.sh <IP> <API-KEY> [Minuten=10] [Port=8080]
# Braucht: curl, jq
# Ergebnis: dauerlast-<Datum>.csv im aktuellen Ordner und eine Zusammenfassung am Ende.
set -u

if [ $# -lt 2 ]; then
    echo "Aufruf: bash dauerlast.sh <IP> <API-KEY> [Minuten=10] [Port=8080]"
    exit 1
fi
for tool in curl jq; do
    command -v "$tool" >/dev/null || { echo "$tool fehlt (z. B. sudo pacman -S $tool)"; exit 1; }
done

ip=$1
key=$2
minutes=${3:-10}
port=${4:-8080}
base="http://$ip:$port"
out="dauerlast-$(date +%Y%m%d-%H%M).csv"
body='{"messages":[{"role":"user","content":"Erzähle eine ausführliche Geschichte über einen Leuchtturmwärter. Mindestens 300 Wörter."}],"max_tokens":400}'
stufen=(none light moderate severe critical emergency shutdown)

# Position einer Thermik-Stufe in der Liste, -1 wenn unbekannt.
rang() {
    local i
    for i in "${!stufen[@]}"; do [ "${stufen[$i]}" = "$1" ] && { echo "$i"; return; }; done
    echo -1
}

# Vorab prüfen, ob der Server erreichbar ist.
health=$(curl -s --noproxy '*' -m 5 "$base/health")
if [ -z "$health" ]; then
    echo "Keine Antwort von $base/health. IP, Port und WLAN prüfen."
    exit 1
fi
echo "Server: $(echo "$health" | jq -c '{status, model, accelerator, thermal}')"
echo "Laufzeit: $minutes Minuten, Protokoll: $out"
echo "nr;uhrzeit;http;sekunden;token;token_pro_s;thermik;fehler" > "$out"

ende=$(( $(date +%s) + minutes * 60 ))
nr=0
max_stufe=none
tmp=$(mktemp)
trap 'rm -f "$tmp"' EXIT

while [ "$(date +%s)" -lt "$ende" ]; do
    nr=$((nr + 1))
    # %{http_code} und %{time_total} kommen aus curl selbst, der Antworttext landet in $tmp.
    read -r code sek < <(curl -s --noproxy '*' -m 300 -o "$tmp" -w '%{http_code} %{time_total}' \
        -H "Authorization: Bearer $key" -H 'Content-Type: application/json' \
        -d "$body" "$base/v1/chat/completions")
    token=$(jq -r '.usage.completion_tokens // 0' "$tmp" 2>/dev/null || echo 0)
    fehler=$(jq -r '.error.code // ""' "$tmp" 2>/dev/null || echo "")
    tps=$(awk -v t="$token" -v s="$sek" 'BEGIN { if (s > 0) printf "%.1f", t / s; else print 0 }')
    thermik=$(curl -s --noproxy '*' -m 5 "$base/health" | jq -r '.thermal // "?"' 2>/dev/null)

    # Höchste gesehene Thermik-Stufe merken.
    if [ "$(rang "$thermik")" -gt "$(rang "$max_stufe")" ]; then max_stufe=$thermik; fi

    zeit=$(date +%H:%M:%S)
    echo "$nr;$zeit;$code;$sek;$token;$tps;$thermik;$fehler" >> "$out"
    LC_NUMERIC=C printf "%3d  %s  HTTP %s  %6.1f s  %4s Token  %5s Tok/s  Thermik: %-9s %s\n" \
        "$nr" "$zeit" "$code" "$sek" "$token" "$tps" "$thermik" "$fehler"

    # Bei too_hot so lange warten, wie der Server verlangt (Retry-After = 30 s).
    if [ "$fehler" = too_hot ]; then
        echo "     Gerät zu heiß, warte 30 s …"
        sleep 30
    fi
done

echo
echo "=== Zusammenfassung ==="
echo "Anfragen:            $nr"
echo "HTTP 200:            $(awk -F';' 'NR>1 && $3==200' "$out" | wc -l)"
echo "503 too_hot:         $(awk -F';' 'NR>1 && $8=="too_hot"' "$out" | wc -l)"
echo "Andere Fehler:       $(awk -F';' 'NR>1 && $3!=200 && $8!="too_hot"' "$out" | wc -l)"
echo "Token/s erste 3:     $(awk -F';' 'NR>1 && $3==200 {print $6}' "$out" | head -3 | paste -sd, -)"
echo "Token/s letzte 3:    $(awk -F';' 'NR>1 && $3==200 {print $6}' "$out" | tail -3 | paste -sd, -)"
echo "Höchste Thermik:     $max_stufe"
echo "Protokoll:           $out"
