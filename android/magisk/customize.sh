# Magisk runs this while installing the module ($MODPATH, $ARCH, ui_print, abort).
SKIPUNZIP=0

[ "$ARCH" = "arm64" ] || abort "! AndMTProto root mode needs a 64-bit ARM phone (this one is $ARCH)"
# NFQUEUE built in shows in the targets list; as a kernel module it shows there only
# once loaded, so the kernel config counts too.
grep -q NFQUEUE /proc/net/ip_tables_targets 2>/dev/null \
    || zcat /proc/config.gz 2>/dev/null | grep -Eq '^CONFIG_NETFILTER_XT_TARGET_NFQUEUE=(y|m)' \
    || abort "! This phone's kernel has no NFQUEUE support; nfqws can't work here"

ui_print "- AndMTProto root mode: zapret nfqws for AndMTProto's own TLS"
set_perm "$MODPATH/bin/nfqws" 0 0 0755
for f in service.sh action.sh uninstall.sh common.sh; do
    set_perm "$MODPATH/$f" 0 0 0755
done

# The default strategy comes with the module, so updates bring a better one. A user's
# own strategy lives in $CONF_DIR/strategy.conf, outside the module, and updates keep
# it; the example next to it is always the current default.
CONF_DIR=/data/adb/andmtproto
OLD_DEFAULT=/data/adb/modules/andmtproto-nfqws/strategy.conf
mkdir -p "$CONF_DIR"
if [ -f "$CONF_DIR/strategy.conf" ] && [ -f "$OLD_DEFAULT" ] \
    && cmp -s "$CONF_DIR/strategy.conf" "$OLD_DEFAULT"; then
    # An unedited copy of the old default (the first module version made one).
    rm -f "$CONF_DIR/strategy.conf"
fi
cp "$MODPATH/strategy.conf" "$CONF_DIR/strategy.conf.example"
if [ -f "$CONF_DIR/strategy.conf" ]; then
    ui_print "- Using your strategy in $CONF_DIR/strategy.conf"
else
    ui_print "- Using the tested default strategies"
    ui_print "  (to change it: copy strategy.conf.example to strategy.conf in $CONF_DIR)"
fi
set_perm_recursive "$CONF_DIR" 0 0 0700 0600

if [ -d /data/data/io.github.oruviyex18.andmtproto ]; then
    ui_print "- AndMTProto found; root mode starts after a reboot"
else
    ui_print "- Install AndMTProto too; root mode starts once it's there (after a reboot)"
fi
ui_print "- AndMTProto then uses plain TLS for the CF proxy by itself"
