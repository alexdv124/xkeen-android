# Invoked once by the SSH launcher. Never read from the terminal or depend on its lifetime.
set -eu
umask 077
case "$0" in /tmp/xk-geo-*.sh) rm -f "$0" ;; esac
mkdir -p "$base"
if ! xk_config_lock; then echo busy > "$ack"; exit 21; fi
trap '' HUP
log="$base/$action.log"
tmp=
reload_needed=no
outcome=failed
state() {
    echo "$action $1 $$ $(date +%s)" > "$base/state.tmp"
    mv -f "$base/state.tmp" "$base/state"
}
note() { echo "$*" >> "$log"; }
fail() { note "$*"; exit 1; }
unchanged() { [ "$(digest "$cfg")" = "$expected" ]; }
running() { pidof "$core" >/dev/null 2>&1; }
space() {
    free=$(df -Pk "$1" | awk 'END {print $(NF-2)}')
    case "$free" in ''|*[!0-9]*) fail "Не удалось проверить свободное место." ;; esac
    [ "$free" -ge "$2" ] || fail "Недостаточно места. Требуется минимум $2 КБ, доступно $free КБ."
}
controller() {
    port=$(yq -r '.["external-controller"] // "127.0.0.1:9090"' "$cfg" 2>/dev/null) || return 1
    port=${port##*:}
    case "$port" in ''|*[!0-9]*) return 1 ;; esac
    secret=$(yq -r '.secret // ""' "$cfg" 2>/dev/null) || return 1
    [ "$(printf %s "$secret" | tr -d '\r\n')" = "$secret" ] || return 1
}
api() {
    endpoint=$1
    shift
    if [ -n "$secret" ]; then set -- -H "Authorization: Bearer $secret" "$@"; fi
    curl -q --noproxy '*' -fsS --max-time 15 "$@" "http://127.0.0.1:$port$endpoint" 2>/dev/null
}
reload() {
    payload=$(jq -cn --arg path "$cfg" '{path:$path}') || return 1
    code=$(api '/configs?force=true' -X PUT -H 'Content-Type: application/json' --data "$payload" \
        --max-time 40 -o /dev/null -w '%{http_code}') || return 1
    case "$code" in 2??) return 0 ;; *) return 1 ;; esac
}
probe() {
    api '/proxies/PROXY/delay?timeout=8000&url=https%3A%2F%2Fwww.google.com%2Fgenerate_204' |
        jq -e '(.delay|type) == "number" and .delay > 0' >/dev/null 2>&1
}
health() {
    for attempt in 1 2 3; do
        if running && api /version | jq -e '.version != null' >/dev/null 2>&1; then
            note "Mihomo запущен, API отвечает."
            if probe; then note "HTTPS через группу PROXY работает."; return 0; fi
            note "Нет подтверждения HTTPS через PROXY."
        else
            note "Нет ответа от процесса или API Mihomo."
        fi
        [ "$attempt" = 3 ] || sleep 2
    done
    return 1
}
# The native validator may remove a bad DAT and download another one, even with -t.
# Validate only copies, disable automatic geo downloads and recheck the bytes afterwards.
stage() {
    needed=8192
    for f in "$site" "$ip"; do
        src=$f
        case " $targets " in *" $f "*) src="$srcdir/${f%.dat}_v2fly.dat" ;; esac
        [ -s "$src" ] || continue
        size=$(wc -c < "$src")
        needed=$((needed + size / 1024 + 1))
    done
    space "$PWD" "$needed"
    tmp=$(mktemp -d "$PWD/.xk-geo.XXXXXX")
    yq '.["geo-auto-update"] = false | .["geox-url"] = {"geoip":"http://127.0.0.1:0/ip","geosite":"http://127.0.0.1:0/site","mmdb":"http://127.0.0.1:0/mmdb","asn":"http://127.0.0.1:0/asn"}' \
        "$cfg" > "$tmp/config.yaml" 2>/dev/null || fail "Не удалось подготовить копию конфигурации."
    for f in "$site" "$ip"; do
        src=$f
        case " $targets " in
            *" $f "*)
                eligible "$f" || fail "Базы изменились. Замена отменена."
                src="$srcdir/${f%.dat}_v2fly.dat"
                hash=$after ;;
            *)
                [ -s "$src" ] || continue
                hash=$(digest "$src") ;;
        esac
        cp "$src" "$tmp/$f"
        [ "$(digest "$tmp/$f")" = "$hash" ] || fail "Ошибка копирования $f."
        echo "$hash" > "$tmp/$f.hash"
    done
}
validate() {
    note "Проверка конфигурации ${core}…"
    if [ "$core" = xray ]; then
        XRAY_LOCATION_ASSET="$srcdir" XRAY_LOCATION_CONFDIR=/opt/etc/xray/configs \
            xray run -test -confdir /opt/etc/xray/configs/ >/dev/null 2>&1 || return 1
    else
        mihomo -t -d "$tmp" -f "$tmp/config.yaml" >/dev/null 2>&1 || return 1
        for f in "$site" "$ip"; do
            [ -f "$tmp/$f.hash" ] || continue
            [ "$(digest "$tmp/$f")" = "$(cat "$tmp/$f.hash")" ] || return 1
        done
    fi
    note "Конфигурация прошла проверку."
}
finish() {
    trap - EXIT
    trap '' INT TERM
    set +e
    keep=no
    if [ "$outcome" != done ] && [ "$action" = sync ] && [ -n "$tmp" ]; then
        restored=no
        for file in geosite.dat geoip.dat; do
            [ -f "$tmp/$file.old" ] || continue
            restored=yes
            mv -f "$tmp/$file.old" "$file" || keep=yes
            if [ -f "$tmp/$file.marker" ]; then
                mv -f "$tmp/$file.marker" ".xkeen-$file.sha256" || keep=yes
            else
                rm -f ".xkeen-$file.sha256" || keep=yes
            fi
        done
        if [ "$keep" = yes ]; then
            note "Ошибка восстановления файлов. Сохранена резервная копия в $tmp."
        elif [ "$restored" = yes ]; then
            note "Прежние файлы Mihomo восстановлены."
            if [ "$reload_needed" = yes ]; then
                unchanged && reload && health || note "Работа после отката не подтверждена. Проверьте диагностику."
            fi
        fi
    fi
    if [ -n "$tmp" ] && [ "$keep" = no ]; then rm -rf "$tmp"; fi
    rm -f "$base/result.tmp"
    state "$outcome"
    xk_config_unlock
}
: > "$log"
state running
trap finish EXIT
echo started > "$ack"
note "$(date '+%d.%m.%Y %H:%M') · $core"
running || fail "Ядро остановлено. Проверьте статус."
if [ "$core" = mihomo ]; then
    unchanged && geo_pair || fail "Конфигурация изменилась. Откройте роутинг заново."
