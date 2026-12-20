# Executed under the subscription job's lock. No settings, cron or live config writes.
set -e
umask 077
matches() {
    [ -f "$1" ] && [ ! -L "$1" ] && [ "$(sha256sum "$1" | cut -d' ' -f1)" = "$2" ]
}
grep -Fq "$target daily" "$cron"
matches "$target" "$previous"
matches "$staged" "$expected"
if [ -n "$old_lock" ]; then
    sh -n "$staged"
    chmod 755 "$staged"
    if [ "$old_lock" = missing ]; then
        matches "$staged.lock" "$new_lock"
        sh -n "$staged.lock"
        # A missing helper is an additive upgrade. Never overwrite a concurrent install.
        [ ! -e "$helper" ] && [ ! -L "$helper" ] || exit 1
        ln "$staged.lock" "$helper"
    fi
    matches "$helper" "$new_lock"
else
    /opt/bin/python3 -c 'import sys; compile(open(sys.argv[1], "rb").read(), sys.argv[1], "exec")' "$staged"
    chmod 600 "$staged"
fi
[ ! -d "$target.previous" ] || exit 1
cp -p "$target" "$staged.backup"
matches "$staged.backup" "$previous"
mv -f "$staged.backup" "$target.previous"
matches "$target" "$previous"
mv -f "$staged" "$target"
if ! matches "$target" "$expected"; then
    mv -f "$target.previous" "$target"
    exit 1
fi
echo UPDATED
