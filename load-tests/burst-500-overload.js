import http from 'k6/http';
import { check, sleep } from 'k6';
import { Counter, Trend, Rate } from 'k6/metrics';
import crypto from 'k6/crypto';
import exec from 'k6/execution';

const BASE_URL = __ENV.BASE_URL || 'http://localhost:8080';
const EVAL_SECRET = __ENV.PAYMENT_WEBHOOK_SECRET || 'whsec_aiopen_r2_test';
const TOTAL_ORDERS = Number(__ENV.TOTAL_ORDERS || 500);
const HOLD_SECONDS = Number(__ENV.HOLD_SECONDS || 25);
const AGENT_DURATION = __ENV.AGENT_DURATION || '110s';

const orderCreationLatency = new Trend('order_creation_latency_ms');
const orderReadyLatency = new Trend('order_ready_pipeline_ms');
const ordersReadySuccess = new Rate('orders_ready_success');
const offersAccepted = new Counter('offers_accepted');
const deliveriesCompleted = new Counter('deliveries_completed');
const locationPings = new Counter('location_pings');

// VU-local state for strict 1-to-1 rider identity and monotonic timestamps
let myRiderIndex = null;
let lastLocationTimestampMs = 0;
let lastPingSentAtMs = 0;
let scenarioStartMs = 0;

export const options = {
    scenarios: {
        burst_500_orders: {
            executor: 'shared-iterations',
            vus: 50,
            iterations: TOTAL_ORDERS,
            maxDuration: '5m',
            exec: 'orderBurst',
        },
        rider_agents: {
            executor: 'constant-vus',
            vus: 100,
            duration: AGENT_DURATION,
            exec: 'riderAgent',
            startTime: '1s',
        },
    },
    summaryTrendStats: ['avg', 'min', 'med', 'p(90)', 'p(95)', 'p(99)', 'max'],
    thresholds: {
        http_req_failed: ['rate<0.01'],
        orders_ready_success: ['rate==1.0'],
        order_creation_latency_ms: ['p(95)<1000'],
    },
};

function auth(token) {
    return {
        Authorization: `Bearer ${token}`,
        'Content-Type': 'application/json',
    };
}

function post(url, body, token, extraHeaders = {}) {
    return http.post(
        `${BASE_URL}${url}`,
        JSON.stringify(body),
        {
            headers: { ...auth(token), ...extraHeaders },
            timeout: '30s',
        }
    );
}

function patch(url, body, token) {
    return http.patch(
        `${BASE_URL}${url}`,
        JSON.stringify(body),
        {
            headers: auth(token),
            timeout: '30s',
        }
    );
}

function gridCoordsForRider(index) {
    return {
        lat: 26.9124 + (index % 10) * 0.0005,
        lng: 75.7873 + Math.floor(index / 10) * 0.0005,
    };
}

function signWebhook(rawBody) {
    const timestamp = Math.floor(Date.now() / 1000);
    const signature = crypto.hmac(
        'sha256',
        EVAL_SECRET,
        `${timestamp}.${rawBody}`,
        'hex'
    );
    return `t=${timestamp},v1=${signature}`;
}

export function setup() {
    const response = http.post(
        `${BASE_URL}/api/eval/actors`,
        JSON.stringify({
            riders: 100,
            restaurants: 10,
            customers: 100,
            near: { lat: 26.9124, lng: 75.7873 },
            rider_capacity: 2,
        }),
        {
            headers: { 'Content-Type': 'application/json' },
            timeout: '60s',
        }
    );

    if (response.status !== 201) {
        throw new Error(`Actor provisioning failed: ${response.status} ${response.body}`);
    }

    const actors = response.json();

    // Place all 100 riders inside a tight 10x10 grid (~0.7 km) around the restaurants.
    const initTimestamp = new Date().toISOString();
    for (let i = 0; i < actors.riders.length; i++) {
        const rider = actors.riders[i];
        const coords = gridCoordsForRider(i);
        const locRes = post(
            `/api/riders/${rider.id}/location`,
            {
                latitude: coords.lat,
                longitude: coords.lng,
                recordedAt: initTimestamp,
            },
            rider.token
        );
        if (locRes.status !== 200) {
            throw new Error(`Failed to place rider ${i}: ${locRes.status} ${locRes.body}`);
        }
    }

    return {
        customers: actors.customers,
        restaurants: actors.restaurants,
        riders: actors.riders,
        startedAtMs: Date.now(),
    };
}

