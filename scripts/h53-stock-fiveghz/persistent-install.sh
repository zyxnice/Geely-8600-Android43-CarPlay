#!/system/bin/sh
# Parked, exact-target deployment. Every action is explicit; no radio switching.
BB=/system/bin/busybox
D=/data/local/geely-stock5g-20261208
S=/data/local/tmp/geely-stock5g-20261208-a4
ORIG=0159a6954584f35596ef1657cdef48680d18c8f90d6728bce6ff9c0894ac6454
CAND=8f3d84677ff205dd23132a938a8aec595411b1be46e61f32fa6dde1e36825e2b
HOOK=70c427a0a3675d367ac79bd87224ab085ebc21ea703b2257127e698dbedbd5d4
G=/system/etc/geely-stock5g-guard-20261208.sh
LOCK=/data/local/tmp/geely-csa.lock
put_no=0
hash() { "$BB" sha256sum "$1" | "$BB" awk '{print $1}'; }
rw() { "$BB" mount -o remount,rw /system; }
ro() { sync; "$BB" mount -o remount,ro /system; }
put() {
    src=$1; dst=$2; mode=$3; owner=$4
    [ -f "$src" ] && [ ! -L "$src" ] && [ ! -L "$dst" ] || return 1
    slots=0
    while :; do
        put_no=$((put_no+1)); slots=$((slots+1))
        tmp="$dst.stock5g-$boot-$$-$put_no"
        [ ! -e "$tmp" ] && [ ! -L "$tmp" ] && break
        [ "$slots" -lt 32 ] || return 1
    done
    (set -C; cat "$src" > "$tmp") || return 1
    chmod "$mode" "$tmp" && "$BB" chown "$owner" "$tmp" || return 1
    [ "$(hash "$src")" = "$(hash "$tmp")" ] || return 1
    sync
    "$BB" mv "$tmp" "$dst" || return 1
    sync
    [ "$(hash "$src")" = "$(hash "$dst")" ]
}
phase() { echo "$1" > "$D/phase.new" && "$BB" mv "$D/phase.new" "$D/phase" && sync; }
guard_stopped() { [ "$(getprop init.svc.flash_recovery)" = stopped ]; }
mount_count() {
    count=$("$BB" awk '$2=="/system/bin/netd"{n++} END{print n+0}' /proc/mounts) || return 1
    case "$count" in ''|*[!0-9]*) return 1 ;; esac
    echo "$count"
}
target() {
    [ "$("$BB" id -u)" = 0 ] &&
    [ "$(getprop ro.product.board)" = C3ALFUS ] &&
    [ "$(getprop ro.build.display.id)" = 06.03.08600.H53.00060 ] &&
    [ "$(getprop ro.build.version.sdk)" = 18 ] &&
    [ "$("$BB" awk '/^Serial/{print $3}' /proc/cpuinfo)" = 070ba1d4ee7f9544 ]
}
unlock() {
    if [ "$(cat "$LOCK/owner" 2>/dev/null)" = "persistent:$$:$boot" ]; then
        rm "$LOCK/owner" && rmdir "$LOCK" || return 1
    elif [ -e "$LOCK" ]; then
        return 1
    fi
    return 0
}
release() {
    saved=$?
    trap - EXIT
    ro || saved=1
    unlock || saved=1
    exit "$saved"
}
target || exit 2
boot=$(cat /proc/sys/kernel/random/boot_id) || exit 2
case "$1" in
    prepare)
        [ ! -e "$D" ] && [ ! -L "$D" ] && [ ! -e "$G" ] || exit 2
        [ ! -L "$G" ] && [ ! -e /system/bin/.geely-stock5g-exercise-netd-20261208 ] &&
        [ ! -L /system/bin/.geely-stock5g-exercise-netd-20261208 ] &&
        [ ! -e /system/etc/.geely-stock5g-exercise-hook-20261208 ] &&
        [ ! -L /system/etc/.geely-stock5g-exercise-hook-20261208 ] || exit 2
        guard_stopped || exit 2
        [ "$(cat "$S/accepted")" = "$boot" ] && [ "$(cat "$S/exit")" = 0 ] || exit 2
        [ "$(hash /system/etc/install-recovery.sh)" = "$HOOK" ] || exit 2
        mkdir "$D" && chmod 700 "$D" || exit 1
        echo "$boot" > "$D/install-boot" || exit 1
        "$BB" cp /data/local/tmp/geely-stock5g-20261208-a1/netd.original "$D/netd.original" || exit 1
        "$BB" cp /system/etc/install-recovery.sh "$D/hook.original" || exit 1
        "$BB" cp "$S/netd.candidate" "$D/netd.candidate" || exit 1
        "$BB" cp "$S/boot-guard.sh" "$D/guard.sh" || exit 1
        [ "$(hash "$D/netd.original")" = "$ORIG" ] && [ "$(hash "$D/netd.candidate")" = "$CAND" ] && [ "$(hash "$D/hook.original")" = "$HOOK" ] || exit 1
        {
            echo '#!/system/bin/sh'
            echo '/system/bin/sh /system/etc/geely-stock5g-guard-20261208.sh'
            echo 'guard_rc=$?'
            echo '[ "$guard_rc" = 10 ] && exit 0'
            echo '[ "$guard_rc" = 0 ] || exit "$guard_rc"'
            cat "$D/hook.original"
        } > "$D/hook.wrapped"
        phase probe || exit 1
        mkdir "$LOCK" || exit 2
        echo "persistent:$$:$boot" > "$LOCK/owner"
        trap release EXIT
        rw || exit 1
        put "$D/guard.sh" "$G" 500 0:0 &&
        put "$D/netd.candidate" /system/bin/.geely-stock5g-exercise-netd-20261208 600 0:0 &&
        put "$D/hook.wrapped" /system/etc/.geely-stock5g-exercise-hook-20261208 600 0:0 &&
        put "$D/hook.wrapped" /system/etc/install-recovery.sh 544 0:0 || exit 1
        echo PREPARED_HOOK_ONLY_NETD_UNCHANGED
        ;;
    probe|exercise)
        guard_stopped || exit 2
        [ "$(hash /system/etc/install-recovery.sh)" = "$(hash "$D/hook.wrapped")" ] || exit 2
        [ "$(hash "$G")" = "$(hash "$D/guard.sh")" ] || exit 2
        phase "$1" || exit 1
        setprop ctl.start flash_recovery || exit 1
        echo GUARD_INIT_STARTED_$1
        ;;
    install)
        guard_stopped || exit 2
        [ "$(cat "$D/probe-passed")" = "$boot:root:survived" ] &&
        [ "$(cat "$D/exercise-passed")" = "$boot:restored-both:ro" ] || exit 2
        [ "$(hash "$D/netd.original")" = "$ORIG" ] && [ "$(hash "$D/netd.candidate")" = "$CAND" ] || exit 2
        [ "$(hash /system/etc/install-recovery.sh)" = "$(hash "$D/hook.wrapped")" ] && [ "$(hash "$G")" = "$(hash "$D/guard.sh")" ] || exit 2
        [ "$(hash /system/bin/netd)" = "$CAND" ] || exit 2
        count=$(mount_count) && [ "$count" = 1 ] || exit 2
        mkdir "$LOCK" || exit 2
        echo "persistent:$$:$boot" > "$LOCK/owner"
        trap release EXIT
        # Arm ON DISK first: power loss before/after rename is covered next boot.
        phase armed || exit 1
        rw || exit 1
        # The live executable pins this bind mount (normal umount returns EBUSY).
        # Detach only this verified mount; the mapped process keeps its inode.
        "$BB" umount -l /system/bin/netd || exit 1
        [ "$(hash /system/bin/netd)" = "$ORIG" ] || exit 1
        [ "$(hash /proc/1/root/system/bin/netd)" = "$ORIG" ] || exit 1
        count=$(mount_count) && [ "$count" = 0 ] || exit 1
        echo ORIGINAL_EXPOSED_IN_WORKER_AND_PID1_NO_BIND
        "$BB" sha256sum /system/bin/netd /proc/1/root/system/bin/netd
        put "$D/netd.candidate" /system/bin/netd 755 0:2000 || exit 1
        [ "$(hash /proc/1/root/system/bin/netd)" = "$CAND" ] || exit 1
        echo PERSISTENT_NETD_INSTALLED_NO_RADIO_RESTART
        ;;
    ack)
        [ "$(cat "$D/phase")" = armed ] || exit 2
        [ "$(hash /system/bin/netd)" = "$CAND" ] || exit 2
        case "$(cat "$D/waiting")" in "$boot:"*) ;; *) exit 2 ;; esac
        echo "$boot:business-accepted" > "$D/ack.new" || exit 1
        "$BB" mv "$D/ack.new" "$D/ack" || exit 1
        echo ACK_WRITTEN_WAIT_FOR_GUARD_ACCEPTANCE
        ;;
    finalize)
        guard_stopped && [ "$(cat "$D/accepted-boot")" = "$boot" ] && [ "$(cat "$D/phase")" = armed ] || exit 2
        [ "$boot" != "$(cat "$D/install-boot")" ] || exit 2
        [ "$(hash /system/bin/netd)" = "$CAND" ] && [ "$(hash "$D/hook.original")" = "$HOOK" ] || exit 2
        [ "$(hash /system/etc/install-recovery.sh)" = "$(hash "$D/hook.wrapped")" ] || exit 2
        count=$(mount_count) && [ "$count" = 0 ] || exit 2
        mkdir "$LOCK" || exit 2
        echo "persistent:$$:$boot" > "$LOCK/owner"
        trap release EXIT
        rw || exit 1
        put "$D/hook.original" /system/etc/install-recovery.sh 544 0:0 || exit 1
        phase committed || exit 1
        echo COMMITTED_ORIGINAL_RECOVERY_HOOK_RESTORED
        ;;
    manual-restore)
        # Only the local utility's explicit parked/reboot confirmation calls this.
        # Restoring the on-disk executable does not stop the mapped live process;
        # the following reboot restarts the complete stock network/DNS sequence.
        guard_stopped || exit 2
        [ "$(hash "$D/netd.original")" = "$ORIG" ] &&
        [ "$(hash /system/etc/install-recovery.sh)" = "$HOOK" ] || exit 2
        count=$(mount_count) && [ "$count" = 0 ] || exit 2
        case "$(cat "$D/phase")" in
            manual-restored)
                [ "$(hash /system/bin/netd)" = "$ORIG" ] || exit 2
                previous=$(cat "$D/manual-boot")
                case "$previous" in
                    ????????-????-????-????-????????????)
                        if [ "$boot" != "$previous" ]; then
                            echo H53_RESTORE_ALREADY_ORIGINAL
                            exit 0
                        fi ;;
                esac
                # A failed read-only remount/reboot in this boot must be retryable.
                ;;
            committed) ;;
            *) echo H53_RESTORE_NOT_READY; exit 2 ;;
        esac
        case "$(hash /system/bin/netd)" in "$CAND"|"$ORIG") ;; *) exit 2 ;; esac
        mkdir "$LOCK" || exit 2
        echo "persistent:$$:$boot" > "$LOCK/owner"
        trap release EXIT
        echo "$boot" > "$D/manual-boot.new" &&
        "$BB" mv "$D/manual-boot.new" "$D/manual-boot" && sync || exit 1
        rw || exit 1
        put "$D/netd.original" /system/bin/netd 755 0:2000 || exit 1
        phase manual-restored || exit 1
        ro || exit 1
        # /data survives reboot; do not rely on EXIT running during shutdown.
        unlock || exit 1
        echo H53_RESTORE_REBOOT
        /system/bin/reboot
        ;;
    *) exit 2 ;;
esac
