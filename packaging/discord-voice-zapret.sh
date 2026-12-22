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
    local pid
    pid="$(cat "$PIDFILE")"
    if [[ "$pid" =~ ^[1-9][0-9]*$ ]] && [ -n "$NFQWS_BIN" ] && [ "/proc/$pid/exe" -ef "$NFQWS_BIN" ]; then
      kill "$pid" 2>/dev/null || true
    fi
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

  # Relay handles all TCP traffic itself. Do not read credentials or change its TLS handshake.
  "$NFQWS_BIN" --qnum=$QUEUE --dpi-desync=fake --dpi-desync-repeats=6 --dpi-desync-any-protocol=1 --dpi-desync-cutoff=d4 --daemon --pidfile="$PIDFILE"
  echo "Discord Voice UDP bypass started ($NFQWS_BIN on NFQUEUE $QUEUE)."
}

case "${1:-start}" in
  start) start_bypass ;;
  stop) stop_bypass ;;
  *) echo "Usage: sudo $0 {start|stop}" >&2; exit 2 ;;
esac
