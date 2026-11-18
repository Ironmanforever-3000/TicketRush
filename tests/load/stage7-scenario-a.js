import http from 'k6/http';
import { check } from 'k6';
import { Counter, Trend } from 'k6/metrics';
import exec from 'k6/execution';

// Load pre-generated capstone data
const capstoneData = JSON.parse(open('./capstone_data.json'));
const BASE_URL = __ENV.BASE_URL || 'http://localhost';

const holds201 = new Counter('holds_201_success');
const holds409 = new Counter('holds_409_conflict');
const holds5xx = new Counter('holds_5xx_errors');
const holdsOther = new Counter('holds_other');

const holdLatency = new Trend('hold_request_duration');

export const options = {
    scenarios: {
        scenario_a_oversell_proof: {
            executor: 'shared-iterations',
            vus: 40,
            iterations: 5000,
            maxDuration: '3m',
        },
    },
    thresholds: {
        'holds_5xx_errors': ['count==0'],
        'holds_201_success': ['count==100'],
        'holds_409_conflict': ['count==4900'],
    },
};

export default function () {
    const idx = exec.scenario.iterationInTest;
    const user = capstoneData.users[idx];
    if (!user) return;

    // Pick a randomly chosen seat among the 100 available seats to ensure all seats see contention
    const seatIndex = Math.floor(Math.random() * capstoneData.seatIds.length);
    const candidateSeatId = capstoneData.seatIds[seatIndex];

    const payload = JSON.stringify({
        userId: user.id,
        seatIds: [candidateSeatId]
    });

    const params = {
        headers: {
            'Content-Type': 'application/json',
            'Authorization': `Bearer ${user.token}`
        },
        tags: { name: 'HoldRequest' },
    };

    const res = http.post(`${BASE_URL}/api/v1/shows/${capstoneData.showId}/holds`, payload, params);

    holdLatency.add(res.timings.duration);

    if (res.status === 201) {
        holds201.add(1);
    } else if (res.status === 409) {
        holds409.add(1);
    } else if (res.status >= 500) {
        holds5xx.add(1);
    } else {
        holdsOther.add(1);
    }

    check(res, {
        'status is 201 or 409': (r) => r.status === 201 || r.status === 409,
    });
}