fi

targets=
if [ "$action" = update ]; then
    [ -d "$srcdir" ] || fail "Каталог баз XKeen не найден."
    space "$srcdir" 65536
    command -v xkeen >/dev/null || fail "Команда xkeen недоступна."
    rm -f "$base/approved"
    : > "$base/before.tmp"
    if [ "$core" = mihomo ]; then
        for f in "$site" "$ip"; do
            if managed "$f"; then echo "$expected $f $local_hash" >> "$base/before.tmp"; fi
        done
    fi
    mv -f "$base/before.tmp" "$base/before"
    note "Запуск штатного обновления xkeen -ug…"
    rc=0
    xkeen -ug >> "$log" 2>&1 || rc=$?
    printf '\n' >> "$log"
    # An individual file's success, or exit 0 on its own, is not a completed update.
    sed "s/$(printf '\033')\[[0-9;]*m//g" "$log" > "$base/result.tmp"
    if [ "$rc" -ne 0 ] || ! grep -Fq 'Обновление установленных баз GeoFile/GeoIPSET завершено' "$base/result.tmp" ||
        grep -Eiq 'ошиб|Ошиб|ОШИБ|[Нн]е удалось|[Нн]евозможно обновить|[Нн]е обнаружены|[Нн]е совп|[Нн]е провер|[Нн]е обнов|[Нн]едостаточно|error|failed|not found|curl: \(|✗|❌' "$base/result.tmp"; then
        fail "Обновление XKeen не подтверждено (код $rc). Синхронизация недоступна."
    fi
    outcome=warning
    note "XKeen завершил обновление. Проверяем ядро…"
    if [ "$core" = mihomo ]; then stage; fi
    validate || fail "После обновления не прошла проверка конфигурации."
    if [ "$core" = xray ]; then
        running || fail "Xray не запущен."
        note "Xray запущен. Передача трафика через VPN не проверялась."
    else
        unchanged || fail "Конфигурация изменилась. Синхронизация отменена."
        controller && health || fail "После обновления не удалось подтвердить работу Mihomo. Проверьте диагностику."
        : > "$base/approved.tmp"
        while read -r config_hash f old; do
            src="$srcdir/${f%.dat}_v2fly.dat"
            [ -s "$src" ] || fail "Нет источника V2Fly для $f."
            hash=$(digest "$src")
            echo "$expected $f $old $hash" >> "$base/approved.tmp"
        done < "$base/before"
        mv -f "$base/approved.tmp" "$base/approved"
        note "Копии баз Mihomo не заменялись."
    fi
else
    [ "$core" = mihomo ] || fail "Синхронизация доступна только для Mihomo."
    controller && health || fail "Проверка перед заменой не прошла. Базы не изменены."
    for f in "$site" "$ip"; do
        if eligible "$f"; then targets="$targets $f"; fi
    done
    [ -n "$targets" ] || fail "Нет подтверждённых копий для замены. Проверьте статус."
    stage
    validate || fail "Проверка Mihomo не прошла. Рабочие базы не менялись."
    for f in $targets; do
        unchanged && eligible "$f" || fail "Файлы изменились во время проверки."
        note "Замена $f с резервной копией…"
        if [ -e ".xkeen-$f.sha256" ]; then ln ".xkeen-$f.sha256" "$tmp/$f.marker"; fi
        ln "$f" "$tmp/$f.old"
        mv -f "$tmp/$f" "$f"
        mv -f "$tmp/$f.hash" ".xkeen-$f.sha256"
    done
    unchanged || fail "Конфигурация изменилась."
    reload_needed=yes
    reload || fail "Mihomo не принял конфигурацию."
    health || fail "Проверка после применения не прошла."
    for f in $targets; do
        [ "$(digest "$f")" = "$(cat ".xkeen-$f.sha256")" ] || fail "Файл $f изменился при применении."
    done
    note "Синхронизация завершена."
fi
outcome=done
