# Shared by service.sh, action.sh and uninstall.sh (sourced, root, Magisk's busybox ash).
#
# AndMTProto root mode: zapret's nfqws reshapes the first packets of AndMTProto's own
# TLS connections (TCP 443, its app UID only) so the provider's DPI lets TLS to the
# Cloudflare proxy through. Telegram's own address ranges are left alone: the app's
# direct WebSockets go there. The app sees the status file this writes into its
# files directory and then uses plain TLS instead of its own TLS bypass (the two
# together reshape the same ClientHello twice and break Telegram's connections).
# strategy.conf may list several strategies; the app asks for another one through
# a file in its files directory when TLS doesn't get through on a network.

PKG=io.github.oruviyex18.andmtproto
APP_DIR=/data/data/$PKG
APP_FILES=$APP_DIR/files
CHAIN=AMTP_NFQWS
QNUM=200
# nfqws marks the packets it sends itself with this, so they aren't queued again.
DESYNC_MARK=0x40000000
CONF_DIR=/data/adb/andmtproto
CONF=$CONF_DIR/strategy.conf
RUN_DIR=/dev/andmtproto_nfqws
PIDFILE=$RUN_DIR/nfqws.pid
SERVICE_PID=$RUN_DIR/service.pid
STATUS_NAME=root_module.json
# The app writes the number of the strategy it wants (0 = the first) into this file
# in its files directory; only an index into strategy.conf, never a command.
REQUEST_NAME=root_strategy
INDEX_FILE=$RUN_DIR/index
# Strategies nfqws wouldn't start with this boot, one number per line.
BAD_FILE=$RUN_DIR/bad

# Telegram's address ranges (core.telegram.org/resources/cidr.txt).
TG_V4="91.105.192.0/23 91.108.4.0/22 91.108.8.0/22 91.108.12.0/22 91.108.16.0/22 91.108.20.0/22 91.108.56.0/22 149.154.160.0/20 185.76.151.0/24"
TG_V6="2001:67c:4e8::/48 2001:b28:f23c::/48 2001:b28:f23d::/48 2001:b28:f23f::/48 2a0a:f280::/32"

log() { echo "$(date '+%F %T') $*" >> "$RUN_DIR/log"; }

app_uid() { stat -c %u "$APP_DIR" 2>/dev/null; }

# Android's boot counter (Settings.Global.BOOT_COUNT), -1 if unknown: the app counts the
# status as this boot's by it, which a clock set after the write can't confuse.
boot_count() {
    local n
    n=$(settings get global boot_count 2>/dev/null)
    case "$n" in ''|*[!0-9]*) echo -1 ;; *) echo "$n" ;; esac
}

# The strategies, one per line: the lines of strategy.conf that aren't empty or a
# comment, in order (the user's own file if it has any, else the module's);
# @MODDIR@ stands for the module's folder (the fake ClientHello files).
strategies() {
    local lines
    lines=$(grep -v '^[[:space:]]*#' "$CONF" 2>/dev/null | grep -v '^[[:space:]]*$')
    [ -n "$lines" ] || lines=$(grep -v '^[[:space:]]*#' "$MODDIR/strategy.conf" | grep -v '^[[:space:]]*$')
    # A file saved on Windows: a \r at the end of a line would reach nfqws.
    echo "$lines" | tr -d '\r' | sed "s|@MODDIR@|$MODDIR|g"
}

strategy_count() {
    strategies | grep -c .
}

# The number of the strategy in use (0 = the first), within the list.
strategy_index() {
    local i n
    i=$(cat "$INDEX_FILE" 2>/dev/null)
    n=$(strategy_count)
    case "$i" in ''|*[!0-9]*) i=0 ;; esac
    [ "$i" -lt "$n" ] || i=0
    echo "$i"
}

# The strategy in use.
strategy() {
    strategies | sed -n "$(($(strategy_index) + 1))p"
}

# The strategy number the app asks for, if it is one of the list and nfqws didn't
# fail with it this boot; else nothing.
requested_index() {
    local want
    want=$(head -c 8 "$APP_FILES/$REQUEST_NAME" 2>/dev/null | tr -d '[:space:]')
    case "$want" in ''|*[!0-9]*) return 0 ;; esac
    want=$(echo "$want" | sed 's/^0*//')  # "01" is 1, as the list of set-aside ones has it
    want=${want:-0}
    [ "$want" -lt "$(strategy_count)" ] || return 0
    grep -qx "$want" "$BAD_FILE" 2>/dev/null && return 0
    echo "$want"
}

# The strategies set aside this boot, as "1,2" (digits only).
set_aside() {
    grep -x '[0-9][0-9]*' "$BAD_FILE" 2>/dev/null | sort -un | paste -sd, -
}

# nfqws didn't start with the strategy in use: unless it is the first, set it aside
# for this boot and go back to the first. False if it was the first.
drop_strategy() {
    local i
    i=$(strategy_index)
    [ "$i" -gt 0 ] || return 1
    echo "$i" >> "$BAD_FILE"
    rm -f "$INDEX_FILE"
    log "nfqws didn't start with strategy $((i + 1)); back to the first"
}

