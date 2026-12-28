import http from 'k6/http';
import { Counter, Trend } from 'k6/metrics';
import { check, fail, sleep } from 'k6';
import exec from 'k6/execution';

const approved = new Counter('approved');
const soldOut = new Counter('sold_out');
const unexpected = new Counter('unexpected');
const started = new Trend('order_start_ms');
const finished = new Trend('order_finish_ms');
const latency = new Trend('order_ms', true);
const port = __ENV.API_PORT || '18081';
if (!/^\d{1,5}$/.test(port) || __ENV.ALLOW_LOCAL_LOAD !== '1') {
  throw new Error('격리된 로컬 API에서만 ALLOW_LOCAL_LOAD=1을 설정하세요.');
}
const base = 'http://127.0.0.1:' + port + '/api/v1';
export const options = {
  scenarios: {
    stock: { executor: 'per-vu-iterations', vus: 1000, iterations: 1, maxDuration: '90s' },
  },
  maxRedirects: 0,
  thresholds: {
    approved: ['count==100'], sold_out: ['count==900'], unexpected: ['count==0'],
    iterations: ['count==1000'], checks: ['rate==1'],
  },
  summaryTrendStats: ['min', 'avg', 'med', 'p(95)', 'p(99)', 'max'],
};

function post(path, data, token, key) {
  const headers = { 'Content-Type': 'application/json' };
  if (token) headers.Authorization = 'Bearer ' + token;
  if (key) headers['Idempotency-Key'] = key;
  return http.post(base + path, JSON.stringify(data), {
    headers, timeout: '60s', responseCallback: http.expectedStatuses(200, 201, 409),
  });
}
function login(email) {
  const response = post('/sessions', { email, password: __ENV.DEMO_PASSWORD });
  if (response.status !== 200) fail('데모 로그인 실패 ' + response.status);
  return response.json('accessToken');
}
export function setup() {
  const admin = login('admin@example.test');
  const token = login('buyer@example.test');
  const result = post('/products', { name: 'load-fixture', unitPrice: 12345, stock: 100 }, admin);
  if (result.status !== 201) fail('시드 생성 실패 ' + result.status);
  const productId = result.json('id');
  console.log('productId=' + productId);
  return { token, productId };
}

export default function ({ token, productId }) {
  const key = productId.substring(0, 24) + exec.vu.idInTest.toString(16).padStart(12, '0');
  // Windows에서 동시에 새 TCP 소켓을 열 때의 연결 거부와 주문 처리를 분리한다.
  sleep(exec.vu.idInTest * 0.003);
  const preflight = http.get(base + '/products/' + productId, { headers: { Authorization: 'Bearer ' + token } });
  const deadline = exec.scenario.startTime + 6000;
  check(preflight, { 'connections ready before release': r => r.status === 200 && Date.now() < deadline });
  sleep(Math.max(0, deadline - Date.now()) / 1000);
  started.add(Date.now() - exec.scenario.startTime);
  const result = post('/orders', { productId, quantity: 1 }, token, key);
  finished.add(Date.now() - exec.scenario.startTime);
  const paid = result.status === 201 && result.json('state') === 'PAID' && result.json('amount') === 12345;
  const empty = result.status === 409 && result.json('code') === 'OUT_OF_STOCK';
  approved.add(Number(paid));
  soldOut.add(Number(empty));
  unexpected.add(Number(!paid && !empty));
  latency.add(result.timings.duration);
  check(result, { 'paid or sold out': () => paid || empty });
}
export function teardown({ token, productId }) {
  const result = http.get(base + '/products/' + productId, { headers: { Authorization: 'Bearer ' + token } });
  check(result, { 'no stock left': r => r.status === 200 && r.json('stock') === 0 });
}
