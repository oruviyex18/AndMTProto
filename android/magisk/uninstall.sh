#!/system/bin/sh
# Magisk runs this when the module is removed. The rules and nfqws are usually gone
# already (service.sh stops at the "remove" flag); this also covers a removal
# before the service ran. The user's strategy.conf in /data/adb/andmtproto goes too.
MODDIR=${0%/*}
. "$MODDIR/common.sh"
stop_all
rm -rf "$CONF_DIR" "$RUN_DIR"
