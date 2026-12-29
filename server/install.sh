#!/usr/bin/env bash
# Installs the AquaTank relay on a Debian/Ubuntu VM and prints the pairing code for the app.
#
#   sudo bash install.sh                          free address made from the VM's IP (needs ports 80 and 443 open)
#   sudo bash install.sh tank.example.com         your own address, already pointing at this VM
#   sudo bash install.sh --tunnel tank.example.com   behind a Cloudflare Tunnel you already run (no open ports)
#   sudo bash install.sh --code                   show the pairing code again
#   sudo bash install.sh --new-key [address]      new key: every phone and both ESP32s must be paired again
#   sudo bash install.sh --remove                 take everything off again
#
# Running it again updates the relay and keeps the key. Other sites on the VM are left alone.
set -euo pipefail

PORT=8787
ETC=/etc/aquatank
OPT=/opt/aquatank
SITE=/etc/caddy/aquatank.caddy
HERE=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)

die() { echo "ERROR: $*" >&2; exit 1; }
say() { echo "==> $*"; }

[ "$(id -u)" = 0 ] || die "run it with sudo"

show_code() {
  [ -s "$ETC/house.key" ] && [ -s "$ETC/address" ] || die "not installed yet"
  echo
  echo "Pairing code (paste it in the app: Settings > Connection > Internet access):"
  echo
  echo "    https://$(cat "$ETC/address")/#$(cat "$ETC/house.key")"
  echo
  echo "It is the key to your pump. Don't post it anywhere."
}

ADDRESS="" TUNNEL=no NEWKEY=no
while [ $# -gt 0 ]; do
  case "$1" in
    --code) show_code; exit 0 ;;
    --new-key) NEWKEY=yes ;;
    --tunnel) TUNNEL=yes ;;
    --remove)
      systemctl disable --now aquatank-relay 2>/dev/null || true
      rm -f /etc/systemd/system/aquatank-relay.service "$SITE"
      if [ -f /etc/caddy/Caddyfile ]; then
        sed -i "\#^import $SITE\$#d" /etc/caddy/Caddyfile
        systemctl reload caddy 2>/dev/null || true
      fi
      rm -rf "$OPT" "$ETC" /var/lib/aquatank /var/lib/private/aquatank
      systemctl daemon-reload
      say "Removed. Caddy itself is still installed."; exit 0 ;;
    -*) die "unknown option $1" ;;
    *) ADDRESS=$1 ;;
  esac
  shift
done

command -v systemctl >/dev/null || die "this needs systemd (Debian or Ubuntu)"
command -v python3 >/dev/null || { apt-get update -q; apt-get install -yq python3; }
command -v curl >/dev/null || { apt-get update -q; apt-get install -yq curl; }
python3 -c 'import sys; sys.exit(sys.version_info < (3, 8))' || die "Python 3.8 or newer is needed"

