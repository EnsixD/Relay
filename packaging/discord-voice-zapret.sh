#!/usr/bin/env bash
# Optional Discord Voice UDP DPI bypass for Arch Linux (zero TUN/VPN).
# Requires: nfqws (from zapret AUR package) and nftables.
# Usage: sudo ./discord-voice-zapret.sh start | stop
set -euo pipefail

QUEUE=200
TABLE="inet relay_discord_voice"
NFQWS_BIN="$(command -v nfqws || command -v nfqws2 || true)"
PIDFILE="/run/relay-discord-voice.pid"

stop_bypass() {
  if [ -f "$PIDFILE" ]; then
    kill "$(cat "$PIDFILE")" 2>/dev/null || true
    rm -f "$PIDFILE"
  fi
  nft delete table $TABLE 2>/dev/null || true
  echo "Discord Voice UDP bypass stopped."
}

start_bypass() {
  if [ -z "$NFQWS_BIN" ]; then
    echo "nfqws not found. Install on Arch Linux: yay -S zapret-nfqws-git (or zapret)" >&2
    exit 1
  fi
  stop_bypass >/dev/null 2>&1 || true

  nft add table $TABLE
  nft add chain $TABLE postrouting '{ type filter hook postrouting priority mangle; policy accept; }'
  nft add rule $TABLE postrouting meta mark and 0x40000000 == 0 udp dport '{ 19294-19344, 50000-65535 }' ct original packets 1-6 queue num $QUEUE bypass

  RELAY_IP="${RELAY_IP:-}"
  RELAY_PORT="${RELAY_PORT:-}"
  if { [ -z "$RELAY_PORT" ] || [ -z "$RELAY_IP" ]; } && [ -n "${SUDO_USER:-}" ]; then
    USER_HOME="$(getent passwd "$SUDO_USER" | cut -d: -f6 || true)"
    if [ -f "$USER_HOME/.config/relay-ai/proxy.json" ]; then
      read -r CFG_IP CFG_PORT < <(python3 -c "import json,sys; p=json.load(open(sys.argv[1])).get('proxy',{}); print(p.get('server',''), p.get('server_port',''))" "$USER_HOME/.config/relay-ai/proxy.json" 2>/dev/null || true)
      [ -z "$RELAY_IP" ] && RELAY_IP="${CFG_IP:-}"
      [ -z "$RELAY_PORT" ] && RELAY_PORT="${CFG_PORT:-}"
    fi
  fi
  IP_MATCH=""
  if [[ "$RELAY_IP" =~ ^[0-9]+(\.[0-9]+){3}$ ]]; then
    IP_MATCH="ip daddr $RELAY_IP"
  elif [[ "$RELAY_IP" == *:* ]] && [[ "$RELAY_IP" =~ ^[0-9a-fA-F:]+$ ]]; then
    IP_MATCH="ip6 daddr $RELAY_IP"
  fi
  # Never intercept global port 443 unless strictly scoped to the Relay VPS IP.
  if [[ "$RELAY_PORT" =~ ^[0-9]+$ ]] && [ "$RELAY_PORT" -ge 1 ] && [ "$RELAY_PORT" -le 65535 ] && { [ "$RELAY_PORT" -ne 443 ] || [ -n "$IP_MATCH" ]; }; then
    nft add rule $TABLE postrouting meta mark and 0x40000000 == 0 $IP_MATCH tcp dport "$RELAY_PORT" ct original packets 1-6 queue num $QUEUE bypass
    "$NFQWS_BIN" --qnum=$QUEUE \
      --filter-udp=19294-19344,50000-65535 --dpi-desync=fake --dpi-desync-repeats=6 --dpi-desync-any-protocol=1 --dpi-desync-cutoff=d4 \
      --new \
      --filter-tcp="$RELAY_PORT" --dpi-desync=multisplit --dpi-desync-split-pos=1,midsld \
      --daemon --pidfile="$PIDFILE"
    echo "Discord Voice + Relay upstream TCP (${RELAY_IP:-*}:$RELAY_PORT) DPI bypass started ($NFQWS_BIN on NFQUEUE $QUEUE)."
  else
    "$NFQWS_BIN" --qnum=$QUEUE --dpi-desync=fake --dpi-desync-repeats=6 --dpi-desync-any-protocol=1 --dpi-desync-cutoff=d4 --daemon --pidfile="$PIDFILE"
    echo "Discord Voice UDP bypass started ($NFQWS_BIN on NFQUEUE $QUEUE)."
  fi
}

case "${1:-start}" in
  start) start_bypass ;;
  stop) stop_bypass ;;
  *) echo "Usage: sudo $0 {start|stop}" >&2; exit 2 ;;
esac
