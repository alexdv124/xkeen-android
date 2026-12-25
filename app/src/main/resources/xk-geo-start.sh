# The worker owns the lock. Only wait for its acknowledgement, never the downloads.
set -eu
umask 077
( trap '' HUP; exec sh "$worker" ) </dev/null >/dev/null 2>&1 &
pid=$!
for n in 1 2 3 4 5; do
    [ ! -s "$worker.ack" ] || break
    kill -0 "$pid" 2>/dev/null || break
    sleep 1
done
if [ -s "$worker.ack" ]; then
    cat "$worker.ack"
    rm -f "$worker.ack"
else
    exit 1
fi