ADDRESS=${ADDRESS#https://}; ADDRESS=${ADDRESS%%/*}
# keep the address (and the way in) of an earlier install unless a new one is given
if [ -z "$ADDRESS" ] && [ -s "$ETC/address" ]; then
  ADDRESS=$(cat "$ETC/address")
  if [ -f "$ETC/tunnel" ]; then TUNNEL=yes; fi
fi
if [ -z "$ADDRESS" ]; then
  [ "$TUNNEL" = no ] || die "--tunnel needs the address, e.g. --tunnel tank.example.com"
  IP=$(curl -4fsS --max-time 10 https://api.ipify.org) || die "could not find this VM's public IP; give an address instead"
  [[ $IP =~ ^[0-9]+(\.[0-9]+){3}$ ]] || die "unexpected IP address: $IP"
  ADDRESS=aquatank.${IP//./-}.sslip.io
fi
[[ $ADDRESS =~ ^[A-Za-z0-9]([A-Za-z0-9.-]*[A-Za-z0-9])?$ && $ADDRESS == *.* ]] || die "that doesn't look like an address: $ADDRESS"

# ---------------------------------------------------------------- the relay
say "Installing the relay"
install -d -m 755 "$OPT"
install -d -m 700 "$ETC"
install -m 644 "$HERE/aquatank_relay.py" "$OPT/aquatank_relay.py"
install -m 644 "$HERE/aquatank-relay.service" /etc/systemd/system/aquatank-relay.service
if [ ! -s "$ETC/house.key" ] || [ "$NEWKEY" = yes ]; then
  (umask 077; python3 -c 'import secrets; print(secrets.token_urlsafe(32))' > "$ETC/house.key")
fi
echo "$ADDRESS" > "$ETC/address"
if [ "$TUNNEL" = yes ]; then touch "$ETC/tunnel"; else rm -f "$ETC/tunnel"; fi
systemctl daemon-reload
systemctl enable -q aquatank-relay
systemctl restart aquatank-relay
ok=no
for _ in $(seq 20); do
  if [[ $(curl -fsS --max-time 2 "http://127.0.0.1:$PORT/healthz" 2>/dev/null) == *aquatank-relay* ]]; then ok=yes; break; fi
  sleep 0.5
done
[ "$ok" = yes ] || die "the relay did not start; see: journalctl -u aquatank-relay -n 30"

# ---------------------------------------------------------------- the way in from the internet
if [ "$TUNNEL" = yes ]; then
  echo
  echo "Now add one public hostname to your Cloudflare Tunnel:"
  echo "    hostname   $ADDRESS"
  echo "    service    http://localhost:$PORT"
  echo "(dashboard: Zero Trust > Networks > Tunnels > your tunnel > Public hostname;"
  echo " or an ingress rule in cloudflared's config.yml above the last one, then restart cloudflared)"
  show_code
  exit 0
fi

if ! command -v caddy >/dev/null; then
  if [ -n "$(ss -Hltn '( sport = :80 or sport = :443 )')" ]; then
    echo "The relay runs on 127.0.0.1:$PORT, but another web server already uses port 80 or 443,"
    echo "so nothing was changed there. Forward https://$ADDRESS to http://127.0.0.1:$PORT in that server"
    echo "(allow answers to take 60 s), or run this again with --tunnel $ADDRESS."
    show_code
    exit 0
  fi
  say "Installing Caddy (web server with automatic HTTPS)"
  apt-get update -q
  apt-get install -yq caddy || die "could not install Caddy with apt; see https://caddyserver.com/docs/install"
  # a fresh install shows a sample page on port 80: replace just that
  cp -n /etc/caddy/Caddyfile /etc/caddy/Caddyfile.sample 2>/dev/null || true
  : > /etc/caddy/Caddyfile
fi
# Let's Encrypt only: the ESP32s know its root certificate
cat > "$SITE" <<CADDY
$ADDRESS {
	tls {
		issuer acme {
			dir https://acme-v02.api.letsencrypt.org/directory
		}
	}
	reverse_proxy 127.0.0.1:$PORT {
		transport http {
			response_header_timeout 60s
		}
	}
}
CADDY
grep -qxF "import $SITE" /etc/caddy/Caddyfile || printf '\nimport %s\n' "$SITE" >> /etc/caddy/Caddyfile
if ! caddy validate --config /etc/caddy/Caddyfile --adapter caddyfile >/tmp/aquatank-caddy.log 2>&1; then
  sed -i "\#^import $SITE\$#d" /etc/caddy/Caddyfile
  die "Caddy did not accept the settings, so they were taken out again; see /tmp/aquatank-caddy.log"
fi
systemctl enable -q --now caddy
systemctl reload caddy || systemctl restart caddy

say "Waiting for the certificate of $ADDRESS (up to 90 s)"
ok=no
for _ in $(seq 30); do
  if [[ $(curl -fsS --max-time 5 "https://$ADDRESS/healthz" 2>/dev/null) == *aquatank-relay* ]]; then ok=yes; break; fi
  sleep 3
done
if [ "$ok" = yes ]; then
  say "https://$ADDRESS works"
else
  echo
  echo "NOT REACHABLE YET: https://$ADDRESS"
  echo "Usually ports 80 and 443 are still closed. On Google Cloud: VM instance > Edit > Firewall >"
  echo "tick 'Allow HTTP traffic' and 'Allow HTTPS traffic' > Save. Then run this script again."
  echo "Otherwise see: journalctl -u caddy -n 30"
fi
show_code
