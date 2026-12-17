# Entware has installed the base packages and created the SSH account.
export PATH=/opt/bin:/opt/sbin:/bin:/sbin:/usr/bin:/usr/sbin
usb_state() {
    printf '%s\n' "$1" > /opt/xkeen-usb.status
    logger -t XKeenUSB "$1"
}
umask 077
usb_state INSTALLING
if [ ! -x /opt/sbin/xkeen ] || [ ! -f /opt/sbin/_xkeen/04_tools/07_tools_downloaders/01_downloaders_mihomo.sh ]; then
    usb_state UNPACK_ERROR
elif ! opkg install curl tar jq ca-bundle > /opt/tmp/xkeen-usb.log 2>&1; then
    usb_state PACKAGES_ERROR
elif (umask 022; /opt/sbin/xkeen -i auto cores=all autostart=off) </dev/null >> /opt/tmp/xkeen-usb.log 2>&1 &&
    [ -x /opt/sbin/xray ] && [ -x /opt/sbin/mihomo ] && [ -x /opt/sbin/yq ] &&
    [ -x /opt/etc/init.d/rc.unslung ]; then
    usb_state READY
else
    usb_state INSTALL_ERROR
fi
umask 022
