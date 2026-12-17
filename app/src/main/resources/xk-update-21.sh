# Run the installed 2.1 updater with its original $0 and arguments. Keep its
# backup, download verification, staged replacement and exec of -uk_post_update.
# Only the old extraction call needs help: some tar implementations require
# an explicit directory header when asked for the _xkeen member by name.
tar() {
    if [ "$#" != 6 ] || [ "$1" != -xzf ] || [ "$2" != "$tmp_ram/xkeen.tar.gz" ] ||
       [ "$3" != -C ] || [ "$4" != "$install_dir/.xkeen.stage.$$" ] ||
       [ "$5" != xkeen ] || [ "$6" != _xkeen ]; then
        command tar "$@"
        return $?
    fi

    # Full extraction is confined to the updater's fresh staging directory.
    # Keep the original two-root restriction and reject links and special files.
    (
        export LC_ALL=C
        [ -d "$4" ] && [ ! -L "$4" ] || exit 1
        names=$(command tar -tzf "$2") || exit 1
        types=$(command tar -tvzf "$2") || exit 1
        if ! printf '%s\n' "$names" | awk '
            $0 != "xkeen" && $0 !~ /^_xkeen(\/[A-Za-z0-9_.-]+)*\/?$/ {exit 1}
            /\/(\.|\.\.)(\/|$)/ || seen[$0]++ {exit 1}
        ' || ! printf '%s\n' "$types" | awk '!/^[-d]/ {exit 1}'; then
            echo "Ошибка распаковки XKeen. В архиве есть неожиданные пути или типы файлов." >&2
            exit 1
        fi
        command tar -xzf "$2" -C "$4" || exit 1
        for part in xkeen _xkeen/import.sh _xkeen/01_info/01_info_variable.sh _xkeen/02_install/03_install_xkeen.sh; do
            if [ ! -f "$4/$part" ] || [ ! -s "$4/$part" ]; then
                echo "Ошибка распаковки XKeen. Нет файла $part." >&2
                exit 1
            fi
        done
    )
}
. "$0"
