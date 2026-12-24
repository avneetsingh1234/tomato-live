#!/usr/bin/env bash
# For a dedicated, fresh Ubuntu 24.04 LTS host. Run interactively after copying the JAR.
set -euo pipefail
[[ $EUID == 0 ]] || { echo 'Run with sudo.' >&2; exit 1; }
host=${1:-}
jar=${2:-tomato-1.0.jar}
[[ $host =~ ^[a-z0-9]([a-z0-9-]*[a-z0-9])?(\.[a-z0-9]([a-z0-9-]*[a-z0-9])?)+$ && ${#host} -le 253 ]] || { echo 'Pass a DNS hostname only.' >&2; exit 1; }
[[ -s "$jar" ]] || { echo 'Missing application JAR.' >&2; exit 1; }
if [[ -e /etc/caddy/Caddyfile && ! -e /etc/tomato/managed ]]; then
 echo 'Existing Caddy setup detected. Use a dedicated host.' >&2; exit 1
fi
install -d -m 700 /etc/tomato
if [[ ! -s /etc/tomato/env ]]; then
 read -rsp 'Paste competition webhook secret (hidden): ' webhook
 echo
 [[ $webhook =~ ^[A-Za-z0-9_-]{16,}$ ]] || { echo 'Invalid test secret format.' >&2; exit 1; }
 (
 umask 077
 jwt=$(openssl rand -hex 32)
 printf 'JWT_SECRET=%s\nWEBHOOK_SECRET=%s\n' "$jwt" "$webhook" >/etc/tomato/env.tmp
 mv /etc/tomato/env.tmp /etc/tomato/env
 )
 unset webhook
fi
touch /etc/tomato/managed
export DEBIAN_FRONTEND=noninteractive
apt-get update
apt-get install -y openjdk-21-jre-headless caddy curl
id tomato >/dev/null 2>&1 || useradd --system --home-dir /var/lib/tomato --shell /usr/sbin/nologin tomato
install -d -m 755 /opt/tomato
install -m 644 "$jar" /opt/tomato/app.new
mv /opt/tomato/app.new /opt/tomato/app.jar
cat >/etc/systemd/system/tomato.service <<'UNIT'
[Unit]
Description=Tomato Live evaluation API
After=network.target
[Service]
User=tomato
StateDirectory=tomato
StateDirectoryMode=0700
WorkingDirectory=/var/lib/tomato
EnvironmentFile=/etc/tomato/env
Environment=DB=/var/lib/tomato/tomato.db
Environment=ENABLE_EVAL=true
Environment=SERVER_ADDRESS=127.0.0.1
Environment=SERVER_FORWARD_HEADERS_STRATEGY=framework
Environment=PORT=8080
ExecStart=/usr/bin/java -Xms128m -Xmx768m -jar /opt/tomato/app.jar
Restart=on-failure
RestartSec=5
PrivateTmp=true
NoNewPrivileges=true
ProtectHome=true
ProtectSystem=strict
UMask=0077
[Install]
WantedBy=multi-user.target
UNIT
systemctl daemon-reload
systemctl enable tomato
systemctl restart tomato
curl -fsS --max-time 5 --retry 40 --retry-delay 2 --retry-connrefused http://127.0.0.1:8080/v3/api-docs >/dev/null
cat >/etc/caddy/Caddyfile <<CADDY
$host {
  redir / /docs 302
  reverse_proxy 127.0.0.1:8080 {
    header_up -Forwarded
    header_up -X-Forwarded-Prefix
    header_up -X-Forwarded-Port
    header_up X-Forwarded-For {remote_host}
    flush_interval -1
  }
}
CADDY
caddy validate --config /etc/caddy/Caddyfile
systemctl enable --now caddy
systemctl reload caddy
curl -fsSL --retry 15 --retry-all-errors --retry-delay 4 --max-time 10 "https://$host/docs" >/dev/null
echo "Verified https://$host/docs"
