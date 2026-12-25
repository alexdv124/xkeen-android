# Read-only comparison, also sourced by the detached worker. Paths are absolute.
srcdir=/opt/etc/xray/dat
digest() {
    line=$(sha256sum "$1") || return 1
    printf '%s\n' "${line%% *}"
}
geo_pair() {
    cd "$(dirname "$cfg")" || return 1
    site=geosite.dat
    for file in geosite.dat GeoSite.dat GeoSite.DAT; do
        if [ -s "$file" ]; then site=$file; break; fi
    done
    if [ "$dat_mode" = false ] || { [ "$dat_mode" = auto ] && { [ -s Country.mmdb ] || [ -s country.mmdb ]; }; }; then
        ip=Country.mmdb
        [ -s "$ip" ] || ip=country.mmdb
    else
        ip=geoip.dat
        [ -s "$ip" ] || ip=GeoIP.dat
    fi
}
# Only adopt a legacy copy if it matched before the native update.
managed() {
    case "$1" in geosite.dat|geoip.dat) ;; *) return 1 ;; esac
    [ -f "$1" ] && [ ! -L "$1" ] && [ ! -L ".xkeen-$1.sha256" ] &&
        [ -s "$srcdir/${1%.dat}_v2fly.dat" ] || return 1
    local_hash=$(digest "$1") || return 1
    source_hash=$(digest "$srcdir/${1%.dat}_v2fly.dat") || return 1
    [ "$local_hash" = "$source_hash" ] ||
        grep -Fqx "$expected $1 $local_hash" "$base/before" 2>/dev/null ||
        [ "$local_hash" = "$(cat ".xkeen-$1.sha256" 2>/dev/null)" ]
}
eligible() {
    case "$1" in geosite.dat|geoip.dat) ;; *) return 1 ;; esac
    [ -f "$1" ] && [ ! -L "$1" ] && [ ! -L ".xkeen-$1.sha256" ] &&
        [ -s "$srcdir/${1%.dat}_v2fly.dat" ] && [ -s "$base/approved" ] || return 1
    before=$(digest "$1") || return 1
    after=$(digest "$srcdir/${1%.dat}_v2fly.dat") || return 1
    [ "$before" != "$after" ] &&
        grep -Fqx "$expected $1 $before $after" "$base/approved"
}
inspect_geo() {
    geo_pair || return 1
    for f in "$site" "$ip"; do
        case "$f" in
            *.mmdb) echo "GeoIP · MMDB, отдельно от XKeen"; continue ;;
            *[sS]ite*) source=geosite ;;
            *) source=geoip ;;
        esac
        src="$srcdir/${source}_v2fly.dat"
        if [ ! -s "$f" ]; then echo "$f отсутствует"
        elif [ ! -s "$src" ]; then echo "$f · нет источника V2Fly"
        elif [ "$(digest "$f")" = "$(digest "$src")" ]; then echo "$f совпадает с XKeen"
        elif eligible "$f"; then echo "$f · доступна синхронизация"
        else echo "$f · отдельная база, оставлена без изменений"
        fi
    done
}
