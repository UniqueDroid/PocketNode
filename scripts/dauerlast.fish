#!/usr/bin/env fish
# Dauerlast-Test für PocketNode (Gerätetest Stufe 3, Schritt 6).
# Schickt nacheinander Anfragen und protokolliert je Anfrage Status, Dauer, Token/s und Thermik-Stufe.
#
# Aufruf:  fish dauerlast.fish <IP> <API-KEY> [Minuten=10] [Port=8080]
# Braucht: curl, jq
# Ergebnis: dauerlast-<Datum>.csv im aktuellen Ordner und eine Zusammenfassung am Ende.

if test (count $argv) -lt 2
    echo "Aufruf: fish dauerlast.fish <IP> <API-KEY> [Minuten=10] [Port=8080]"
    exit 1
end
for tool in curl jq
    if not command -q $tool
        echo "$tool fehlt (z. B. sudo pacman -S $tool)"
        exit 1
    end
end

set ip $argv[1]
set key $argv[2]
set minutes 10
test (count $argv) -ge 3; and set minutes $argv[3]
set port 8080
test (count $argv) -ge 4; and set port $argv[4]
set base "http://$ip:$port"
set out dauerlast-(date +%Y%m%d-%H%M).csv
set body '{"messages":[{"role":"user","content":"Erzähle eine ausführliche Geschichte über einen Leuchtturmwärter. Mindestens 300 Wörter."}],"max_tokens":400}'

# Vorab prüfen, ob der Server erreichbar ist und ein Modell hat.
set health (curl -s --noproxy '*' -m 5 $base/health)
if test -z "$health"
    echo "Keine Antwort von $base/health. IP, Port und WLAN prüfen."
    exit 1
end
echo "Server: "(echo $health | jq -c '{status, model, accelerator, thermal}')
echo "Laufzeit: $minutes Minuten, Protokoll: $out"
echo "nr;uhrzeit;http;sekunden;token;token_pro_s;thermik;fehler" > $out

set ende (math (date +%s) + $minutes \* 60)
set nr 0
set max_stufe none
set stufen none light moderate severe critical emergency shutdown

while test (date +%s) -lt $ende
    set nr (math $nr + 1)
    set tmp (mktemp)
    # %{http_code} und %{time_total} kommen aus curl selbst, der Antworttext landet in $tmp.
    set meta (curl -s --noproxy '*' -m 300 -o $tmp -w '%{http_code} %{time_total}' \
        -H "Authorization: Bearer $key" -H 'Content-Type: application/json' \
        -d $body $base/v1/chat/completions | string split ' ')
    set code $meta[1]
    set sek $meta[2]
    set token (jq -r '.usage.completion_tokens // 0' $tmp 2>/dev/null; or echo 0)
    set fehler (jq -r '.error.code // ""' $tmp 2>/dev/null)
    rm -f $tmp
    set tps (awk -v t=$token -v s=$sek 'BEGIN { if (s > 0) printf "%.1f", t / s; else print 0 }')
    set thermik (curl -s --noproxy '*' -m 5 $base/health | jq -r '.thermal // "?"')

    # Höchste gesehene Thermik-Stufe merken.
    if contains -- $thermik $stufen
        if test (contains -i -- $thermik $stufen) -gt (contains -i -- $max_stufe $stufen)
            set max_stufe $thermik
        end
    end

    set zeit (date +%H:%M:%S)
    echo "$nr;$zeit;$code;$sek;$token;$tps;$thermik;$fehler" >> $out
    printf "%3d  %s  HTTP %s  %6.1f s  %4s Token  %5s Tok/s  Thermik: %-9s %s\n" $nr $zeit $code $sek $token $tps $thermik $fehler

    # Bei too_hot so lange warten, wie der Server verlangt (Retry-After = 30 s).
    if test "$fehler" = too_hot
        echo "     Gerät zu heiß, warte 30 s …"
        sleep 30
    end
end

echo
echo "=== Zusammenfassung ==="
echo "Anfragen:            $nr"
echo "HTTP 200:            "(awk -F';' 'NR>1 && $3==200' $out | count)
echo "503 too_hot:         "(awk -F';' 'NR>1 && $8=="too_hot"' $out | count)
echo "Andere Fehler:       "(awk -F';' 'NR>1 && $3!=200 && $8!="too_hot"' $out | count)
echo "Token/s erste 3:     "(awk -F';' 'NR>1 && $3==200 {print $6}' $out | head -3 | string join ', ')
echo "Token/s letzte 3:    "(awk -F';' 'NR>1 && $3==200 {print $6}' $out | tail -3 | string join ', ')
echo "Höchste Thermik:     $max_stufe"
echo "Protokoll:           $out"
