const { Client } = require('@stomp/stompjs');
const WebSocket = require('ws');

Object.assign(global, { WebSocket });

async function postJson(url, data, token) {
    const headers = { 'Content-Type': 'application/json' };
    if (token) headers['Authorization'] = `Bearer ${token}`;
    const res = await fetch(url, {
        method: 'POST',
        headers,
        body: JSON.stringify(data)
    });
    if (!res.ok) {
        const text = await res.text();
        throw new Error(`HTTP ${res.status} from ${url}: ${text}`);
    }
    return res.json();
}

async function runTest() {
    console.log('=== Stage 5 Multi-Instance Real-Time WebSocket Propagation Test ===');
    console.log('API-A (Rest/Hold): http://localhost:8080');
    console.log('API-B (WebSocket): ws://localhost:8081/ws');
    console.log('Redis Broker:      localhost:6379\n');

    const uuid = Math.random().toString(36).substring(2, 10);

    // 1. Login Organizer on API-A
    console.log('1. Logging in Organizer on API-A...');
    const orgLogin = await postJson('http://localhost:8080/api/v1/auth/login', {
        email: 'ws_org@test.local',
        password: 'Password123!'
    });
    const orgToken = orgLogin.accessToken;
    const orgClaims = JSON.parse(Buffer.from(orgToken.split('.')[1], 'base64').toString());
    const organizerId = orgClaims.userId || 116;

    // 2. Register Customer on API-A
    console.log('2. Registering Customer on API-A...');
    await postJson('http://localhost:8080/api/v1/auth/register', {
        name: 'WS Customer',
        email: `cust-${uuid}@test.local`,
        password: 'Password123!'
    });
    const custLogin = await postJson('http://localhost:8080/api/v1/auth/login', {
        email: `cust-${uuid}@test.local`,
        password: 'Password123!'
    });
    const custToken = custLogin.accessToken;
    const custClaims = JSON.parse(Buffer.from(custToken.split('.')[1], 'base64').toString());
    const customerId = custClaims.userId;

    // 3. Create Venue, Event, Show on API-A
    console.log('3. Setting up Venue, Event, Show on API-A...');
    const venue = await postJson('http://localhost:8080/api/v1/venues', {
        name: `WS Arena ${uuid}`,
        city: 'Metropolis',
        layoutJson: JSON.stringify({
            rows: [{ label: 'A', seats: 10, tier: 'General' }]
        })
    }, orgToken);

    const event = await postJson('http://localhost:8080/api/v1/events', {
        title: `WS Concert ${uuid}`,
        description: 'Real-time multi-node benchmark',
        category: 'Music',
        organizerId: organizerId
    }, orgToken);

    const now = new Date();
    const show = await postJson('http://localhost:8080/api/v1/shows', {
        eventId: event.id,
        venueId: venue.id,
        startsAt: new Date(now.getTime() + 86400000).toISOString(),
        saleOpensAt: new Date(now.getTime() - 3600000).toISOString(),
        saleClosesAt: new Date(now.getTime() + 86400000).toISOString(),
        status: 'SCHEDULED',
        tiers: [{
            name: 'General',
            priceCents: 3500,
            currency: 'USD'
        }]
    }, orgToken);

    // Fetch Seat ID from seatmap
    const seatMapRes = await fetch(`http://localhost:8080/api/v1/shows/${show.id}/seatmap`);
    const seatMap = await seatMapRes.json();
    const targetSeat = seatMap.seats ? seatMap.seats[0] : (seatMap[0] || { id: 1 });
    const seatId = targetSeat.id;
    console.log(`Show ID: ${show.id}, Target Seat ID: ${seatId}`);

    // 4. Connect WebSocket client to API-B (port 8081)
    console.log('4. Connecting STOMP WebSocket client to API-B (port 8081)...');
    const client = new Client({
        brokerURL: 'ws://localhost:8081/ws',
        connectHeaders: {
            Authorization: `Bearer ${custToken}`
        },
        debug: () => {},
        reconnectDelay: 0
    });

    const receivedPromise = new Promise((resolve, reject) => {
        const timeout = setTimeout(() => reject(new Error('Timed out waiting for WebSocket message from API-B')), 10000);

        client.onConnect = () => {
            console.log('Connected to API-B WebSocket successfully!');
            console.log(`Subscribing to /topic/shows/${show.id}/seats on API-B...`);
            
            client.subscribe(`/topic/shows/${show.id}/seats`, (message) => {
                const receivedAt = Date.now();
                clearTimeout(timeout);
                const payload = JSON.parse(message.body);
                resolve({ payload, receivedAt });
            });

            // Signal ready to perform hold
            readyToHold();
        };

        client.onStompError = (frame) => {
            clearTimeout(timeout);
            reject(new Error(`STOMP Error: ${frame.headers['message']}`));
        };
    });

    let holdSentAt = 0;
    async function readyToHold() {
        // Allow STOMP subscription frame to register
        await new Promise(r => setTimeout(r, 600));

        console.log('5. Triggering Hold on API-A (port 8080)...');
        holdSentAt = Date.now();
        const holdRes = await postJson(`http://localhost:8080/api/v1/shows/${show.id}/holds`, {
            userId: customerId,
            seatIds: [seatId]
        }, custToken);
        console.log(`Hold created on API-A! Hold ID: ${holdRes.holdId || holdRes.id}`);
    }

    client.activate();

    const { payload, receivedAt } = await receivedPromise;
    const latencyMs = receivedAt - holdSentAt;

    console.log('\n=== REAL-TIME PROPAGATION RECEIVED ON API-B ===');
    console.log(`Show ID:            ${payload.showId}`);
    console.log(`Seat IDs:           ${JSON.stringify(payload.seatIds)}`);
    console.log(`Status:             ${payload.status}`);
    console.log(`Version (Outbox ID): ${payload.version}`);
    console.log(`Total End-to-End Latency (API-A hold POST -> API-B WS frame): ${latencyMs} ms`);

    if (payload.status === 'HELD' && payload.seatIds.includes(seatId)) {
        console.log('\nSUCCESS: Real-time dual-instance propagation verified!');
    } else {
        throw new Error('Payload mismatch');
    }

    await client.deactivate();
    process.exit(0);
}

runTest().catch(err => {
    console.error('FAILED:', err);
    process.exit(1);
});
