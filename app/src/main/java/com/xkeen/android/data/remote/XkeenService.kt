package com.xkeen.android.data.remote

/** Resolve the Entware service at execution time. Its startup priority can change. */
internal object XkeenService {
    // Never source an init script while reading its settings.
    val resolve = """
        # XK_SERVICE
        init=''
        for candidate in /opt/etc/init.d/S[0-9][0-9]xkeen; do
            [ -f "${'$'}candidate" ] && [ -x "${'$'}candidate" ] || continue
            if [ -n "${'$'}init" ]; then
                [ "${'$'}candidate" -ef "${'$'}init" ] && continue
                echo XK_SERVICE_AMBIGUOUS >&2
                exit 2
            fi
            init="${'$'}candidate"
        done
        [ -n "${'$'}init" ] || { echo XK_SERVICE_MISSING >&2; exit 2; }
        configured=${'$'}(awk '
            /^[[:space:]]*name_client[[:space:]]*=/ {
                sub(/^[^=]*=[[:space:]]*/, "")
                sub(/[[:space:]]*(#.*)?$/, "")
                gsub(/["\047]/, "")
                print
                exit
            }' "${'$'}init")
    """.trimIndent() + "\n"

    val readAutostart = resolve + """
        awk '
            /^[[:space:]]*start_auto[[:space:]]*=/ {
                sub(/^[^=]*=[[:space:]]*/, "")
                sub(/[[:space:]]*(#.*)?$/, "")
                gsub(/["\047]/, "")
                print
            }' "${'$'}init"
    """.trimIndent()

    val configuredCore = resolve + "echo \"\$configured\""
    val requireXray = resolve + "[ \"\$configured\" = xray ]"
    val start = resolve + "fd_out=true \"\$init\" start on 2>&1"
    val stop = resolve + "\"\$init\" stop 2>&1"
    val restartXray = "$requireXray && \"\$init\" restart 2>&1"
}