export function orderBurst(actors) {
    const iter = exec.scenario.iterationInTest;
    const customer = actors.customers[iter % actors.customers.length];
    const restaurant = actors.restaurants[iter % actors.restaurants.length];
    const menuItem = restaurant.menu_items[0];

    const startMs = Date.now();

    // 1. Create order
    const orderRes = post(
        '/api/orders',
        {
            restaurantId: restaurant.id,
            deliveryLatitude: 26.9200,
            deliveryLongitude: 75.7900,
            items: [{ menuItemId: menuItem.id, quantity: 1 }],
        },
        customer.token,
        { 'Idempotency-Key': `burst500-${iter}-${Date.now()}` }
    );
    orderCreationLatency.add(Date.now() - startMs);

    if (!check(orderRes, { 'order created': r => r.status === 201 })) {
        ordersReadySuccess.add(false);
        return;
    }

    const order = orderRes.json();
    const orderId = order.id;

    // 2. Payment webhook
    const eventBody = JSON.stringify({
        id: `burst500-pay-${iter}-${Date.now()}`,
        type: 'payment.succeeded',
        data: {
            order_id: orderId,
            amount: Number(order.total),
        },
    });
    const payRes = http.post(`${BASE_URL}/api/payments/webhook`, eventBody, {
        headers: {
            'Content-Type': 'application/json',
            'X-Signature': signWebhook(eventBody),
        },
        timeout: '30s',
    });

    if (!check(payRes, { 'payment processed': r => r.status === 200 })) {
        ordersReadySuccess.add(false);
        return;
    }

    // 3. Restaurant ACCEPTED -> READY
    for (const status of ['ACCEPTED', 'READY']) {
        const stRes = patch(`/api/orders/${orderId}/status`, { status }, restaurant.token);
        if (!check(stRes, { [`order ${status}`]: r => r.status === 200 })) {
            ordersReadySuccess.add(false);
            return;
        }
    }

    orderReadyLatency.add(Date.now() - startMs);
    ordersReadySuccess.add(true);
}

export function riderAgent(actors) {
    // Strictly 1-to-1 rider assignment across all 100 VUs on iteration 0
    if (myRiderIndex === null) {
        myRiderIndex = exec.scenario.iterationInTest % actors.riders.length;
        scenarioStartMs = actors.startedAtMs;
        // Brief pause on iteration 0 so all 100 VUs claim distinct indices 0..99
        sleep(1.5);
    }

    const rider = actors.riders[myRiderIndex];
    const base = gridCoordsForRider(myRiderIndex);
    const nowMs = Date.now();

    // 1. Maintain fresh heartbeat every 5s with strictly monotonic timestamp
    if (nowMs - lastPingSentAtMs >= 5000) {
        const offset = ((__ITER % 100) - 50) * 0.00001;
        lastLocationTimestampMs = Math.max(nowMs, lastLocationTimestampMs + 1);
        const locRes = post(
            `/api/riders/${rider.id}/location`,
            {
                latitude: base.lat + offset,
                longitude: base.lng + offset,
                recordedAt: new Date(lastLocationTimestampMs).toISOString(),
            },
            rider.token
        );
        if (check(locRes, { 'rider location accepted': r => r.status === 200 })) {
            locationPings.add(1);
        }
        lastPingSentAtMs = nowMs;
    }

    // 2. Poll own pending offers and accept them
    const offersRes = http.get(`${BASE_URL}/api/riders/${rider.id}/offers`, {
        headers: auth(rider.token),
        timeout: '10s',
    });

    if (check(offersRes, { 'fetched rider offers': r => r.status === 200 })) {
        const offers = offersRes.json().offers || [];
        for (const offer of offers) {
            const acceptRes = post(
                `/api/riders/${rider.id}/offers/${offer.offer_id}/accept`,
                {},
                rider.token
            );
            if (check(acceptRes, { 'rider accepted offer': r => r.status === 200 })) {
                offersAccepted.add(1);
            }
        }
    }

    // 3. Recovery phase: after HOLD_SECONDS of full 200/200 saturation, pick up and
    //    complete deliveries so capacity frees up and DispatchRetryScheduler recovers
    //    the remaining 300 waiting READY orders.
    const elapsedSec = (Date.now() - scenarioStartMs) / 1000;
    if (elapsedSec >= HOLD_SECONDS) {
        const delivRes = http.get(`${BASE_URL}/api/riders/${rider.id}/deliveries`, {
            headers: auth(rider.token),
            timeout: '10s',
        });
        if (delivRes.status === 200) {
            const deliveries = delivRes.json() || [];
            for (const d of deliveries) {
                if (d.deliveryStatus === 'ASSIGNED') {
                    const pRes = post(
                        `/api/riders/${rider.id}/deliveries/${d.deliveryId}/pickup`,
                        {},
                        rider.token
                    );
                    check(pRes, { 'delivery picked up': r => r.status === 200 });
                } else if (d.deliveryStatus === 'PICKED_UP') {
                    const cRes = post(
                        `/api/riders/${rider.id}/deliveries/${d.deliveryId}/complete`,
                        {},
                        rider.token
                    );
                    if (check(cRes, { 'delivery completed': r => r.status === 200 })) {
                        deliveriesCompleted.add(1);
                    }
                }
            }
        }
    }

    sleep(1);
}
