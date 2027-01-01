# Load test

`load-test.js` sends a mix of requests through the gateway with real Keycloak tokens: 70% profile reads, 15% transfer history, 10% transfers and 5% top-ups.

## Run it

1. Start the system and set up Keycloak as described in the [main README](../README.md). Use a development setup: the next step adds 4,000 users and accounts to your local databases.
2. Install [k6](https://grafana.com/docs/k6/latest/set-up/install-k6/).
3. Create the test users. This takes a few minutes, and their tokens last 8 hours.
   ```bash
   python3 load-test/prepare.py
   ```
4. Warm up. Java compiles its busiest code while it runs, so the first runs are slower. Repeat until the requests per second stop rising.
   ```bash
   k6 run load-test/load-test.js
   ```
5. Run it three more times and take the middle result.

The test fails if more than 0.1% of requests fail, if P95 is over 200 ms, or if P95 for transfers is over 500 ms.

## Good to know

- **No emails are sent.** The test users' tokens have no email address, so the notifications are saved with the status `FAILED`.
- **Transfers are limited to 5 per minute per user**, so the test spreads them over all 4,000 users. If you get `429` responses on a fast machine, run `prepare.py` with `USERS=8000`.
- **Is your gateway on another port?** Set `GATEWAY_URL` for `prepare.py`, and add `-e GATEWAY_URL=...` to the k6 command.
- **Check that no transfer got stuck.** Every row should be `DONE`:
  ```bash
  docker exec postgres-transaction psql -U transaction -d transaction_db -c "select status, count(*) from transfers group by status"
  ```
