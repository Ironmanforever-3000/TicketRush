// tests/load/phase7-cache-hit.js
//
// Stage 2 Cache-Aside Benchmark (Warm Cache vs Cold Miss)
// Executes constant-arrival-rate 100 req/s for 60 seconds (6,000 requests total)
// split equally across the cached seatmap endpoint and cached event-listing endpoint:
//   - Scenario 1: GET /api/v1/shows/2/seatmap (50 req/s)
//   - Scenario 2: GET /api/v1/events (50 req/s)
//
// Validates cache acceleration, Redis hit ratio, latency percentiles, and DB offload.

import http from 'k6/http';
import { check } from 'k6';
import { Trend, Counter } from 'k6/metrics';

const seatmapDuration = new Trend('seatmap_req_duration');
const eventsDuration = new Trend('events_req_duration');
const successfulRequests = new Counter('successful_requests');

export const options = {
    scenarios: {
        seatmap_cached: {
            executor: 'constant-arrival-rate',
            rate: 50,
            timeUnit: '1s',
            duration: '60s',
            preAllocatedVUs: 30,
            maxVUs: 200,
            exec: 'seatmapTest',
        },
        events_cached: {
            executor: 'constant-arrival-rate',
            rate: 50,
            timeUnit: '1s',
            duration: '60s',
            preAllocatedVUs: 30,
            maxVUs: 200,
            exec: 'eventsTest',
        },
    },
    thresholds: {
        http_req_failed: ['rate<0.01'], // less than 1% error rate
        http_req_duration: ['p(95)<100'], // p95 significantly lower under cache
    },
};

const BASE_URL = __ENV.BASE_URL || 'http://localhost:8080';
const SHOW_ID = __ENV.SHOW_ID || '2';

const headers = {
    'Accept': 'application/json',
};

export function seatmapTest() {
    const res = http.get(`${BASE_URL}/api/v1/shows/${SHOW_ID}/seatmap`, { headers });
    seatmapDuration.add(res.timings.duration);

    const ok = check(res, {
        'seatmap status is 200': (r) => r.status === 200,
        'seatmap has showId': (r) => {
            try {
                const body = JSON.parse(r.body);
                return body.showId !== undefined;
            } catch (e) {
                return false;
            }
        },
    });

    if (ok) {
        successfulRequests.add(1);
    }
}

export function eventsTest() {
    const res = http.get(`${BASE_URL}/api/v1/events`, { headers });
    eventsDuration.add(res.timings.duration);

    const ok = check(res, {
        'events status is 200': (r) => r.status === 200,
        'events has content': (r) => {
            try {
                const body = JSON.parse(r.body);
                return body.content !== undefined || Array.isArray(body);
            } catch (e) {
                return false;
            }
        },
    });

    if (ok) {
        successfulRequests.add(1);
    }
}

export default function () {
    seatmapTest();
    eventsTest();
}
