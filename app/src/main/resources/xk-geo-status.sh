# Read only. Never execute the saved state or trust the log as job metadata.
set -eu
action=none
phase=idle
if [ -s "$base/state" ]; then
    read -r action phase pid stamp < "$base/state"
    case "$action" in update|sync) ;; *) exit 1 ;; esac
    case "$pid" in ''|*[!0-9]*) exit 1 ;; esac
    if [ "$phase" = running ] && { ! kill -0 "$pid" 2>/dev/null ||
        [ "$(cat "$XK_CONFIG_LOCK/pid" 2>/dev/null || true)" != "$pid" ]; }; then
        phase=interrupted
    fi
fi
echo "XK_GEO $action $phase"
for op in update sync; do
    if [ -s "$base/$op.log" ]; then
        tail -c 24576 "$base/$op.log" | tr '\r' '\n' | sed "s/^/$op /"
        echo
    fi
done
echo XK_END
