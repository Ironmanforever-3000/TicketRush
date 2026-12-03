// tests/load/phase7-overload.js
//
// Stage 8 Final Overload Stress Benchmark (2x Baseline Load = 200 req/s)
// Executes constant-arrival-rate of 200 req/s for 60 seconds (12,000 total requests)
// distributed through Nginx load balancer to both API instances (api:8080 and api-b:8081):
//   - Scenario 1: GET /api/v1/shows/2/seatmap (100 req/s, 500 seats per show)
//   - Scenario 2: GET /api/v1/events (100 req/s)
//
// Validates end-to-end performance under 2x overload with cache-aside,
// Java 21 Virtual Threads, tuned HikariCP connection pools, and database indexing.

import http from 'k6/http';
import { check } from 'k6';
import { Trend, Counter } from 'k6/metrics';

const seatmapDuration = new Trend('seatmap_req_duration');
const eventsDuration = new Trend('events_req_duration');
const successfulRequests = new Counter('successful_requests');

export const options = {
    scenarios: {
        seatmap_overload: {
            executor: 'constant-arrival-rate',
            rate: 100,
            timeUnit: '1s',
            duration: '60s',
            preAllocatedVUs: 50,
            maxVUs: 300,
            exec: 'seatmapTest',
        },
        events_overload: {
            executor: 'constant-arrival-rate',
            rate: 100,
            timeUnit: '1s',
            duration: '60s',
            preAllocatedVUs: 50,
            maxVUs: 300,
            exec: 'eventsTest',
        },
    },
    thresholds: {
        http_req_failed: ['rate<0.01'], // 99%+ success rate
        http_req_duration: ['p(95)<150'], // sub-150ms p95 under 2x load
    },
};

const BASE_URL = __ENV.BASE_URL || 'http://localhost:80';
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
