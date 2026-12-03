import http from 'k6/http';
import { check } from 'k6';

export const options = {
  scenarios: {
    rollout_smoke: {
      executor: 'constant-arrival-rate',
      rate: 50,
      timeUnit: '1s',
      duration: '5m',
      preAllocatedVUs: 50,
      maxVUs: 200,
    },
  },
  thresholds: {
    http_req_failed: ['rate==0'],
    http_req_duration: ['p(95)<500'],
  },
};

export default function () {
  const baseUrl = __ENV.BASE_URL || 'http://localhost:8088';
  const res = http.get(`${baseUrl}/api/v1/events`);
  check(res, {
    'status is 200': (r) => r.status === 200,
  });
}
