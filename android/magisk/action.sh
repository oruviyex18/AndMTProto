#!/system/bin/sh
# The "Action" button in Magisk's module list: shows the state and restarts nfqws
# (the service starts it again within 30 s, with the first line of the current
# strategy.conf; the app asks for another one where that doesn't get TLS through).
MODDIR=${0%/*}
. "$MODDIR/common.sh"

echo "AndMTProto root mode"
if service_running; then
    echo "- service: running"
else
    # Killed in the middle of a boot: start it again, or the app would go on relying
    # on the last status it wrote.
    echo "- service: not running, starting it"
    setsid sh "$MODDIR/service.sh" </dev/null >/dev/null 2>&1 &
fi
uid=$(app_uid)
if [ -z "$uid" ]; then
    echo "- AndMTProto is not installed"
elif rules_for "$uid"; then
    echo "- rules: on for AndMTProto (uid $uid)"
else
    echo "- rules: not set yet"
fi
# strategy.conf may have changed: its first line again, and nothing set aside.
rm -f "$INDEX_FILE" "$BAD_FILE"
if nfqws_running; then
    echo "- nfqws: running, restarting it (the first strategy, unless AndMTProto asks for another)"
    stop_nfqws
else
    echo "- nfqws: not running"
fi
echo "- strategy $(($(strategy_index) + 1)) of $(strategy_count): $(strategy | sed "s|$MODDIR|@MODDIR@|g")"
if [ -f "$CONF" ]; then
    echo "- your strategy: $CONF (delete it for the module's default)"
else
    echo "- the module's default; to change it, copy $CONF.example to $CONF"
fi
echo "- log: $RUN_DIR/log"
tail -n 5 "$RUN_DIR/log" 2>/dev/null
