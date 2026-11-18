#!/usr/bin/env bash
# Asserts the join of a trusted node end to end: the invite, the one command on the machine, the
# accept step, the WireGuard links to the nodes and the tunnel to the homelab through a node.
# The machine (node-guard) has no port that anything reaches, and it is not in `nodes:`.
#
#   ./verify-trusted.sh          joins the machine if it is not joined yet, then checks
#   ./verify-trusted.sh reset    removes the trusted node from the machine and from the homelab
set -euo pipefail
cd "$(dirname "$0")"
API=http://127.0.0.1:18088/api
AUTH="Authorization: Bearer $(cat work/data/dashboard-token)"
api() { curl -sS -H "$AUTH" "$@"; }
guard() { docker compose exec -T -u deploy -e CURL_CA_BUNDLE=/certs/trust.pem node-guard "$@"; }
field() { python3 -c "import json,sys; d=json.load(sys.stdin); n=[x for x in d if x['id']=='guard']; print((n[0].get('$1') if n else '') or '')"; }
fail() { echo "FAIL: $*"; exit 1; }
state() { api "$API/trusted" | field state; }
DIR=/home/deploy/homegap-trusted

if [ "${1:-}" = reset ]; then
  guard sh -c "[ ! -x $DIR/remove.sh ] || $DIR/remove.sh" || true
  api -X DELETE "$API/trusted/guard"; echo
  exit 0
fi

if [ "$(state)" != joined ]; then
  echo "--- the owner makes an invite (expect one curl command at the join name)"
  INVITE=$(api -X POST "$API/trusted/guard/invite")
  COMMAND=$(printf '%s' "$INVITE" | python3 -c "import json,sys; print(json.load(sys.stdin)['command'])")
  echo "$COMMAND" | sed 's|/[A-Za-z0-9]\{40\}/|/<token>/|'
  case "$COMMAND" in "curl -fsSL https://vpn-join.test.example.net/"*"/install.sh | sh") ;; *) fail "the command has another form" ;; esac
  printf '%s' "$INVITE" | grep -q "No node can read it" || fail "the join is not private behind a passthrough front door"
  URL=$(printf '%s' "$COMMAND" | sed 's/^curl -fsSL \(.*\)\/install.sh | sh$/\1/')

  echo "--- a wrong token gives no file (expect 404)"
  guard curl -sS -o /dev/null -w '%{http_code}\n' "https://vpn-join.test.example.net/wrong/install.sh" | grep -qx 404 || fail "a wrong token got an answer"

  echo "--- the machine runs the one command (no systemd here, so the update is manual)"
  # The harness has a private CA and no public DNS: the agent container gets both from an override.
  guard sh -c "mkdir -p $DIR && cat > $DIR/compose.override.yml" <<'OVERRIDE'
services:
  homegap-agent:
    environment: { SSL_CERT_FILE: /harness/trust.pem }
    volumes: ["/certs:/harness:ro"]
OVERRIDE
  OUTPUT=$(guard sh -c "$COMMAND")
  echo "$OUTPUT" | tail -8
  CODE=$(echo "$OUTPUT" | sed -n 's/^    \([a-z]* [a-z]* [a-z]* [a-z]* [a-z]* [a-z]*\)$/\1/p')
  [ -n "$CODE" ] || fail "the script printed no check code"

  echo "--- the token ends with the join request (expect 404 for each file)"
  for file in install.sh compose.yml update.sh; do
    guard curl -sS -o /dev/null -w '%{http_code}\n' "$URL/$file" | grep -qx 404 || fail "$file is still there after the join request"
  done

  echo "--- the dashboard shows the machine with the same check code (expect asked, '$CODE')"
  until [ "$(state)" = asked ]; do sleep 2; done
  SHOWN=$(api "$API/trusted" | python3 -c "import json,sys; print([x for x in json.load(sys.stdin) if x['id']=='guard'][0]['request']['checkCode'])")
  [ "$SHOWN" = "$CODE" ] || fail "the dashboard shows '$SHOWN'"

  echo "--- nothing reaches the machine before the owner accepts (expect no mesh interface)"
  guard docker exec homegap-trusted-agent ip link show hg-mesh >/dev/null 2>&1 && fail "the machine has a mesh interface before the accept"

  echo "--- the owner accepts"
  api -X POST "$API/trusted/guard/accept"; echo
fi

echo "--- the trusted node answers the homelab through the tunnel (expect reachable, a carrier and two links)"
until api "$API/trusted" | field reachable | grep -qx True; do sleep 3; done
api "$API/trusted" | python3 -c "
import json,sys
n=[x for x in json.load(sys.stdin) if x['id']=='guard'][0]
print(n['state'], n['meshAddress'], 'via', n['via'], 'links', sorted(l['node'] for l in n['links'] if l.get('lastHandshakeAt')))
assert n['via'] in ('na1','as1') and len([l for l in n['links'] if l.get('lastHandshakeAt')]) == 2
"

