// Load test for FinCore: reads and writes through the gateway with real Keycloak tokens.
// Run prepare.py first, then:
//   k6 run load-test/load-test.js                           100 users without pauses, for 60 s
//   k6 run -e VUS=400 load-test/load-test.js                more users
//   k6 run -e VUS=200 -e RATE=500 load-test/load-test.js    a fixed 500 requests per second
import http from 'k6/http';
import { check } from 'k6';
import { SharedArray } from 'k6/data';

const GATEWAY = __ENV.GATEWAY_URL || 'http://localhost:8085';
const VUS = Number(__ENV.VUS || 100);
const DURATION = __ENV.DURATION || '60s';
const users = new SharedArray('users', () => JSON.parse(open('./users.json')));

// A user may send 5 transfers a minute, so every virtual user rotates through its own group of senders.
const sendersPerVu = Math.floor(users.length / VUS);

export const options = {
  discardResponseBodies: true,
  summaryTrendStats: ['avg', 'med', 'p(95)', 'p(99)', 'max'],
  scenarios: {
    mixed: __ENV.RATE
      ? { executor: 'constant-arrival-rate', rate: Number(__ENV.RATE), duration: DURATION, preAllocatedVUs: VUS }
      : { executor: 'constant-vus', vus: VUS, duration: DURATION },
  },
  thresholds: {
    http_req_failed: ['rate<0.001'],
    http_req_duration: ['p(95)<200'],
    'http_req_duration{name:POST /transfer}': ['p(95)<500'],
  },
};

const randomUser = () => users[Math.floor(Math.random() * users.length)];

const request = (user, name) => ({
  headers: { Authorization: `Bearer ${user.token}`, 'Content-Type': 'application/json' },
  tags: { name },
});

function readProfile() {
  const response = http.get(`${GATEWAY}/account/my`, request(randomUser(), 'GET /account/my'));
  check(response, { 'profile is 200': (r) => r.status === 200 });
}

function readHistory() {
  const response = http.get(`${GATEWAY}/transfer/history`, request(randomUser(), 'GET /transfer/history'));
  check(response, { 'history is 200': (r) => r.status === 200 });
}

function topUp() {
  const body = JSON.stringify({ amount: 10, currencyType: 'KZT' });
  const response = http.post(`${GATEWAY}/account/my/balance`, body, request(randomUser(), 'POST /account/my/balance'));
  check(response, { 'top-up is 200': (r) => r.status === 200 });
}

let transfersSent = 0;

function transfer() {
  const sender = users[((__VU - 1) % VUS) * sendersPerVu + (transfersSent % sendersPerVu)];
  let receiver = randomUser();
  while (receiver.account === sender.account) receiver = randomUser();

  const body = JSON.stringify({
    toAccountNumber: receiver.account,
    amount: 1,
    currency: 'KZT',
    idempotencyKey: `load-test-${Date.now()}-${__VU}-${transfersSent++}`,
  });
  const response = http.post(`${GATEWAY}/transfer`, body, request(sender, 'POST /transfer'));
  check(response, { 'transfer is 201': (r) => r.status === 201 });
}

export default function () {
  const choice = Math.random();
  if (choice < 0.7) readProfile();
  else if (choice < 0.85) readHistory();
  else if (choice < 0.95) transfer();
  else topUp();
}
