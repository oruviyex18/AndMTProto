#!/system/bin/sh
# Magisk runs this at boot (late_start service, as root). It keeps nfqws and the
# iptables rules in step with AndMTProto, and refreshes the status file the app
# reads, until the module is disabled or removed in Magisk.
MODDIR=${0%/*}
. "$MODDIR/common.sh"

mkdir -p "$RUN_DIR"
until [ "$(getprop sys.boot_completed)" = 1 ]; do sleep 5; done
log "service started"

while true; do
    if [ -f "$MODDIR/disable" ] || [ -f "$MODDIR/remove" ]; then
        stop_all
        log "module disabled or removed in Magisk; stopped"
        exit 0
    fi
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
            del_rules
            write_status failed "$uid"
            sleep 30
            continue
        fi
    fi
    if ! rules_for "$uid"; then
        if add_rules iptables "$uid" "$TG_V4" && add_rules ip6tables "$uid" "$TG_V6"; then
            log "rules set for uid $uid"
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
    sleep 30
done
