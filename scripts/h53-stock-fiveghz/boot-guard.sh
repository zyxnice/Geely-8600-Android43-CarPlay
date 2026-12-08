#!/system/bin/sh
# Temporary, synchronous flash_recovery guard. No wireless commands or network dependency.
BB=/system/bin/busybox
D=/data/local/geely-stock5g-20261208
ORIG=0159a6954584f35596ef1657cdef48680d18c8f90d6728bce6ff9c0894ac6454
HOOK=70c427a0a3675d367ac79bd87224ab085ebc21ea703b2257127e698dbedbd5d4
put_no=0
hash() { "$BB" sha256sum "$1" | "$BB" awk '{print $1}'; }
now() { "$BB" cut -d. -f1 /proc/uptime; }
log() { echo "$(now) $*" >> "$D/guard.log"; }
rw() { "$BB" mount -o remount,rw /system; }
ro() { sync; "$BB" mount -o remount,ro /system; }
atomic_put() {
    src=$1; dst=$2; expected=$3; mode=$4; owner=$5
    [ -f "$src" ] && [ ! -L "$src" ] && [ "$(hash "$src")" = "$expected" ] || return 1
    [ -f "$dst" ] && [ ! -L "$dst" ] || return 1
    # Preserve interrupted/unknown temp files; a new boot must not reuse old PID names.
    slots=0
    while :; do
        put_no=$((put_no+1)); slots=$((slots+1))
        tmp="$dst.stock5g-$boot-$$-$put_no"
        [ ! -e "$tmp" ] && [ ! -L "$tmp" ] && break
        [ "$slots" -lt 32 ] || return 1
    done
    (set -C; cat "$src" > "$tmp") || return 1
    chmod "$mode" "$tmp" && "$BB" chown "$owner" "$tmp" || return 1
    [ "$(hash "$tmp")" = "$expected" ] || return 1
    sync
    "$BB" mv "$tmp" "$dst" || return 1
    sync
    [ "$(hash "$dst")" = "$expected" ]
}
restore_pair() {
    rw || { log RESTORE_REMOUNT_FAILED; return 1; }
    atomic_put "$D/netd.original" "$1" "$ORIG" 755 0:2000 &&
        atomic_put "$D/hook.original" "$2" "$HOOK" 544 0:0
    result=$?
    ro || result=1
    [ "$result" = 0 ] || log RESTORE_PAIR_FAILED
    return "$result"
}
guard_main() {
    [ "$("$BB" id -u)" = 0 ] || return 1
    [ -d "$D" ] && [ ! -L "$D" ] || return 1
    [ "$(hash "$D/netd.original")" = "$ORIG" ] &&
        [ "$(hash "$D/hook.original")" = "$HOOK" ] || return 1
    boot=$(cat /proc/sys/kernel/random/boot_id) || return 1
    case "$boot" in ????????-????-????-????-????????????) ;; *) return 1 ;; esac
    log "GUARD_ENTER pid=$$ uid=0 boot=$boot phase=$(cat "$D/phase")"
    case "$(cat "$D/phase")" in
        probe|exercise)
            if [ "$boot" != "$(cat "$D/install-boot")" ]; then
                # Interrupted preparation never installed candidate netd. Restore
                # stock maintenance on the next boot instead of repeating tests.
                restore_pair /system/bin/netd /system/etc/install-recovery.sh || return 1
                echo aborted-before-install > "$D/phase"
                sync
                log PREPARATION_INTERRUPTED_STOCK_RESTORED
                return 0
            fi ;;
    esac
    case "$(cat "$D/phase")" in
        probe)
            echo "$boot:$$" > "$D/probe-started"
            sleep 8
            echo "$boot:root:survived" > "$D/probe-passed"
            log PROBE_PASSED
            return 10 ;;
        exercise)
            # Same atomic restore functions on disposable files on the REAL /system fs.
            # This exercises timeout/no-ACK without changing netd or rebooting the car.
            sleep 6
            restore_pair /system/bin/.geely-stock5g-exercise-netd-20261208 /system/etc/.geely-stock5g-exercise-hook-20261208 || return 1
            echo "$boot:restored-both:ro" > "$D/exercise-passed"
            log EXERCISE_PASSED_NO_NETWORK_NO_REBOOT
            return 10 ;;
        armed) ;;
        *) log REFUSED_UNKNOWN_PHASE; return 1 ;;
    esac
    start=$(now)
    # Unknown monotonic clock means no acceptance window: default to recovery.
    case "$start" in ''|*[!0-9]*) start=0; end=0 ;; *) end=$((start+600)) ;; esac
    echo "$boot:$$:$end" > "$D/waiting"
    while :; do
        current=$(now)
        case "$current" in ''|*[!0-9]*) break ;; esac
        [ "$current" -lt "$end" ] || break
        if [ "$(cat "$D/ack" 2>/dev/null)" = "$boot:business-accepted" ]; then
            echo "$boot" > "$D/accepted-boot"
            log ACK_ACCEPTED
            return 0
        fi
        sleep 2
    done
    log NO_CURRENT_BOOT_ACK_RESTORE_ORIGINAL
    restored=0
    attempts=0
    while [ "$attempts" -lt 3 ]; do
        attempts=$((attempts+1))
        if restore_pair /system/bin/netd /system/etc/install-recovery.sh; then
            restored=1
            break
        fi
        log "RESTORE_RETRY_$attempts"
        sleep 5
    done
    if [ "$restored" != 1 ]; then
        # Retain armed state: a later physical restart retries recovery. Never
        # claim success or reboot into an endless loop after a failed disk write.
        echo "$boot:restore-failed:armed-retained" > "$D/restore-failed"
        log RESTORE_FAILED_NO_REBOOT_ARMED_RETAINED
        return 1
    fi
    echo rolled-back > "$D/phase"
    sync
    log RESTORED_BOTH_REBOOT_ONCE
    /system/bin/reboot
    return 20
}
# Foreground execution is intentional: init must retain this oneshot service.
trap '' HUP
guard_main
exit $?
