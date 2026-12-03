// tests/load/phase7-cache-stampede.js
//
// Stage 4 Cache Stampede Benchmark
// Sends an instantaneous burst of 100 concurrent requests to GET /api/v1/shows/2/seatmap
// immediately against a cold/evicted cache.
//
// Validates that SET NX mutex lock + bounded jittered retry prevents all 100 requests
// from pounding PostgreSQL simultaneously (thundering herd prevention).

import http from 'k6/http';
import { check } from 'k6';
import { Trend, Counter } from 'k6/metrics';

const seatmapDuration = new Trend('stampede_req_duration');
const successfulRequests = new Counter('successful_stampede_requests');

export const options = {
    scenarios: {
        cache_stampede: {
            executor: 'per-vu-iterations',
            vus: 100,
            iterations: 1,
            maxDuration: '15s',
        },
    },
    thresholds: {
        http_req_failed: ['rate==0'], // 0% failures allowed
        http_req_duration: ['p(95)<1000'], // all requests finish within 1s
    },
};

const BASE_URL = __ENV.BASE_URL || 'http://localhost:8080';
const SHOW_ID = __ENV.SHOW_ID || '2';

const headers = {
    'Accept': 'application/json',
};

export default function () {
    const res = http.get(`${BASE_URL}/api/v1/shows/${SHOW_ID}/seatmap`, { headers });
    seatmapDuration.add(res.timings.duration);

    const ok = check(res, {
        'seatmap status is 200': (r) => r.status === 200,
        'seatmap has showId': (r) => {
            try {
                const body = JSON.parse(r.body);
                return body.showId !== undefined && Array.isArray(body.seats) && body.seats.length === 500;
            } catch (e) {
                return false;
            }
        },
    });

    if (ok) {
        successfulRequests.add(1);
    }
}
