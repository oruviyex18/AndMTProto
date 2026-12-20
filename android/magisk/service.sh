#!/system/bin/sh
# Magisk runs this at boot (late_start service, as root). It keeps nfqws and the
# iptables rules in step with AndMTProto, and refreshes the status file the app
# reads, until the module is disabled or removed in Magisk. Between rounds it
# watches for the app asking for another strategy (see take_request).
MODDIR=${0%/*}
. "$MODDIR/common.sh"

mkdir -p "$RUN_DIR"
echo $$ > "$SERVICE_PID"
until [ "$(getprop sys.boot_completed)" = 1 ]; do sleep 5; done
# It can't change until the next boot; write_status uses it.
BOOT_COUNT=$(boot_count)
log "service started (boot $BOOT_COUNT)"

# Sleeps up to $1 seconds, waking early when the app asks for another strategy.
nap() {
    local left=$1
    while [ "$left" -gt 0 ]; do
        sleep 5
        left=$((left - 5))
        new_request && return 0
    done
}

while true; do
    if [ -f "$MODDIR/disable" ] || [ -f "$MODDIR/remove" ]; then
        stop_all
        log "module disabled or removed in Magisk; stopped"
        exit 0
    fi
    new_request && take_request
    uid=$(app_uid)
    if [ -z "$uid" ]; then
        # AndMTProto isn't installed (or is being reinstalled): nothing to reshape.
        iptables -t mangle -S $CHAIN >/dev/null 2>&1 && log "AndMTProto not installed; rules removed"
        del_rules
        stop_nfqws
        sleep 30
        continue
    fi
    if ! nfqws_running; then
        if start_nfqws; then
            log "nfqws started: $(strategy)"
        else
            log "nfqws failed to start"
            drop_strategy && continue
            del_rules
            write_status failed "$uid"
            sleep 30
            continue
        fi
    fi
    if ! rules_for "$uid"; then
        if add_rules iptables "$uid" "$TG_V4"; then
            # IPv6 is a bonus: the app prefers IPv4 for Cloudflare.
            if add_rules ip6tables "$uid" "$TG_V6"; then
                touch "$RUN_DIR/v6"
                log "rules set for uid $uid (IPv4 and IPv6)"
            else
                rm -f "$RUN_DIR/v6"
                ip6tables -t mangle -D OUTPUT -j $CHAIN 2>/dev/null
                ip6tables -t mangle -F $CHAIN 2>/dev/null
                ip6tables -t mangle -X $CHAIN 2>/dev/null
                log "rules set for uid $uid (IPv4 only: IPv6 rules failed)"
            fi
        else
            # Nothing would reach nfqws: tell the app, so it doesn't count on plain TLS.
            log "iptables rules failed for uid $uid"
            del_rules
            write_status failed "$uid"
            sleep 30
            continue
        fi
    fi
    write_status running "$uid"
    nap 30
done
