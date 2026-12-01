// A finite burst of 24 workflow submissions. Use a disposable local demo installation.
import http from 'k6/http';
import { check, fail, sleep } from 'k6';
import execution from 'k6/execution';
import { Trend } from 'k6/metrics';

const base = __ENV.BASE_URL || 'http://127.0.0.1:3000';
const runLatency = new Trend('workflow_round_trip_ms', true);
export const options = {
  scenarios: { burst: { executor: 'shared-iterations', vus: 4, iterations: 24, maxDuration: '4m' } },
  summaryTrendStats: ['avg', 'min', 'med', 'p(95)', 'p(99)', 'max'],
  thresholds: { checks: ['rate==1'], http_req_failed: ['rate==0'] },
};

export function setup() {
  if (!/^http:\/\/(localhost|127\.0\.0\.1)(:\d+)?$/.test(base))
    fail('Use a loopback URL for this disposable demo experiment');
  const params = { headers: { 'Content-Type': 'application/json' } };
  const response = http.post(base + '/api/v1/auth/demo', '{}', params);
  if (response.status < 200 || response.status >= 300) fail('Demo login failed');
  const session = Object.entries(response.cookies)
    .map(([name, values]) => [name, values[0].value]);
  if (!session.length) fail('Demo login supplied no session cookie');
  const definition = { name: 'k6 local submission burst', nodes: [
    { id: 'unit', type: 'DELAY', durationMs: 250, maxAttempts: 2, priority: 0 }
  ], edges: [] };
  const saved = http.post(base + '/api/v1/workflows', JSON.stringify(definition), params);
  if (!saved.json('id')) fail('Workflow creation failed');
  return { id: saved.json('id'), session, key: String(Date.now()) };
}

export default function (data) {
  const jar = http.cookieJar();
  for (const [name, value] of data.session) jar.set(base, name, value);
  const headers = {
    'Content-Type': 'application/json',
    'Idempotency-Key': data.key + '-' + execution.scenario.iterationInTest,
  };
  const started = Date.now();
  const result = http.post(base + '/api/v1/workflows/' + data.id + '/run', '{}',
    { headers, tags: { name: 'submit workflow' } });
  if (!check(result, { 'workflow accepted': r => r.status >= 200 && r.status < 300 })) return;
  const url = base + '/api/v1/executions/' + result.json('id');
  let status;
  while (Date.now() - started < 60000) {
    const current = http.get(url, { tags: { name: 'observe workflow' } });
    if (current.status !== 200) break;
    status = current.json('status');
    if (['SUCCEEDED', 'FAILED', 'CANCELLED'].includes(status)) break;
    sleep(0.25);
  }
  if (check(status, { 'workflow completed': s => s === 'SUCCEEDED' }))
    runLatency.add(Date.now() - started);
}

export function handleSummary(data) {
  const metrics = {};
  for (const name of ['checks', 'iterations', 'http_reqs', 'http_req_failed', 'http_req_duration',
    'workflow_round_trip_ms', 'iteration_duration']) {
    if (data.metrics[name]) metrics[name] = data.metrics[name].values;
  }
  const summary = JSON.stringify({
    measured_at_utc: new Date().toISOString(), virtual_users: 4, planned_iterations: 24,
    configured_task_duration_ms: 250, poll_interval_ms: 250, metrics,
  }, null, 2) + '\n';
  return __ENV.AEGIS_RESULT ? { stdout: summary, [__ENV.AEGIS_RESULT]: summary } : { stdout: summary };
}
