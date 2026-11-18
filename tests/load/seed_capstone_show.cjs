const fs = require('fs');
const path = require('path');
const crypto = require('crypto');

const API_URL = 'http://localhost:8080';

function signJwt(email, role, userId) {
    const secret = Buffer.from('eW91ci0yNTYtYml0LXNlY3JldC15b3VyLTI1Ni1iaXQtc2VjcmV0', 'base64');
    const header = Buffer.from(JSON.stringify({ alg: 'HS256', typ: 'JWT' })).toString('base64url');
    const now = Math.floor(Date.now() / 1000);
    const payload = Buffer.from(JSON.stringify({
        iss: 'ticketrush-api',
        sub: email,
        email: email,
        role: role,
        userId: userId,
        iat: now,
        exp: now + 7200 // 2 hours
    })).toString('base64url');
    const signature = crypto.createHmac('sha256', secret).update(`${header}.${payload}`).digest('base64url');
    return `${header}.${payload}.${signature}`;
}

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

async function seedCapstone() {
    console.log('=== Seeding Stage 7 Capstone Show and Users ===');
    const uuid = Math.random().toString(36).substring(2, 9);

    // 1. Login Organizer
    console.log('1. Logging in Organizer...');
    const orgLogin = await postJson(`${API_URL}/api/v1/auth/login`, {
        email: 'ws_org@test.local',
        password: 'Password123!'
    });
    const orgToken = orgLogin.accessToken;
    const orgClaims = JSON.parse(Buffer.from(orgToken.split('.')[1], 'base64').toString());
    const organizerId = orgClaims.userId || 116;

    // 2. Create Venue with 100 seats
    console.log('2. Creating Venue with 100 seats...');
    const venue = await postJson(`${API_URL}/api/v1/venues`, {
        name: `Capstone Arena ${uuid}`,
        city: 'Metropolis',
        layoutJson: JSON.stringify({
            rows: [{ label: 'A', seats: 100, tier: 'General' }]
        })
    }, orgToken);

    // 3. Create Event
    console.log('3. Creating Event...');
    const event = await postJson(`${API_URL}/api/v1/events`, {
        title: `Capstone Grand Concert ${uuid}`,
        description: '5000 users vs 100 seats load benchmark',
        category: 'Concert',
        organizerId: organizerId
    }, orgToken);

    // 4. Create Show
    console.log('4. Creating Show with 100 seats...');
    const now = new Date();
    const show = await postJson(`${API_URL}/api/v1/shows`, {
        eventId: event.id,
        venueId: venue.id,
        startsAt: new Date(now.getTime() + 86400000).toISOString(),
        saleOpensAt: new Date(now.getTime() - 3600000).toISOString(),
        saleClosesAt: new Date(now.getTime() + 86400000).toISOString(),
        status: 'SCHEDULED',
        tiers: [{ name: 'General', priceCents: 5000, currency: 'USD' }]
    }, orgToken);

    // 5. Fetch Seat IDs from seatmap
    console.log('5. Fetching 100 Seat IDs from seatmap...');
    const seatMapRes = await fetch(`${API_URL}/api/v1/shows/${show.id}/seatmap`);
    const seatMap = await seatMapRes.json();
    const seats = seatMap.seats || (Array.isArray(seatMap) ? seatMap : []);
    const seatIds = seats.map(s => s.id);
    console.log(`Show ID: ${show.id}, Seats fetched: ${seatIds.length} (Expected: 100)`);
    if (seatIds.length !== 100) {
        throw new Error(`Expected exactly 100 seats, got ${seatIds.length}`);
    }

    // 6. Pre-mint 5,000 JWT tokens
    console.log('6. Pre-minting JWT tokens for 5,000 seeded users (IDs 50000..54999)...');
    const users = [];
    for (let i = 50000; i < 55000; i++) {
        const email = `capstone_${i}@test.local`;
        const token = signJwt(email, 'CUSTOMER', i);
        users.push({
            id: i,
            email,
            token
        });
    }

    const capstoneData = {
        showId: show.id,
        seatIds,
        users
    };

    const outPath = path.join(__dirname, 'capstone_data.json');
    fs.writeFileSync(outPath, JSON.stringify(capstoneData));
    console.log(`Capstone data written to: ${outPath} (${(fs.statSync(outPath).size / 1024 / 1024).toFixed(2)} MB)`);
    console.log('=== Capstone Seeding Complete ===');
}

seedCapstone().catch(err => {
    console.error('Seeding failed:', err);
    process.exit(1);
});
