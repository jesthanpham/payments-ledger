#!/bin/bash
# Live demo: kill the database while a payment is half done, then show that no money was lost or paid twice.
# Needs Docker, curl and Python 3. Press Enter to move through it; AUTO=1 skips the pauses.
set -u
cd "$(dirname "$0")/.." || exit 1
export APP_PORT="${APP_PORT:-18090}" DB_PORT="${DB_PORT:-15440}"
URL=http://localhost:$APP_PORT
DC="docker compose -p ${PROJECT:-ledger-demo}"
G=$'\e[32m'; R=$'\e[31m'; B=$'\e[1m'; D=$'\e[2m'; N=$'\e[0m'

pause() { [ -n "${AUTO:-}" ] || read -rp "${D}   press Enter${N}" _; }
step()  { echo; echo "${B}$1${N}"; }
field() { python3 -c 'import json,sys; print(json.load(sys.stdin)[sys.argv[1]])' "$1"; }
sql()   { $DC exec -T db psql -U ledger -d ledger -qAt -c "$1"; }
post()  { curl -s -m 20 -X POST "$URL$1" -H 'Content-Type: application/json' -H "Idempotency-Key: $2" -d "$3"; }
pay()   { post /transfers payment-1 "$PAY"; }
balance()  { curl -s "$URL/accounts/$1" | python3 -c 'import json,sys; print("$%.2f" % (json.load(sys.stdin)["balanceMinor"]/100))'; }
balances() { echo "   Sam $(balance "$SAM")    Mia $(balance "$MIA")"; }
receipt()  { echo "   receipt $(field id | cut -c1-8)"; }
account()  { curl -s $URL/accounts -H 'Content-Type: application/json' -d "{\"name\":\"$1\",\"currency\":\"CAD\"}" | field id; }
ready() {
  for _ in $(seq 90); do
    curl -s -m 3 $URL/accounts/00000000-0000-0000-0000-000000000001 | grep -q balanceMinor && return
    sleep 1
  done
  echo "The bank did not start."; exit 1
}
trap '$DC down -v >/dev/null 2>&1' EXIT

echo "Starting the bank (the first time can take a minute)..."
$DC down -v >/dev/null 2>&1
$DC up --build -d >/dev/null 2>&1 || { echo "Docker could not start it. Is Docker running?"; exit 1; }
ready
SAM=$(account Sam); MIA=$(account Mia)
post /deposits start "{\"accountId\":\"$SAM\",\"amountMinor\":2000,\"currency\":\"CAD\"}" >/dev/null
PAY="{\"fromAccountId\":\"$SAM\",\"toAccountId\":\"$MIA\",\"amountMinor\":500,\"currency\":\"CAD\"}"

step "1. Sam has \$20. Mia has nothing."
balances; pause

step "2. Sam sends Mia \$5. We freeze the payment halfway."
# Blocking writes to "entries" stops the payment after both balances were changed but before it is finished.
sql "BEGIN; LOCK TABLE entries IN SHARE MODE; SELECT pg_sleep(60); COMMIT" >/dev/null 2>&1 &
sleep 1
REPLY=$(mktemp); pay >"$REPLY" & PAYMENT=$!
sleep 1
STUCK=$(sql "SELECT count(*) FROM pg_stat_activity WHERE wait_event_type = 'Lock' AND query ILIKE 'insert into entries%'")
[ "$STUCK" = 1 ] || { echo "The payment did not freeze as planned, so this demo would prove nothing. Stopping."; exit 1; }
echo "   Both balances changed, but the payment isn't finished."

step "3. ${R}KILL THE DATABASE.${N}"
$DC kill -s KILL db >/dev/null 2>&1
wait $PAYMENT
[ "$(field code <"$REPLY")" = TEMPORARILY_UNAVAILABLE ] || { echo "Unexpected reply:"; cat "$REPLY"; exit 1; }
echo "   Sam's app is told: ${R}not sure, try again${N} (HTTP 503)"; pause

step "4. Turn it back on. Where did the \$5 go?"
$DC start db >/dev/null 2>&1; ready
balances
[ "$(balance "$SAM") $(balance "$MIA")" = '$20.00 $0.00' ] && echo "   ${G}The half-done payment was undone. Nothing is missing.${N}" || { echo "   ${R}MONEY IS WRONG${N}"; exit 1; }
pause

step "5. Sam's app sends the same payment again."
pay | receipt
balances; pause

step "6. Sam panics and taps Send three more times."
for _ in 1 2 3; do pay | receipt; done
balances
[ "$(balance "$SAM") $(balance "$MIA")" = '$15.00 $5.00' ] && echo "   ${G}Same receipt every time. Mia was paid once.${N}" || { echo "   ${R}MONEY IS WRONG${N}"; exit 1; }
pause

step "7. The bank checks its own books."
[ "$(curl -s $URL/integrity | field ok)" = True ] && echo "   ${G}Every cent adds up.${N}" || { echo "   ${R}PROBLEM FOUND${N}"; exit 1; }
