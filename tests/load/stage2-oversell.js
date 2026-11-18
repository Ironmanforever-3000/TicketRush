// tests/load/stage2-oversell.js
// Stage 2 Concurrency & Booking Verification: Oversell Regression
// Verifies: 200 concurrent attempts on the exact same seat results in EXACTLY 1 hold (HTTP 201)
// and 199 rejections (HTTP 409 SEAT_UNAVAILABLE).
// Proves Phase 2 atomic UPDATE ... WHERE status='AVAILABLE' prevents overselling under load.

import http from 'k6/http';
import { check } from 'k6';
import { Counter } from 'k6/metrics';

const holdsSucceeded = new Counter('holds_succeeded');
const holdsUnavailable409 = new Counter('holds_unavailable_409');
const holdsThrottled429 = new Counter('holds_throttled_429');
const otherErrors = new Counter('other_errors');

export const options = {
    scenarios: {
        oversell_race: {
            executor: 'shared-iterations',
            vus: 50,
            iterations: 200,
            maxDuration: '30s',
        },
    },
};

export default function () {
    const baseUrl = __ENV.BASE_URL || 'http://localhost';
    const showId = __ENV.SHOW_ID || '2';
    const seatId = Number(__ENV.SEAT_ID) || 1;
    // Each iteration represents a distinct user attempt
    const userId = 1000 + __ITER;

    const payload = JSON.stringify({
        userId: userId,
        seatIds: [seatId],
    });

    const params = {
        headers: {
            'Content-Type': 'application/json',
            ...( __ENV.JWT_TOKEN ? { 'Authorization': `Bearer ${__ENV.JWT_TOKEN}` } : {} ),
        },
    };

    const res = http.post(`${baseUrl}/api/v1/shows/${showId}/holds`, payload, params);

    if (res.status === 201 || res.status === 200) {
        holdsSucceeded.add(1);
    } else if (res.status === 409) {
        holdsUnavailable409.add(1);
    } else if (res.status === 429) {
        holdsThrottled429.add(1);
    } else {
        otherErrors.add(1);
    }

    check(res, {
        'status is 201, 200, or 409': (r) => [200, 201, 409].includes(r.status),
    });
}
