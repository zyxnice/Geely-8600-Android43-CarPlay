#!/system/bin/sh
# Fixed H53 maintenance payload. No environment-selected paths or live channel switching.
BB=/system/bin/busybox
D=/data/local/geely-stock5g-20261208
LOCK=/data/local/tmp/geely-csa.lock
NETD=/system/bin/netd
HOOKFILE=/system/etc/install-recovery.sh
ORIG=0159a6954584f35596ef1657cdef48680d18c8f90d6728bce6ff9c0894ac6454
CAND=8f3d84677ff205dd23132a938a8aec595411b1be46e61f32fa6dde1e36825e2b
HOOK=70c427a0a3675d367ac79bd87224ab085ebc21ea703b2257127e698dbedbd5d4
LEGACY_INSTALLER=305543001fbf588aa43cd8676908c2d3dfc1bf7791d5da82c9d31bf8eabd3e96
PRIVATE=/data/data/com.shihab.diplay.repair1.geely8600/files/geely-stock-hotspot
put_no=0
owned_lock=0
armed=0
complete=0
system_touched=0
now() { "$BB" cut -d. -f1 /proc/uptime; }
hash() { "$BB" sha256sum "$1" | "$BB" awk '{print $1}'; }
rw() {
    # Failure recovery may re-enter while this transaction still owns an RW mount.
    # Only that exact object may be reused; a foreign/mixed mount never qualifies.
    if [ "$system_touched" = 1 ] && [ -n "$write_mount" ] &&
            system_mount_identity /proc/self/mountinfo /proc/1/mountinfo rw; then
        [ "$write_mount" = "$("$BB" printf '%s\n' "$our_mount" | "$BB" awk '{print $1":"$2":"$3":"$4":"$5}')" ]
        return $?
    fi
    system_mount_identity /proc/self/mountinfo /proc/1/mountinfo ro || return 1
    next_mount=$("$BB" printf '%s\n' "$our_mount" | "$BB" awk '{print $1":"$2":"$3":"$4":"$5}')
    [ -z "$write_mount" ] || [ "$write_mount" = "$next_mount" ] || return 1
    write_mount=$next_mount
    system_touched=1
    "$BB" mount -o remount,rw /system || return 1
    system_mount_identity /proc/self/mountinfo /proc/1/mountinfo rw || return 1
    [ "$write_mount" = "$("$BB" printf '%s\n' "$our_mount" | "$BB" awk '{print $1":"$2":"$3":"$4":"$5}')" ]
}
system_readonly() {
    for mounts in /proc/mounts /proc/1/mounts; do
        "$BB" awk '$2=="/system"{n++;if($4 !~ /(^|,)ro(,|$)/)bad++} END{exit(n!=1 || bad!=0)}' "$mounts" || return 1
    done
}
ro() {
    sync
    "$BB" mount -o remount,ro /system || return 1
    system_readonly || return 1
    system_mount_identity /proc/self/mountinfo /proc/1/mountinfo ro || return 1
    [ -z "$write_mount" ] || [ "$write_mount" = "$("$BB" printf '%s\n' "$our_mount" | "$BB" awk '{print $1":"$2":"$3":"$4":"$5}')" ] || return 1
    system_touched=0
}
# TRANSACTION_FUNCTIONS_BEGIN: these exact functions also run on host temporary files.
# H53 BusyBox has no stat applet. Numeric ls columns retain uid/link/mode checks;
# malformed, multi-line and unexpected permission formats fail closed.
metadata() {
    listing=$("$BB" ls -ldn "$1") || return 1
    "$BB" printf '%s\n' "$listing" | "$BB" awk '
        NR==1 && NF>=4 && $1 ~ /^[-dlbcps][r-][w-][xsS-][r-][w-][xsS-][r-][w-][xtT-]$/ &&
        $2 ~ /^[0-9]+$/ && $2+0>0 && $3 ~ /^[0-9]+$/ {
            record=$3 ":" $2 ":" $1; valid=1
        }
        END {if(NR!=1 || !valid)exit 1; print record}'
}
regular() {
    [ -f "$1" ] && [ ! -L "$1" ] || return 1
    attributes=$(metadata "$1") || return 1
    case "$attributes" in 0:1:-?????????) ;; *) return 1 ;; esac
    permissions=${attributes##*:}
    case "$permissions" in ?????w????|????????w?) return 1 ;; esac
}
private_root() {
    [ -d "$D" ] && [ ! -L "$D" ] || return 1
    attributes=$(metadata "$D") || return 1
    case "$attributes" in 0:*:drwx------) return 0 ;; *) return 1 ;; esac
}
atomic_put() {
    src=$1; dst=$2; expected=$3; mode=$4; owner=$5
    [ -f "$src" ] && [ ! -L "$src" ] || return 1
    source_attributes=$(metadata "$src") || return 1
    case "$source_attributes" in *:1:-?????????) ;; *) return 1 ;; esac
    [ "$(hash "$src")" = "$expected" ] || return 1
    system_write_ready "$dst" || return 1
    if [ -e "$dst" ] || [ -L "$dst" ]; then regular "$dst" || return 1; fi
    slots=0
    while :; do
        put_no=$((put_no+1)); slots=$((slots+1))
        tmp="$dst.stockapp-$boot-$nonce-$$-$put_no"
        [ ! -e "$tmp" ] && [ ! -L "$tmp" ] && break
        [ "$slots" -lt 32 ] || return 1
    done
    (umask 077; set -C; cat "$src" > "$tmp") || return 1
    chmod "$mode" "$tmp" && "$BB" chown "$owner" "$tmp" || return 1
    regular "$tmp" && [ "$(hash "$tmp")" = "$expected" ] || return 1
    sync
    system_write_ready "$dst" || return 1
    "$BB" mv "$tmp" "$dst" || return 1
    sync
    regular "$dst" && [ "$(hash "$dst")" = "$expected" ]
}
put_text() {
    name=$1; value=$2
    put_no=$((put_no+1))
    source="$D/.metadata-$boot-$nonce-$$-$put_no"
    [ ! -e "$source" ] && [ ! -L "$source" ] || return 1
    (umask 077; set -C; "$BB" printf '%s\n' "$value" > "$source") || return 1
    atomic_put "$source" "$D/$name" "$(hash "$source")" 600 0:0 || return 1
    rm "$source"
}
phase() { put_text phase "$1"; }
stale_owned_lock() {
        [ -d "$LOCK" ] && [ ! -L "$LOCK" ] || return 1
        attributes=$(metadata "$LOCK") || return 1
        case "$attributes" in 0:*:drwx------) ;; *) return 1 ;; esac
        regular "$LOCK/owner" || return 1
        previous=$(cat "$LOCK/owner") || return 1
        # Only our versioned lock from a different boot is reclaimable.
        # Never delete CSA/persistent, same-boot, malformed or foreign locks.
        case "$previous" in stockapp:*:????????-????-????-????-????????????) ;; *) return 1 ;; esac
        previous_pid=$("$BB" printf '%s' "$previous" | "$BB" cut -d: -f2)
        previous_boot=$("$BB" printf '%s' "$previous" | "$BB" cut -d: -f3)
        case "$previous_pid" in ''|*[!0-9]*) return 1 ;; esac
        [ "$previous" = "stockapp:$previous_pid:$previous_boot" ] || return 1
        "$BB" printf '%s' "$previous_boot" | "$BB" grep -Eq '^[a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12}$' || return 1
        [ "$previous_boot" != "$boot" ] || return 1
        [ "$(ls -A "$LOCK" | "$BB" wc -l)" -eq 1 ] || return 1
}
lock() {
    if [ -e "$LOCK" ] || [ -L "$LOCK" ]; then
        stale_owned_lock || return 1
        rm "$LOCK/owner" && rmdir "$LOCK" || return 1
    fi
    (umask 077; mkdir "$LOCK") || return 1
    chmod 700 "$LOCK" || return 1
    (umask 077; set -C; echo "stockapp:$$:$boot" > "$LOCK/owner") || return 1
    owned_lock=1
}
unlock() {
    [ "$owned_lock" = 1 ] || return 0
    [ "$(cat "$LOCK/owner" 2>/dev/null)" = "stockapp:$$:$boot" ] || return 1
    rm "$LOCK/owner" && rmdir "$LOCK" || return 1
    owned_lock=0
}
# Equal target mount objects, not a claim that the complete namespaces are equal.
# Linux 3.0 exports mountinfo even when it has no ns/mnt inode. Missing/ambiguous
# objects, child binds, a different block device or asymmetric permissions refuse writes.
system_mount_record() {
    "$BB" awk -v mode="$2" '
        $5=="/system" {
            count++; sep=0
            for(i=7;i<=NF;i++) if($i=="-") {if(sep)bad=1; sep=i}
            if($1 !~ /^[0-9]+$/ || $2 !~ /^[0-9]+$/ || $3!="179:5" ||
                $4!="/" || sep<7 || sep+3!=NF || $(sep+1)!="ext4" ||
                $(sep+2)!="/dev/block/mmcblk0p5") bad=1
            n=split($6,options,","); yes=0; opposite=0
            for(i=1;i<=n;i++) {if(options[i]==mode)yes++; if(options[i]=="ro" || options[i]=="rw")opposite++}
            if(yes!=1 || opposite!=1)bad=1
            n=split($NF,options,","); yes=0; opposite=0
            for(i=1;i<=n;i++) {if(options[i]==mode)yes++; if(options[i]=="ro" || options[i]=="rw")opposite++}
            if(yes!=1 || opposite!=1)bad=1
            print $0
        }
        index($5,"/system/")==1 {bad=1}
        END {exit(count!=1 || bad)}' "$1"
}
system_mount_identity() {
    case "$3" in ro|rw) ;; *) return 1 ;; esac
    our_mount=$(system_mount_record "$1" "$3") || return 1
    init_mount=$(system_mount_record "$2" "$3") || return 1
    [ -n "$our_mount" ] && [ "$our_mount" = "$init_mount" ]
}
system_write_ready() {
    case "$1" in "$NETD"|"$HOOKFILE")
        system_mount_identity /proc/self/mountinfo /proc/1/mountinfo rw || return 1
        [ -n "$write_mount" ] && [ "$write_mount" = "$("$BB" printf '%s\n' "$our_mount" | "$BB" awk '{print $1":"$2":"$3":"$4":"$5}')" ] || return 1 ;;
    esac
}
mounts_clear() {
    for mounts in /proc/mounts /proc/1/mounts; do
        first=$("$BB" awk '$2=="/system/bin/netd" || $2=="/system/etc/install-recovery.sh" {n++} END{print n+0}' "$mounts") || return 1
        [ "$first" = 0 ] || return 1
    done
    our_ns=$("$BB" readlink /proc/self/ns/mnt 2>/dev/null)
    init_ns=$("$BB" readlink /proc/1/ns/mnt 2>/dev/null)
    if [ -n "$our_ns" ] || [ -n "$init_ns" ]; then
        [ -n "$our_ns" ] && [ "$our_ns" = "$init_ns" ] || return 1
    else
        [ ! -e /proc/self/ns/mnt ] && [ ! -L /proc/self/ns/mnt ] &&
            [ ! -e /proc/1/ns/mnt ] && [ ! -L /proc/1/ns/mnt ] || return 1
    fi
    system_mount_identity /proc/self/mountinfo /proc/1/mountinfo ro || return 1
    [ "$(hash "$NETD")" = "$(hash /proc/1/root/system/bin/netd)" ] &&
        [ "$(hash "$HOOKFILE")" = "$(hash /proc/1/root/system/etc/install-recovery.sh)" ]
}
restore_pair() {
    regular "$D/netd.original" && regular "$D/hook.original" &&
        [ "$(hash "$D/netd.original")" = "$ORIG" ] &&
        [ "$(hash "$D/hook.original")" = "$HOOK" ] || return 1
    rw || return 1
    atomic_put "$D/netd.original" "$NETD" "$ORIG" 755 0:2000 &&
        atomic_put "$D/hook.original" "$HOOKFILE" "$HOOK" 544 0:0
    restored=$?
    ro || restored=1
    return "$restored"
}
record_success() {
    # Terminal metadata precedes recovery-owner removal. If the latter fails, the
    # next boot recognizes this terminal record and finishes only hook cleanup.
    put_text accepted-boot "$boot" || return 1
    if [ "$wanted" = "$ORIG" ]; then phase manual-restored; else phase committed; fi || return 1
    rw && atomic_put "$D/hook.original" "$HOOKFILE" "$HOOK" 544 0:0 && ro
}
# TRANSACTION_FUNCTIONS_END
target() {
    [ "$("$BB" id -u)" = 0 ] &&
        [ "$(getprop ro.product.board)" = C3ALFUS ] &&
        [ "$(getprop ro.build.display.id)" = 06.03.08600.H53.00060 ] &&
        [ "$(getprop ro.build.version.sdk)" = 18 ]
}
runtime_hash() {
    runtime_pids=$("$BB" pidof netd 2>/dev/null)
    case "$runtime_pids" in ''|*[!0-9]*) return 1 ;; esac
    hash "/proc/$runtime_pids/exe"
}
lease_valid() {
    current=$(now) || return 1
    case "$current" in ''|*[!0-9]*) return 1 ;; esac
    [ "$current" -lt "$deadline" ] &&
        [ "$(cat "$PRIVATE/request-$nonce.lease" 2>/dev/null)" = "$nonce" ] &&
        [ "$(cat /proc/sys/kernel/random/boot_id)" = "$boot" ]
}
finish() {
    saved=$?
    trap - EXIT HUP INT TERM
    if [ "$armed" = 1 ] && [ "$complete" != 1 ]; then
        if phase rolled-back && restore_pair; then :
        else phase restore-failed || :; saved=1; fi
    fi
    if [ "$system_touched" = 1 ]; then ro || saved=1; fi
    unlock || saved=1
    exit "$saved"
}
recovery_ready() {
    private_root && regular "$D/netd.original" && regular "$D/hook.original" &&
        regular "$D/maintenance.sh" && regular "$D/script.sha256" &&
        [ "$(hash "$D/netd.original")" = "$ORIG" ] &&
        [ "$(hash "$D/hook.original")" = "$HOOK" ] || return 1
    recorded=$(cat "$D/script.sha256")
    case "$recorded" in ''|*[!a-f0-9]*) return 1 ;; esac
    [ "$("$BB" printf '%s' "$recorded" | "$BB" wc -c)" -eq 64 ] &&
        [ "$(hash "$D/maintenance.sh")" = "$recorded" ] || return 1
    [ -z "$payload_hash" ] || [ "$recorded" = "$payload_hash" ]
}
adoptable_root() {
    if [ -e "$D" ] || [ -L "$D" ]; then
        private_root || return 1
        if [ -e "$D/persistent-install.sh" ]; then
            regular "$D/persistent-install.sh" || return 1
            installer=$(hash "$D/persistent-install.sh")
            [ "$installer" = "$LEGACY_INSTALLER" ] || [ "$installer" = "$payload_shim" ] || return 1
        fi
        if [ -e "$D/maintenance.sh" ]; then
            regular "$D/maintenance.sh" && [ "$(hash "$D/maintenance.sh")" = "$payload_hash" ] || return 1
        fi
        for item in netd.original hook.original; do
            if [ -e "$D/$item" ] || [ -L "$D/$item" ]; then regular "$D/$item" || return 1; fi
        done
        if [ -e "$D/netd.original" ]; then [ "$(hash "$D/netd.original")" = "$ORIG" ] || return 1; fi
        if [ -e "$D/hook.original" ]; then [ "$(hash "$D/hook.original")" = "$HOOK" ] || return 1; fi
        previous_phase=$(cat "$D/phase" 2>/dev/null)
        case "$previous_phase" in ''|committed|manual-restored|rolled-back|aborted-before-install) ;; *) return 1 ;; esac
    fi
    [ "$(hash "$HOOKFILE")" = "$HOOK" ] && system_readonly
}
change_available() {
    if [ -e "$LOCK" ] || [ -L "$LOCK" ]; then
        if [ "$owned_lock" = 1 ] && [ "$(cat "$LOCK/owner" 2>/dev/null)" = "stockapp:$$:$boot" ]; then :
        else stale_owned_lock || return 1; fi
    fi
    [ "$(getprop init.svc.flash_recovery)" = stopped ] && mounts_clear
}
space_available() {
    for partition in /system /data; do
        # BusyBox may wrap a long filesystem name onto a separate line.
        available=$("$BB" df -k "$partition" | "$BB" awk 'NR>1 && NF>=5 {value=$(NF-2)} END{print value}') || return 1
        case "$available" in ''|*[!0-9]*) return 1 ;; esac
        [ "$available" -ge 1024 ] || return 1
    done
}
manual_ready() {
    recovery_ready && change_available || return 1
    case "$(hash "$NETD")" in "$ORIG"|"$CAND") ;; *) return 1 ;; esac
    hook=$(hash "$HOOKFILE")
    [ "$hook" = "$HOOK" ] ||
        { regular "$D/hook.wrapped" && [ "$hook" = "$(hash "$D/hook.wrapped")" ]; }
}
reboot_ready() {
    recovery_ready && regular "$D/phase" && regular "$D/target" &&
        [ ! -e "$LOCK" ] && [ ! -L "$LOCK" ] &&
        [ "$(getprop init.svc.flash_recovery)" = stopped ] && mounts_clear || return 1
    reboot_phase=$(cat "$D/phase")
    expected=$(cat "$D/target")
    [ "$reboot_phase" != rolled-back ] || expected=$ORIG
    case "$expected" in "$ORIG"|"$CAND") ;; *) return 1 ;; esac
    [ "$(hash "$NETD")" = "$expected" ] || return 1
    actual_hook=$(hash "$HOOKFILE")
    [ "$actual_hook" = "$HOOK" ] ||
        { regular "$D/hook.wrapped" && [ "$actual_hook" = "$(hash "$D/hook.wrapped")" ]; } || return 1
    case "$reboot_phase" in
        awaiting-boot) regular "$D/install-boot" && [ "$(cat "$D/install-boot")" = "$boot" ] || return 1 ;;
        committed|manual-restored|rolled-back)
            # A radio-only mismatch is not evidence that this helper owns a pending reboot.
            [ "$actual_hook" != "$HOOK" ] || [ "$(runtime_hash)" != "$expected" ] || return 1 ;;
        *) return 1 ;;
    esac
}
status() {
    disk=unknown
    if regular "$NETD" && regular "$HOOKFILE"; then disk=$(hash "$NETD") || disk=unknown; fi
    p=none; install=none; busy=0; recovery=0; recoverable=0; finalizing=0; can_reboot=0; can_enable=0; can_restore=0
    if [ -e "$D" ] || [ -L "$D" ]; then
        if private_root; then
            if [ -e "$D/phase" ]; then
                if regular "$D/phase"; then p=$(cat "$D/phase"); else p=unknown; fi
            fi
            if regular "$D/install-boot"; then install=$(cat "$D/install-boot"); fi
            if recovery_ready; then recoverable=1; fi
            case "$p" in committed|manual-restored)
                if regular "$D/hook.wrapped" && [ "$(hash "$HOOKFILE")" = "$(hash "$D/hook.wrapped")" ]; then finalizing=1; fi ;;
            esac
            case "$p" in committed|manual-restored|rolled-back)
                if [ "$recoverable" = 1 ]; then
                    runtime=$(runtime_hash) || runtime=unknown
                    case "$runtime" in "$ORIG"|"$CAND")
                        [ "$runtime" = "$disk" ] || finalizing=1 ;;
                    esac
                fi ;;
            esac
            case "$p" in manual-restored|rolled-back)
                if [ "$disk" != "$ORIG" ]; then recovery=1; finalizing=0; fi ;;
            esac
        else p=unknown; recovery=1; fi
    fi
    [ ! -e "$LOCK" ] && [ ! -L "$LOCK" ] || busy=1
    readonly=0
    if system_readonly; then readonly=1; else recovery=1; fi
    if reboot_ready; then can_reboot=1; fi
    if change_available && adoptable_root && space_available; then
        if [ "$disk" = "$ORIG" ] && [ "$(runtime_hash)" = "$disk" ]; then can_enable=1; fi
        if [ "$disk" = "$CAND" ]; then can_restore=1; fi
    fi
    if manual_ready; then can_restore=1; fi
    if [ "$busy" = 1 ] && [ "$recoverable" = 1 ] && regular "$LOCK/owner"; then
        previous=$(cat "$LOCK/owner")
        owner_pid=$("$BB" printf '%s' "$previous" | "$BB" cut -d: -f2)
        owner_boot=$("$BB" printf '%s' "$previous" | "$BB" cut -d: -f3)
        case "$owner_pid" in ''|*[!0-9]*) ;; *)
            if [ "$previous" = "stockapp:$owner_pid:$owner_boot" ] &&
                "$BB" printf '%s' "$owner_boot" | "$BB" grep -Eq '^[a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12}$' &&
                [ "$owner_boot" != "$boot" ]; then busy=0; fi ;;
        esac
    fi
    # Fixed wlan0 and foreground timeout are already verified on this H53 build.
    rf=$("$BB" timeout -t 2 -s 9 /system/bin/wl -i wlan0 chanspec 2>/dev/null | "$BB" head -c 120 | "$BB" tr '\r\n' '  ')
    ap=$("$BB" timeout -t 2 -s 9 /system/bin/wl -i wlan0 ap 2>/dev/null | "$BB" head -c 8 | "$BB" tr -d '\r\n ')
    up=$("$BB" timeout -t 2 -s 9 /system/bin/wl -i wlan0 isup 2>/dev/null | "$BB" head -c 8 | "$BB" tr -d '\r\n ')
    "$BB" printf 'H53_STOCK5G_BEGIN\nprotocol=1\ndisk=%s\nphase=%s\ninstall=%s\nboot=%s\nbusy=%s\nrecovery=%s\nrecoverable=%s\nfinalizing=%s\ncanEnable=%s\ncanRestore=%s\ncanReboot=%s\nreadonly=%s\nrf=%s\nap=%s\nup=%s\nH53_STOCK5G_END\n' "$disk" "$p" "$install" "$boot" "$busy" "$recovery" "$recoverable" "$finalizing" "$can_enable" "$can_restore" "$can_reboot" "$readonly" "$rf" "$ap" "$up"
}
stage() {
    adoptable_root && space_available || return 1
    # Existing evidence stays intact. Only exact known installer versions migrate.
    if [ -e "$D" ] || [ -L "$D" ]; then
        private_root || return 1
        if [ -e "$D/persistent-install.sh" ]; then
            regular "$D/persistent-install.sh" || return 1
            old=$(hash "$D/persistent-install.sh")
            [ "$old" = "$LEGACY_INSTALLER" ] || [ "$old" = "$shim_hash" ] || return 1
        fi
        if [ -e "$D/maintenance.sh" ]; then
            regular "$D/maintenance.sh" && [ "$(hash "$D/maintenance.sh")" = "$script_hash" ] || return 1
        fi
        for item in netd.original hook.original; do
            if [ -e "$D/$item" ] || [ -L "$D/$item" ]; then regular "$D/$item" || return 1; fi
        done
        if [ -e "$D/netd.original" ]; then [ "$(hash "$D/netd.original")" = "$ORIG" ] || return 1; fi
        if [ -e "$D/hook.original" ]; then [ "$(hash "$D/hook.original")" = "$HOOK" ] || return 1; fi
        p=$(cat "$D/phase" 2>/dev/null)
        case "$p" in ''|committed|manual-restored|rolled-back|aborted-before-install) ;; *) return 1 ;; esac
    else
        (umask 077; mkdir "$D") && chmod 700 "$D" || return 1
    fi
    [ "$(hash "$HOOKFILE")" = "$HOOK" ] || return 1
    # Bound leftover evidence rather than deleting files of uncertain ownership.
    leftovers=$("$BB" find "$D" -maxdepth 1 -name '*.stockapp-*' | "$BB" wc -l) || return 1
    [ "$leftovers" -le 32 ] || return 1
    for folder in /system/bin /system/etc; do
        leftovers=$("$BB" find "$folder" -maxdepth 1 -name '*.stockapp-*' | "$BB" wc -l) || return 1
        [ "$leftovers" -le 8 ] || return 1
    done
    available=$("$BB" df -k /system | "$BB" awk 'NR>1 && NF>=5 {value=$(NF-2)} END{print value}') || return 1
    case "$available" in ''|*[!0-9]*) return 1 ;; esac
    [ "$available" -ge 1024 ] || return 1
    atomic_put "$PRIVATE/original-$nonce.bin" "$D/netd.original" "$ORIG" 600 0:0 &&
        atomic_put "$HOOKFILE" "$D/hook.original" "$HOOK" 600 0:0 &&
        atomic_put "$PRIVATE/maintenance.sh" "$D/maintenance.sh" "$script_hash" 500 0:0 &&
        atomic_put "$PRIVATE/legacy-shim.sh" "$D/persistent-install.sh" "$shim_hash" 500 0:0 || return 1
    put_text script.sha256 "$script_hash" || return 1
    wrapper="$D/hook.wrapped"
    atomic_put "$PRIVATE/hook-wrapper.sh" "$wrapper" "$wrapper_hash" 500 0:0 || return 1
    lease_valid || return 1
    put_text install-boot "$boot" && put_text target "$wanted" &&
        put_text accepted-boot none && phase preparing || return 1
    lease_valid || return 1
    armed=1
    rw || return 1
    # Durable backup+hook+prepared marker are in place BEFORE netd changes.
    atomic_put "$wrapper" "$HOOKFILE" "$wrapper_hash" 544 0:0 && ro || return 1
    phase armed
}
install() {
    wanted=$1
    current=$(hash "$NETD") || return 1
    case "$current" in "$ORIG"|"$CAND") ;; *) return 1 ;; esac
    if [ "$current" = "$wanted" ]; then
        previous_phase=$(cat "$D/phase" 2>/dev/null)
        case "$previous_phase" in ''|committed|manual-restored|rolled-back|aborted-before-install) ;; *) return 1 ;; esac
        [ "$(hash "$HOOKFILE")" = "$HOOK" ] && system_readonly || return 1
        echo H53_STOCK5G_ALREADY_CONFIGURED
        return 0
    fi
    mounts_clear && [ "$(getprop init.svc.flash_recovery)" = stopped ] || return 1
    lock || return 1
    trap finish EXIT
    trap 'exit 1' HUP INT TERM
    current=$(hash "$NETD") || return 1
    case "$current" in "$ORIG"|"$CAND") ;; *) return 1 ;; esac
    if [ "$current" = "$wanted" ]; then
        previous_phase=$(cat "$D/phase" 2>/dev/null)
        case "$previous_phase" in ''|committed|manual-restored|rolled-back|aborted-before-install) ;; *) return 1 ;; esac
        [ "$(hash "$HOOKFILE")" = "$HOOK" ] && system_readonly || return 1
        complete=1
        unlock || return 1
        trap - EXIT HUP INT TERM
        echo H53_STOCK5G_ALREADY_CONFIGURED
        return 0
    fi
    # Do not start a new 5GHz trial on top of a previous, not-yet-restarted restoration.
    [ "$wanted" != "$CAND" ] || [ "$(runtime_hash)" = "$current" ] || return 1
    lease_valid || return 1
    stage || return 1
    rw || return 1
    atomic_put "$PRIVATE/target-$nonce.bin" "$NETD" "$wanted" 755 0:2000 || return 1
    [ "$(hash /proc/1/root/system/bin/netd)" = "$wanted" ] || return 1
    ro && phase awaiting-boot || return 1
    if [ "$wanted" = "$ORIG" ]; then put_text manual-boot "$boot" || return 1; fi
    complete=1
    unlock || return 1
    trap - EXIT HUP INT TERM
    echo H53_STOCK5G_REBOOT_REQUESTED
    /system/bin/reboot
}
guard() {
    private_root && regular "$D/maintenance.sh" && regular "$D/phase" || return 1
    previous_phase=$(cat "$D/phase")
    case "$previous_phase" in preparing|armed|awaiting-boot|recovering|restore-failed|committed|manual-restored|rolled-back) ;; *) return 1 ;; esac
    [ "$(cat "$D/install-boot")" != "$boot" ] || return 1
    lock || return 1
    trap finish EXIT
    trap 'exit 1' HUP INT TERM
    wanted=$(cat "$D/target")
    case "$wanted" in "$CAND"|"$ORIG") ;; *) return 1 ;; esac
    if [ "$previous_phase" = rolled-back ]; then
        restore_pair || return 1
        complete=1
        unlock || return 1
        trap - EXIT HUP INT TERM
        pids=$("$BB" pidof netd 2>/dev/null)
        case "$pids" in ''|*[!0-9]*) ;; *)
            if [ "$(hash "/proc/$pids/exe")" = "$ORIG" ]; then return 0; fi ;;
        esac
        /system/bin/reboot
        return 20
    fi
    # A power loss after the terminal record but before hook cleanup resumes cleanup.
    # The terminal record is never written after taking away the recovery owner.
    case "$previous_phase" in committed|manual-restored)
        recovery_ready || return 1
        accepted=$(cat "$D/accepted-boot" 2>/dev/null)
        if [ "$previous_phase" = manual-restored ] && [ "$accepted" = none ]; then
            regular "$D/manual-boot" && [ "$(cat "$D/manual-boot")" != "$boot" ] &&
                [ "$wanted" = "$ORIG" ] || return 1
            # This is a persisted recovery intent, not a claim that restore_pair already ran.
            # Power loss may have left candidate netd in place; reconcile it before cleanup.
            case "$(hash "$NETD")" in "$ORIG"|"$CAND") ;; *) return 1 ;; esac
            restore_pair || return 1
            complete=1
            unlock || return 1
            trap - EXIT HUP INT TERM
            pids=$("$BB" pidof netd 2>/dev/null)
            case "$pids" in ''|*[!0-9]*) ;; *)
                if [ "$(hash "/proc/$pids/exe")" = "$ORIG" ]; then return 0; fi ;;
            esac
            /system/bin/reboot
            return 20
        else
            regular "$D/accepted-boot" &&
                "$BB" printf '%s' "$accepted" | "$BB" grep -Eq '^[a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12}$' &&
                [ "$accepted" != "$(cat "$D/install-boot")" ] &&
                [ "$(hash "$NETD")" = "$wanted" ] || return 1
        fi
        rw && atomic_put "$D/hook.original" "$HOOKFILE" "$HOOK" 544 0:0 && ro || return 1
        complete=1
        unlock || return 1
        trap - EXIT HUP INT TERM
        return 0 ;;
    esac
    phase recovering || return 1
    start=$(now)
    case "$start" in ''|*[!0-9]*) start=0; stop=0 ;; *) stop=$((start+90)) ;; esac
    stable=0; good=0
    while :; do
        time_now=$(now)
        case "$time_now" in ''|*[!0-9]*) break ;; esac
        [ "$time_now" -lt "$stop" ] || break
        healthy=0
        pids=$("$BB" pidof netd 2>/dev/null)
        case "$pids" in ''|*[!0-9]*) ;; *)
            if [ "$(getprop init.svc.netd)" = running ] &&
                [ "$(hash "/proc/$pids/exe")" = "$wanted" ] &&
                [ "$(hash "$NETD")" = "$wanted" ] && mounts_clear; then healthy=1; fi ;;
        esac
        if [ "$healthy" = 1 ]; then stable=$((stable+1)); else stable=0; fi
        # Local startup integrity != RF/CarPlay acceptance. AP off/no phone is permitted.
        if [ "$stable" -ge 15 ]; then good=1; break; fi
        sleep 2
    done
    if [ "$good" = 1 ]; then
        record_success || return 1
        complete=1
        unlock || return 1
        trap - EXIT HUP INT TERM
        return 0
    fi
    if phase rolled-back && restore_pair; then
        complete=1
        unlock || return 1
        trap - EXIT HUP INT TERM
        # The original hook is restored already: at most one automatic reboot.
        /system/bin/reboot
        return 20
    fi
    phase restore-failed || :
    # Retain recovery for a physical restart, never reboot on failed restore.
    complete=1
    return 1
}
manual_restore() {
    recovery_ready || return 1
    current_hook=$(hash "$HOOKFILE") || return 1
    [ "$current_hook" = "$HOOK" ] ||
        { regular "$D/hook.wrapped" && [ "$current_hook" = "$(hash "$D/hook.wrapped")" ]; } || return 1
    [ "$(getprop init.svc.flash_recovery)" = stopped ] && mounts_clear || return 1
    current=$(hash "$NETD")
    case "$current" in "$ORIG"|"$CAND") ;; *) return 1 ;; esac
    running_original=0
    pids=$("$BB" pidof netd 2>/dev/null)
    case "$pids" in ''|*[!0-9]*) ;; *)
        if [ "$(hash "/proc/$pids/exe")" = "$ORIG" ]; then running_original=1; fi ;;
    esac
    if [ "$current" = "$ORIG" ] && [ "$running_original" = 1 ]; then
        if [ "$current_hook" = "$HOOK" ] && system_readonly &&
            [ "$(cat "$D/phase")" = manual-restored ]; then
            echo H53_STOCK5G_ALREADY_CONFIGURED
            return 0
        fi
        lock || return 1
        trap finish EXIT
        trap 'exit 1' HUP INT TERM
        put_text manual-boot "$boot" && put_text target "$ORIG" && put_text accepted-boot none &&
            phase manual-restored || return 1
        # Reconcile an interrupted prepare even when the netd bytes are already original.
        # Metadata alone must never make a still-wrapped hook look complete.
        if [ "$current_hook" != "$HOOK" ]; then
            rw && atomic_put "$D/hook.original" "$HOOKFILE" "$HOOK" 544 0:0 && ro || return 1
        elif ! system_readonly; then
            ro || return 1
        fi
        complete=1
        unlock || return 1
        trap - EXIT HUP INT TERM
        echo H53_STOCK5G_ALREADY_CONFIGURED
        return 0
    fi
    lock || return 1
    trap finish EXIT
    trap 'exit 1' HUP INT TERM
    put_text manual-boot "$boot" && put_text target "$ORIG" &&
        put_text accepted-boot none && phase manual-restored && restore_pair || return 1
    complete=1
    unlock || return 1
    trap - EXIT HUP INT TERM
    echo H53_RESTORE_REBOOT
    /system/bin/reboot
}
target || exit 2
boot=$(cat /proc/sys/kernel/random/boot_id) || exit 2
case "$boot" in ????????-????-????-????-????????????) ;; *) exit 2 ;; esac
umask 077
payload_hash=$4
payload_shim=$5
case "$1" in
    status) status ;;
    guard) nonce=guard; guard ;;
    manual-restore) nonce=restore; manual_restore ;;
    enable|restore)
        nonce=$2; deadline=$3; script_hash=$4; shim_hash=$5; wrapper_hash=$6
        case "$nonce" in ''|*[!a-f0-9]*) exit 2 ;; esac
        [ "$("$BB" printf '%s' "$nonce" | "$BB" wc -c)" -eq 32 ] || exit 2
        case "$deadline" in ''|*[!0-9]*) exit 2 ;; esac
        for digest in "$script_hash" "$shim_hash" "$wrapper_hash"; do
            case "$digest" in ''|*[!a-f0-9]*) exit 2 ;; esac
            [ "$("$BB" printf '%s' "$digest" | "$BB" wc -c)" -eq 64 ] || exit 2
        done
        if [ "$1" = enable ]; then
            install "$CAND"
        else
            previous_phase=$(cat "$D/phase" 2>/dev/null)
            case "$previous_phase" in preparing|armed|awaiting-boot|recovering|restore-failed|committed|manual-restored|rolled-back)
                if recovery_ready; then lease_valid && manual_restore; else install "$ORIG"; fi ;;
                ''|aborted-before-install) install "$ORIG" ;;
                *) exit 2 ;;
            esac
        fi
        ;;
    reboot)
        nonce=$2; deadline=$3
        lease_valid && reboot_ready || exit 2
        echo H53_STOCK5G_REBOOT_REQUESTED
        /system/bin/reboot ;;
    *) exit 2 ;;
esac
exit $?
