#!/usr/bin/env bash
# Shows FinCore working from start to finish: login, two accounts, a transfer and its email.
# Start the system first with "docker compose up --build". Needs only curl.
set -euo pipefail

GATEWAY=http://localhost:8085
KEYCLOAK=http://localhost:9090/realms/fincore
MAILPIT=http://localhost:8025

step() { printf '\n%s\n' "$1"; }
status() { curl -s -o /dev/null -w '%{http_code}' "$1" || true; }
# reads one field from a JSON response: text "name" <<< "$json", number "name" <<< "$json"
text() { grep -o "\"$1\":\"[^\"]*\"" | head -1 | cut -d'"' -f4; }
number() { grep -o "\"$1\":[0-9.]*" | head -1 | cut -d: -f2; }

login() {
  curl -fsS "$KEYCLOAK/protocol/openid-connect/token" \
    -d grant_type=password -d client_id=demo-client -d "username=$1" -d "password=$1" | text access_token
}

# api <token> <method> <path> [json]
api() {
  local response
  response=$(curl -sS --fail-with-body -X "$2" "$GATEWAY$3" -H "Authorization: Bearer $1" \
    -H 'Content-Type: application/json' ${4:+-d "$4"} 2>&1) || { echo "   $2 $3 failed: $response" >&2; return 1; }
  echo "$response"
}

open_account() { api "$1" GET /account/my 2>/dev/null || api "$1" POST /account '{"currency":"KZT"}'; }
balance() { api "$1" GET /account/my | number balance; }

# A service that is up answers 401 when a request has no token. The gateway does that even when
# the services behind it are still starting, so ask them directly too.
ready() {
  [ "$(status "$KEYCLOAK")" = 200 ] &&
    [ "$(status "$GATEWAY/account/my")" = 401 ] &&
    [ "$(status http://localhost:8080/account/my)" = 401 ] &&
    [ "$(status http://localhost:8082/transfer/history)" = 401 ]
}

step "1. Waiting until everything is up"
for _ in $(seq 1 90); do ready && break; sleep 2; done
ready || { echo "   Not ready. Check: docker compose ps"; exit 1; }
echo "   ready"

step "2. Alice and Bob log in through Keycloak and open accounts"
alice=$(login alice)
bob=$(login bob)
alice_account=$(open_account "$alice" | text accountNumber)
bob_account=$(open_account "$bob" | text accountNumber)
echo "   Alice: $alice_account"
echo "   Bob:   $bob_account"

step "3. Alice adds 1000 KZT"
api "$alice" POST /account/my/balance '{"amount":1000,"currencyType":"KZT"}' > /dev/null
alice_before=$(balance "$alice")
bob_before=$(balance "$bob")

step "4. Alice sends 250 KZT to Bob, and her app sends the same request twice"
request="{\"toAccountNumber\":\"$bob_account\",\"amount\":250,\"currency\":\"KZT\",\"idempotencyKey\":\"demo-$(date +%s)-$$\"}"
first=$(api "$alice" POST /transfer "$request")
second=$(api "$alice" POST /transfer "$request")
transfer=$(text id <<< "$first")
echo "   first request:  transfer $transfer, $(text status <<< "$first")"
echo "   second request: transfer $(text id <<< "$second"), so it was paid only once"

step "5. Balances"
printf '   %-6s %12s -> %12s\n' Alice "$alice_before" "$(balance "$alice")" Bob "$bob_before" "$(balance "$bob")"

step "6. Email to Alice"
for _ in $(seq 1 30); do
  curl -s "$MAILPIT/api/v1/messages" | grep -q "$transfer" && { echo "   arrived, read it at $MAILPIT"; exit 0; }
  sleep 1
done
echo "   No email yet. Check: docker compose logs notification-service"
exit 1
