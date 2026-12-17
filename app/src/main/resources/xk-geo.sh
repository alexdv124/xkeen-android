# Appended to the shared lock helpers. cfg and dat_mode are supplied by the caller.
set -eu
cd "$(dirname "$cfg")"
srcdir=/opt/etc/xray/dat
digest() {
    line=$(sha256sum "$1") || return 1
    printf '%s\n' "${line%% *}"
}
geo_pair() {
    for site in geosite.dat GeoSite.dat GeoSite.DAT; do [ ! -s "$site" ] || break; done
    if [ "$dat_mode" = false ] || { [ "$dat_mode" = auto ] && { [ -s Country.mmdb ] || [ -s country.mmdb ]; }; }; then
        ip=Country.mmdb
        [ -s "$ip" ] || ip=country.mmdb
    else
        ip=geoip.dat
        [ -s "$ip" ] || ip=GeoIP.dat
    fi
}
geo_pair
if [ "$action" = inspect ]; then
    for target in "$site" "$ip"; do
        if [ ! -s "$target" ]; then echo "$target отсутствует"; continue; fi
        case "$target" in
            *.mmdb) echo "$target (MMDB)"; continue ;;
            *[sS]ite*) source=geosite ;;
            *) source=geoip ;;
        esac
        src="$srcdir/${source}_v2fly.dat"
        hash=$(digest "$target")
        if [ -s "$src" ] && [ "$hash" = "$(digest "$src")" ]; then
            echo "$target совпадает с XKeen"
        else
            echo "$target отдельная база"
        fi
    done
    exit 0
fi
xk_config_lock || exit 21
[ "$(digest "$cfg")" = "$expected" ] || exit 22
tmp=$(mktemp -d ./.xk-geo.XXXXXX)
done_ok=no
finish_geo() {
    if [ "$done_ok" != yes ]; then
        for f in geosite.dat geoip.dat; do
            if [ -f "$tmp/$f.old" ]; then
                mv -f "$tmp/$f.old" "$f" || { xk_config_unlock; exit 29; }
            fi
        done
    fi
    rm -rf "$tmp"
    xk_config_unlock
}
trap finish_geo EXIT
# Adopt copies from older app versions only when identical to the source before the update.
for f in "$site" "$ip"; do
    case "$f" in geosite.dat|geoip.dat) ;; *) continue ;; esac
    src="$srcdir/${f%.dat}_v2fly.dat"
    [ -s "$src" ] && [ -f "$f" ] && [ ! -L "$f" ] || continue
    old=$(digest "$f")
    if [ "$old" = "$(digest "$src")" ] || [ "$old" = "$(cat ".xkeen-$f.sha256" 2>/dev/null || true)" ]; then
        echo "$old" > "$tmp/$f.before"
    fi
done
xkeen -ug >"$tmp/update" 2>&1 || exit 23
grep -Eiq 'ошиб|не удалось|невозможно обновить|не обнаружены|error|failed|not found' "$tmp/update" && exit 23
grep -Eiq 'завершено|успешно обнов|updated' "$tmp/update" || exit 23
[ "$(digest "$cfg")" = "$expected" ] || exit 22
changed=no
managed=0
for f in geosite.dat geoip.dat; do
    [ -f "$tmp/$f.before" ] || continue
    managed=$((managed+1))
    src="$srcdir/${f%.dat}_v2fly.dat"
    [ -s "$src" ] && [ ! -L "$f" ] && [ "$(digest "$f")" = "$(cat "$tmp/$f.before")" ] || exit 24
    digest "$src" > "$tmp/$f.sha256"
    [ "$(cat "$tmp/$f.sha256")" != "$(cat "$tmp/$f.before")" ] || continue
    cp "$src" "$tmp/$f"
    [ "$(digest "$tmp/$f")" = "$(cat "$tmp/$f.sha256")" ] || exit 24
    ln "$f" "$tmp/$f.old"
    mv -f "$tmp/$f" "$f"
    changed=yes
done
if [ "$changed" = yes ]; then
    mihomo -t -d "$PWD" -f "$cfg" > "$tmp/test" 2>&1 || exit 25
fi
for f in geosite.dat geoip.dat; do
    [ ! -f "$tmp/$f.sha256" ] || mv -f "$tmp/$f.sha256" ".xkeen-$f.sha256"
done
done_ok=yes
echo "XK_GEO $managed $changed"