echo "--- the machine publishes no port and has no ticket left"
guard sh -c "docker ps --format '{{.Names}} {{.Ports}}'"
# A published port has an arrow to the port of the container.
guard sh -c "docker ps --format '{{.Ports}}' | grep -q -- '->' && exit 1 || true" || fail "a container of the stack publishes a port"
guard sh -c "[ ! -e $DIR/state/join.json ]" || fail "the ticket of the join is still on the machine"

echo "--- a node carries the tunnel and cannot read it (expect a DNAT rule for the tunnel port, and WireGuard inside)"
VIA=$(api "$API/trusted" | field via)
docker compose exec -T "node-$VIA" iptables -t nat -S HG-RAW | grep -- '--dport 51822' || fail "the node has no rule for the tunnel"
# After a start of the mesh namespace, the homelab learns the node from the first packet of the trusted node.
until ENDPOINT=$(docker compose exec -T mesh-agent wg show hg-trust endpoints); grep '10\.77\.0\.1[0-9]:51822' <<<"$ENDPOINT" >/dev/null; do sleep 3; done
docker compose exec -T mesh-agent wg show hg-trust | { grep -E 'endpoint|latest handshake|allowed ips' || true; }

echo "--- the namespace of the machine takes only the state of the homelab"
guard docker exec homegap-trusted-agent iptables -S HG-IN
guard docker exec homegap-trusted-agent iptables -S HG-IN | grep -q -- '-j DROP' || fail "the firewall of the machine has no drop rule"

echo "--- the homelab orders a certificate with the request of the trusted node (expect issued and installed)"
until api "$API/trusted" | python3 -c "import json,sys; c=[x for x in json.load(sys.stdin) if x['id']=='guard'][0].get('certificate') or {}; sys.exit(0 if c.get('installed') else 1)"; do sleep 5; done
api "$API/trusted" | python3 -c "import json,sys; c=[x for x in json.load(sys.stdin) if x['id']=='guard'][0]['certificate']; print(c['state'], c['names'])"
[ ! -e work/data/acme/trusted-guard.key ] || fail "the homelab holds the key of the trusted node"
guard sh -c "[ ! -r $DIR/traefik/certs/trusted.key ]" || fail "the user of the machine can read the key"

v() { docker compose exec -T viewer "$@"; }
# The sign-in through the node at $1: the issuer of its certificate, the status and the answer.
signin() { v sh -c "curl -sS -v --max-time 8 --cacert /certs/trust.pem --resolve signin.test.example.net:443:$1 https://signin.test.example.net/api/v1/ 2>&1" || true; }
signin_from() { local answer; until answer=$(signin "$1"); grep -q "issuer: CN=$2" <<<"$answer" && grep -q '< HTTP/2 200' <<<"$answer" && grep -q healthy <<<"$answer"; do sleep 4; done; }

echo "--- the trusted node takes the sign-in from the nodes (expect trusted True)"
until api "$API/status" | python3 -c "import json,sys; m=json.load(sys.stdin).get('signInMode') or {}; sys.exit(0 if m.get('standIn')=='trusted' and m.get('passthrough') else 1)"; do sleep 5; done
api "$API/status" | python3 -c "import json,sys; m=json.load(sys.stdin)['signInMode']; print(m['standIn'], m['passthrough'])"
echo "--- the nodes pass the name of the sign-in through: the Traefik of the homelab ends TLS (expect its test CA on each node)"
for ip in 172.30.0.10 172.30.0.11; do signin_from "$ip" "HomeGAP E2E CA"; done
for id in na1 as1; do
  ON=$(docker compose exec -T "node-$id" cat /opt/homegap/config/traefik/certs/homegap.crt | openssl x509 -noout -ext subjectAltName | grep -c signin || true)
  [ "$ON" = 0 ] || echo "note: the certificate of $id still has the name of the sign-in (the new order runs)"
done
echo "the homelab ends TLS for the sign-in on both nodes"

