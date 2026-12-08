#!/system/bin/sh
/system/bin/sh /data/local/geely-stock5g-20261208/maintenance.sh guard
guard_rc=$?
[ "$guard_rc" = 0 ] || exit "$guard_rc"
/system/bin/sh /data/local/geely-stock5g-20261208/hook.original