# The app asks for another strategy than the one in use.
new_request() {
    local want
    want=$(requested_index)
    [ -n "$want" ] && [ "$want" != "$(strategy_index)" ]
}

# Takes the strategy the app asked for, if it is another one: nfqws restarts with
# it in the service's loop.
take_request() {
    local want
    want=$(requested_index)
    [ -n "$want" ] && [ "$want" != "$(strategy_index)" ] || return 0
    echo "$want" > "$INDEX_FILE"
    stop_nfqws
    log "the app asked for strategy $((want + 1)) of $(strategy_count)"
}

service_running() {
    [ -f "$SERVICE_PID" ] && kill -0 "$(cat "$SERVICE_PID")" 2>/dev/null
}

nfqws_running() {
    [ -f "$PIDFILE" ] && kill -0 "$(cat "$PIDFILE")" 2>/dev/null
}

start_nfqws() {
    # shellcheck disable=SC2046  # the strategy is a list of options
    "$MODDIR/bin/nfqws" --qnum=$QNUM --daemon --pidfile="$PIDFILE" $(strategy) >> "$RUN_DIR/log" 2>&1
}

# Stops nfqws and waits (up to 5 s) until it has gone: one started at once while
# the old one still holds the queue can't bind it and exits.
stop_nfqws() {
    local pid n=0
    pid=$(cat "$PIDFILE" 2>/dev/null)
    if nfqws_running; then
        kill "$pid" 2>/dev/null
        while kill -0 "$pid" 2>/dev/null && [ $n -lt 25 ]; do
            sleep 0.2
            n=$((n + 1))
        done
        kill -0 "$pid" 2>/dev/null && kill -9 "$pid" 2>/dev/null
    fi
    rm -f "$PIDFILE"
}

# add_rules <iptables|ip6tables> <uid> <ranges>; fails if any rule can't be added.
add_rules() {
    local ipt=$1 uid=$2 range
    $ipt -t mangle -N $CHAIN 2>/dev/null
    $ipt -t mangle -F $CHAIN || return 1
    for range in $3; do
        $ipt -t mangle -A $CHAIN -d "$range" -j RETURN || return 1
    done
    $ipt -t mangle -A $CHAIN -p tcp --dport 443 -m owner --uid-owner "$uid" \
        -m connbytes --connbytes-dir=original --connbytes-mode=packets --connbytes 1:6 \
        -m mark ! --mark $DESYNC_MARK/$DESYNC_MARK -j NFQUEUE --queue-num $QNUM --queue-bypass || return 1
    $ipt -t mangle -C OUTPUT -j $CHAIN 2>/dev/null || $ipt -t mangle -I OUTPUT -j $CHAIN
}

del_rules() {
    local ipt
    for ipt in iptables ip6tables; do
        while $ipt -t mangle -D OUTPUT -j $CHAIN 2>/dev/null; do :; done
        $ipt -t mangle -F $CHAIN 2>/dev/null
        $ipt -t mangle -X $CHAIN 2>/dev/null
    done
}

# The rules for this UID are in place and hooked into OUTPUT: IPv4 always, IPv6 when
# they could be set (the UID changes only when the app is reinstalled).
rules_for() {
    local ipt families=iptables
    [ -f "$RUN_DIR/v6" ] && families="iptables ip6tables"
    for ipt in $families; do
        $ipt -t mangle -S $CHAIN 2>/dev/null | grep -q -- "--uid-owner $1 " || return 1
        $ipt -t mangle -C OUTPUT -j $CHAIN 2>/dev/null || return 1
    done
}

# write_status <state> <uid>: a small JSON file in the app's own files directory,
# owned by the app and labelled like the directory, so the app can read it. Root
# builds it in its own RUN_DIR; the app's user puts it in place, so a link the app
# left in its directory leads only where the app could write anyway.
write_status() {
    local dir="$APP_FILES" built="$RUN_DIR/status" label
    [ -d "$dir" ] || return 0
    printf '{"module":"andmtproto-nfqws","version":"%s","state":"%s","strategy":"%s","index":%s,"count":%s,"bad":[%s],"updated":%s,"boot":%s}\n' \
        "$(grep '^version=' "$MODDIR/module.prop" | cut -d= -f2)" "$1" \
        "$(strategy | sed 's/\\/\\\\/g; s/"/\\"/g; s|'"$MODDIR"'|@MODDIR@|g')" "$(strategy_index)" \
        "$(strategy_count)" "$(set_aside)" "$(date +%s)" "${BOOT_COUNT:-$(boot_count)}" > "$built" || return 0
    label=$(ls -Zd "$dir" | awk '{print $1}')
    setuidgid "$2" sh -c 'tmp="$1/.$2.tmp"; rm -f "$tmp"; cat > "$tmp" && chmod 600 "$tmp" &&
        { chcon "$3" "$tmp" 2>/dev/null; mv -f "$tmp" "$1/$2"; }' \
        status "$dir" "$STATUS_NAME" "$label" < "$built"
}

remove_status() {
    rm -f "$APP_FILES/$STATUS_NAME" "$APP_FILES/.$STATUS_NAME.tmp"
}

stop_all() {
    del_rules
    stop_nfqws
    remove_status
}