get() { v sh -c "curl -sS -v --cacert /certs/trust.pem --resolve $1:443:$2 https://$1/ 2>&1"; }
# With pipefail, `grep -q` ends the command before it and the pipe fails: these read the full text.
# The newest line only: an older line of the same kind is from an outage before this one.
watch_says() { until docker compose exec -T "node-$1" docker logs --tail 1 homegap-maintenance 2>&1 | grep "$2" >/dev/null; do sleep 3; done; }
echo "--- the homelab goes away: a passthrough name shows the page with a valid certificate, and the node ends no TLS for it"
docker compose stop mesh-agent homegap-mesh homegap-sign-in >/dev/null 2>&1
for node in na1:172.30.0.10 as1:172.30.0.11; do
  id=${node%%:*}; ip=${node#*:}
  watch_says "$id" "the trusted node shows the page"
  for name in test.example.net media.test.example.net git.test.example.net; do
    # The Traefik of the node needs a moment to load the route that the watch wrote.
    TRIES=0
    until ANSWER=$(get "$name" "$ip" || true); grep -q '< HTTP/2 503' <<<"$ANSWER" || [ "$TRIES" -ge 10 ]; do sleep 2; TRIES=$((TRIES + 1)); done
    grep -q '< HTTP/2 503' <<<"$ANSWER" || fail "$name through $id is not a 503"
    grep -q 'issuer: CN=Pebble' <<<"$ANSWER" || fail "$name through $id has no certificate of the ACME server"
    grep -q 'Served by guard' <<<"$ANSWER" || fail "$name through $id is not the page of the trusted node"
  done
  echo "$id: 503 with the certificate of the trusted node for the root, a wildcard name and the git service"
  OTHERS=$(docker compose exec -T "node-$id" ls /opt/homegap/config/traefik/certs | grep -v '^homegap\.' || true)
  [ -z "$OTHERS" ] || fail "$id holds another certificate: $OTHERS"
done
echo "--- the trusted node signs devices in (expect its certificate and a healthy sign-in through each node)"
for ip in 172.30.0.10 172.30.0.11; do signin_from "$ip" "Pebble"; done
echo "the trusted node answers the sign-in through both nodes"
echo "--- the status page comes from the trusted node and says that the homelab is away (expect 503 through each node)"
status_page() { v sh -c "curl -sS -w '\n%{http_code}' --cacert /certs/trust.pem --resolve status.test.example.net:443:$1 https://status.test.example.net/" || true; }
for ip in 172.30.0.10 172.30.0.11; do
  # A node sees the outage before the trusted node does: the page says "away" after 40 seconds with no word of the homelab.
  TRIES=0
  until PAGE=$(status_page "$ip"); grep -q 'test.example.net does not answer' <<<"$PAGE" || [ "$TRIES" -ge 30 ]; do sleep 3; TRIES=$((TRIES + 1)); done
  grep -q 'test.example.net does not answer' <<<"$PAGE" || fail "the status page through $ip does not say that the homelab is away"
  grep -q 'Served by guard' <<<"$PAGE" || fail "the status page through $ip is not from the trusted node"
  [ "$(tail -1 <<<"$PAGE")" = 503 ] || fail "the status page through $ip has the status $(tail -1 <<<"$PAGE")"
done
echo "the trusted node serves the status page through both nodes"
echo "--- a name that the node terminates keeps the page of the node (expect 503)"
v sh -c "curl -sS -o /dev/null -w '%{http_code}\n' --cacert /certs/trust.pem --resolve wiki.test.example.net:443:172.30.0.10 https://wiki.test.example.net/"

echo "--- the trusted node goes away too: the node closes the connection, as with no trusted node"
guard sh -c "cd $DIR && docker compose stop >/dev/null 2>&1"
watch_says na1 "passthrough names are closed"
CLOSED=$(get test.example.net 172.30.0.10 || true)
grep -q '< HTTP' <<<"$CLOSED" && fail "the node answered with neither the homelab nor the trusted node"
echo "closed"

echo "--- both come back (expect 200 from the homelab)"
guard sh -c "cd $DIR && docker compose start >/dev/null 2>&1"
docker compose start homegap-mesh mesh-agent homegap-sign-in >/dev/null 2>&1
watch_says na1 "reachable again"
watch_says as1 "reachable again"
BACK=$(get test.example.net 172.30.0.10)
grep '< HTTP/' <<<"$BACK" | tr -d '\r'
grep -q '< HTTP/2 200' <<<"$BACK" || fail "the homelab does not answer after it came back"
signin_from 172.30.0.10 "HomeGAP E2E CA"
echo "the homelab has the sign-in again"
until api "$API/trusted" | field reachable | grep -qx True; do sleep 3; done
VIA=$(api "$API/trusted" | field via)

echo "--- the trusted node opens each public name through each node, as a visitor does (expect each check ok)"
until api "$API/trusted" | python3 -c "
import json,sys,time
n=[x for x in json.load(sys.stdin) if x['id']=='guard'][0]
fresh = n.get('checkedAt') and time.time()*1000 - n['checkedAt'] < 90000
sys.exit(0 if fresh and n['checks'] and all(c['ok'] for c in n['checks']) else 1)"; do sleep 5; done
api "$API/trusted" | python3 -c "
import json,sys
c=[x for x in json.load(sys.stdin) if x['id']=='guard'][0]['checks']
print(len(c), 'checks, all ok:', sorted({x['name'] for x in c})[:4], '... through', sorted({x['node'] for x in c}))"

echo "--- the carrier goes away: the tunnel moves to the other node (expect another carrier, then reachable)"
OTHER=$([ "$VIA" = na1 ] && echo as1 || echo na1)
# A pause does not stop a node here: WireGuard and the forward rules of the node are in the kernel.
docker compose exec -T "node-$VIA" ip link set hg-mesh down
until [ "$(api "$API/trusted" | field via)" = "$OTHER" ] && api "$API/trusted" | field reachable | grep -qx True; do sleep 5; done
echo "the tunnel goes through $(api "$API/trusted" | field via)"
docker compose exec -T mesh-agent wg show hg-trust endpoints
docker compose exec -T "node-$VIA" ip link set hg-mesh up
echo "OK: the trusted node"
