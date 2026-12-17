# Runs once within Entware's installer before the first Dropbear start.
set_xkeen_password() {
    account=/opt/etc/passwd
    [ ! -f /opt/etc/shadow ] || account=/opt/etc/shadow
    [ -f "$account" ] && [ ! -L "$account" ] || return 1
    [ -f /opt/xkeen.seed ] && [ ! -L /opt/xkeen.seed ] || return 1
    umask 077
    awk -F: 'BEGIN { OFS = ":" }
        NR == FNR {
            if (length($0) != 106 || $0 !~ /^\$6\$[a-zA-Z0-9.\/]+\$[a-zA-Z0-9.\/]+$/) exit 1
            hash=$0; next
        }
        $1=="root" { $2=hash; count++ }
        { print }
        END { if (count!=1 || !hash) exit 1 }
    ' /opt/xkeen.seed "$account" > "$account.xkeen" &&
    chmod 600 "$account.xkeen" && mv "$account.xkeen" "$account" && rm /opt/xkeen.seed
}
if ! set_xkeen_password; then
    echo PASSWORD_ERROR > /opt/xkeen-usb.status
    logger -t XKeenUSB "PASSWORD_ERROR"
    exit 1
fi
umask 022
