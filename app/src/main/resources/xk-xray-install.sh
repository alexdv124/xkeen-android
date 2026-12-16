# The caller supplies a private work directory, a list of controlled filenames,
# expected file digests and replacement payloads. Keep third-party JSON in the test.
set -eu
umask 077
xk_config_lock || { echo XK_BUSY; exit 1; }
cd "$work"
mkdir before candidate
for source in "$live"/*.json; do
    [ -f "$source" ] || continue
    cp -p "$source" candidate/
done
verify() {
    folder="$1"
    while read -r hash name; do
        if [ "$hash" = missing ]; then
            [ ! -e "$folder/$name" ] || return 1
        else
            [ "$(sha256sum "$folder/$name" | cut -d' ' -f1)" = "$hash" ] || return 1
        fi
    done < "$2"
}
verify "$live" expected || { echo XK_CONFLICT; exit 1; }
verify next payloads || { echo XK_INVALID; exit 1; }
for name in $files; do
    if [ -f "$live/$name" ]; then cp -p "$live/$name" "before/$name"; fi
    if [ -f "next/$name" ]; then cp "next/$name" "candidate/$name"
    else rm -f "candidate/$name"; fi
done
export XRAY_LOCATION_ASSET=/opt/etc/xray/dat
if ! XRAY_LOCATION_CONFDIR="$work/candidate" xray run -test -confdir "$work/candidate/" >test.log 2>&1; then
    echo XK_INVALID
    exit 1
fi
verify "$live" expected || { echo XK_CONFLICT; exit 1; }
verify next payloads || { echo XK_INVALID; exit 1; }
restart_core() {
    [ "$restart" = yes ] || return 0
    "$init" restart >/dev/null 2>&1 || return 1
    sleep 2
    pidof xray >/dev/null
}
rollback() {
    trap - EXIT HUP INT TERM
    ok=yes
    for name in $files; do
        if [ -f "before/$name" ]; then mv "before/$name" "$live/$name" || ok=no
        else rm -f "$live/$name" || ok=no; fi
    done
    restart_core || ok=no
    if [ "$ok" = yes ]; then echo XK_ROLLED_BACK; else echo XK_ROLLBACK_FAILED; fi
    xk_config_unlock
    exit 1
}
trap rollback EXIT
trap 'exit 1' HUP INT TERM
for name in $files; do
    if [ -f "next/$name" ]; then mv "next/$name" "$live/$name"
    else rm -f "$live/$name"; fi
done
restart_core || exit 1
trap 'xk_config_unlock' EXIT
trap - HUP INT TERM
echo XK_APPLIED
