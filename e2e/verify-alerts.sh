#!/usr/bin/env bash
# Asserts the alerts end to end: a test message on each channel, a message when a service fails
# and when it works again, and the message of the trusted node while the homelab is away. The
# harness has a stand-in for a webhook service and for a mail server (alert-sink).
# The last part needs a trusted node that joined (./verify-trusted.sh).
set -euo pipefail
cd "$(dirname "$0")"
API=http://127.0.0.1:18088/api
AUTH="Authorization: Bearer $(cat work/data/dashboard-token)"
api() { curl -sS -H "$AUTH" "$@"; }
v() { docker compose exec -T viewer "$@"; }
fail() { echo "FAIL: $*"; exit 1; }
# The titles of the messages that the webhook got, one in a line: "<status> <sender> <title>".
hooks() { v curl -sS http://alert-sink:8080/messages | python3 -c "
import json,sys
for m in json.load(sys.stdin):
    b=m['body']
    for a in (b.get('alerts') or [b]):
        print(a['status'], a['sender'], a['title'])"; }
mails() { v curl -sS http://alert-sink:8080/mails | python3 -c "
import json,sys
for m in json.load(sys.stdin): print(m['headers'].get('Subject'))"; }
# Waits until the webhook has a line with the text $1.
hook_has() { local lines; until lines=$(hooks); grep -F "$1" <<<"$lines" >/dev/null; do sleep 3; done; }
mail_has() { local lines; until lines=$(mails); grep -F "$1" <<<"$lines" >/dev/null; do sleep 3; done; }

v curl -sS -X DELETE http://alert-sink:8080/messages >/dev/null
STARTED=$(python3 -c "import time; print(int(time.time()*1000))")

echo "--- a test message goes to each channel (expect sink and mail, both ok)"
api -X POST "$API/alerts/test" | python3 -c "
import json,sys
r=json.load(sys.stdin)
print([(x['channel'], x['ok'], x.get('error')) for x in r])
assert len(r) == 2 and all(x['ok'] for x in r)"
hook_has "firing homelab Test message of HomeGAP"
mail_has "[HomeGAP] Test message of HomeGAP"
echo "--- the API shows the channels by their host only (expect no path of the address)"
# An entry of the history from before this run can be from an older build: the check takes the new ones.
api "$API/alerts" | python3 -c "
import json,sys
d=json.load(sys.stdin)
print([(c['name'], c['type'], c['target'], c['lastOk']) for c in d['channels']])
new=[h for h in d['history'] if h['at'] >= int(sys.argv[1])]
assert '/hook' not in json.dumps(d['channels']) + json.dumps(new), 'the API shows the path of the webhook address'" "$STARTED" || fail "the API shows the path of the webhook address"

echo "--- a service fails: one message after the hold, and one when it works again"
v curl -sS -X DELETE http://alert-sink:8080/messages >/dev/null
docker compose stop wiki >/dev/null 2>&1
hook_has "firing homelab"
hooks
docker compose start wiki >/dev/null 2>&1
hook_has "resolved homelab"
mail_has "[HomeGAP] Resolved:"
hooks | { grep "^resolved homelab" || true; }
FIRED=$(hooks | grep -c "^firing homelab" || true)
RESOLVED=$(hooks | grep -c "^resolved homelab" || true)
[ "$FIRED" = "$RESOLVED" ] || fail "$FIRED messages about a start and $RESOLVED about an end"

if [ "$(api "$API/trusted" | python3 -c "import json,sys; d=json.load(sys.stdin); print(d[0]['state'] if d else 'none')")" != joined ]; then
  echo "OK: the alerts (no trusted node joined, so the part for an outage of the homelab did not run)"
  exit 0
fi

echo "--- the homelab goes away: the trusted node tells the owner (expect a message with the sender guard)"
docker compose stop mesh-agent homegap-mesh >/dev/null 2>&1
hook_has "firing guard The homelab of test.example.net does not answer"
mail_has "[HomeGAP] The homelab of test.example.net does not answer"
hooks | grep " guard "
echo "--- the homelab comes back (expect resolved from guard)"
docker compose start homegap-mesh mesh-agent >/dev/null 2>&1
hook_has "resolved guard The homelab of test.example.net does not answer"
[ "$(hooks | grep -c "^firing guard The homelab")" = 1 ] || fail "the trusted node sent the start more than one time"

echo "--- a mute reaches the trusted node: an outage during the mute sends nothing"
api -X POST -H 'Content-Type: application/json' -d '{"minutes":10}' "$API/alerts/mute"; echo
until docker compose exec -T -u deploy node-guard sh -c 'docker exec homegap-trusted-agent cat /state/state.json' | grep -q '"muteUntil"'; do sleep 3; done
v curl -sS -X DELETE http://alert-sink:8080/messages >/dev/null
docker compose stop mesh-agent homegap-mesh >/dev/null 2>&1
sleep 90
[ -z "$(hooks | grep ' guard ' || true)" ] || fail "the trusted node sent a message during the mute"
echo "no message from the trusted node in 90 seconds"
docker compose start homegap-mesh mesh-agent >/dev/null 2>&1
api -X POST -H 'Content-Type: application/json' -d '{"minutes":0}' "$API/alerts/mute"; echo
echo "OK: the alerts"
