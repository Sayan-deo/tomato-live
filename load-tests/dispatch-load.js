import http from 'k6/http';
import { check, sleep } from 'k6';
import { Counter, Trend, Rate } from 'k6/metrics';
import crypto from 'k6/crypto';
import exec from 'k6/execution';

const BASE_URL = __ENV.BASE_URL || 'http://localhost:8080';
const EVAL_SECRET = __ENV.PAYMENT_WEBHOOK_SECRET || 'whsec_aiopen_r2_test';
const RIDER_MOVEMENT_DURATION = __ENV.RIDER_MOVEMENT_DURATION || '90s';

const dispatchLatency = new Trend('dispatch_latency_ms');
const orderCreationLatency = new Trend('order_creation_latency_ms');
const assignmentSuccess = new Rate('assignment_success');
const duplicateAssignments = new Counter('duplicate_assignments');
const failedOrders = new Counter('failed_orders');

// VU-local state for deterministic 1-to-1 rider assignment and monotonic timestamps
let assignedRiderIndex = null;
let lastTimestampMs = 0;

export const options = {
    scenarios: {
        dispatch_workload: {
            executor: 'shared-iterations',
            vus: 50,
            iterations: 200,
            maxDuration: '15m',
        },
        rider_movement: {
            executor: 'constant-vus',
            vus: 100,
            duration: RIDER_MOVEMENT_DURATION,
            exec: 'riderMovement',
            startTime: '2s',
        },
    },

    thresholds: {
        http_req_failed: ['rate<0.05'],
        order_creation_latency_ms: ['p(95)<1000'],
        dispatch_latency_ms: ['p(95)<5000'],
        assignment_success: ['rate>0.95'],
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
            headers: {
                ...auth(token),
                ...extraHeaders,
            },
            timeout: '30s',
        }
    );
}

function patch(url, body, token, extraHeaders = {}) {
    return http.patch(
        `${BASE_URL}${url}`,
        JSON.stringify(body),
        {
            headers: {
                ...auth(token),
                ...extraHeaders,
            },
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

export function setup() {
    const response = http.post(
        `${BASE_URL}/api/eval/actors`,
        JSON.stringify({
            riders: 100,
            restaurants: 10,
            customers: 100,
            near: {
                lat: 26.9124,
                lng: 75.7873,
            },
            rider_capacity: 2,
        }),
        {
            headers: {
                'Content-Type': 'application/json',
            },
            timeout: '60s',
        }
    );

    check(response, {
        'evaluator actors created': r => r.status === 201,
    });

    if (response.status !== 201) {
        throw new Error(
            `Actor provisioning failed: ${response.status} ${response.body}`
        );
    }

    const actors = response.json();

    if (
        !actors.customers?.length ||
        !actors.restaurants?.length ||
        !actors.riders?.length
    ) {
        throw new Error('Evaluator response is missing actors');
    }

    // Place all 100 riders inside a tight 10x10 grid (~0.7 km) around the restaurants
    // so every rider starts eligible within the 5 km dispatch radius without changing backend code.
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
            throw new Error(
                `Failed to place rider ${i} in grid: ${locRes.status} ${locRes.body}`
            );
        }
    }

    return {
        customers: actors.customers,
        restaurants: actors.restaurants,
        riders: actors.riders,
    };
}

function signWebhook(rawBody) {
    const timestamp = Math.floor(Date.now() / 1000);
    const signedPayload = `${timestamp}.${rawBody}`;

    const signature = crypto.hmac(
        'sha256',
        EVAL_SECRET,
        signedPayload,
        'hex'
    );

    return `t=${timestamp},v1=${signature}`;
}

export default function (actors) {
    const iteration = __ITER;

    const customer = actors.customers[
        iteration % actors.customers.length
    ];

    const restaurant = actors.restaurants[
        iteration % actors.restaurants.length
    ];

    const menuItem = restaurant.menu_items?.[0];

    if (!menuItem) {
        failedOrders.add(1);
        assignmentSuccess.add(false);
        return;
    }

    // 1. Create order
    const createStart = Date.now();

    const orderResponse = post(
        '/api/orders',
        {
            restaurantId: restaurant.id,
            deliveryLatitude: 26.9200,
            deliveryLongitude: 75.7900,
            items: [
                {
                    menuItemId: menuItem.id,
                    quantity: 1,
                },
            ],
        },
        customer.token,
        {
            'Idempotency-Key': `load-${__VU}-${iteration}-${Date.now()}`,
        }
    );

    orderCreationLatency.add(Date.now() - createStart);

    if (!check(orderResponse, {
        'order created': r => r.status === 201 || r.status === 200,
    })) {
        failedOrders.add(1);
        assignmentSuccess.add(false);
        return;
    }

    const order = orderResponse.json();
    const orderId = order.id;

    // 2. Payment webhook
    const eventBody = JSON.stringify({
        id: `load-payment-${__VU}-${iteration}-${Date.now()}`,
        type: 'payment.succeeded',
        data: {
            order_id: orderId,
            amount: Number(order.total),
        },
    });

    const paymentResponse = http.post(
        `${BASE_URL}/api/payments/webhook`,
        eventBody,
        {
            headers: {
                'Content-Type': 'application/json',
                'X-Signature': signWebhook(eventBody),
            },
            timeout: '30s',
        }
    );

    if (!check(paymentResponse, {
        'payment processed': r => r.status === 200,
    })) {
        failedOrders.add(1);
        assignmentSuccess.add(false);
        return;
    }

    // 3. Restaurant accepts and marks order ready (PATCH /api/orders/{orderId}/status)
    for (const status of ['ACCEPTED', 'READY']) {
        const statusResponse = patch(
            `/api/orders/${orderId}/status`,
            { status },
            restaurant.token
        );

        if (!check(statusResponse, {
            [`restaurant status ${status}`]: r => r.status === 200,
        })) {
            failedOrders.add(1);
            assignmentSuccess.add(false);
            return;
        }
    }

    // 4. Wait for asynchronous dispatch and locate the offer.
    const dispatchStart = Date.now();
    let matchingOffer = null;
    let assignedRider = null;

    for (let attempt = 0; attempt < 30 && !matchingOffer; attempt++) {
        for (const rider of actors.riders) {
            const offersResponse = http.get(
                `${BASE_URL}/api/riders/${rider.id}/offers`,
                {
                    headers: auth(rider.token),
                    timeout: '10s',
                }
            );

            if (offersResponse.status !== 200) {
                continue;
            }

            const offers = offersResponse.json().offers || [];

            const found = offers.find(
                offer => offer.order_id === orderId
            );

            if (found) {
                matchingOffer = found;
                assignedRider = rider;
                break;
            }
        }

        if (!matchingOffer) {
            sleep(1);
        }
    }

    dispatchLatency.add(Date.now() - dispatchStart);

    if (!matchingOffer || !assignedRider) {
        failedOrders.add(1);
        assignmentSuccess.add(false);
        return;
    }

    // 5. Accept the offer
    const acceptResponse = post(
        `/api/riders/${assignedRider.id}/offers/${matchingOffer.offer_id}/accept`,
        {},
        assignedRider.token
    );

    const accepted = check(acceptResponse, {
        'rider accepted offer': r => r.status === 200,
    });

    assignmentSuccess.add(accepted);

    if (!accepted) {
        failedOrders.add(1);
        return;
    }
}

export function riderMovement(actors) {
    // Atomic scenario-scoped counter on first iteration guarantees a strict 1-to-1
    // mapping across all 100 rider_movement VUs (indices 0..99).
    if (assignedRiderIndex === null) {
        assignedRiderIndex = exec.scenario.iterationInTest % actors.riders.length;
    }

    const rider = actors.riders[assignedRiderIndex];
    const base = gridCoordsForRider(assignedRiderIndex);

    // Small deterministic movement within the rider's grid cell.
    const offset = ((__ITER % 100) - 50) * 0.00001;

    // Strictly monotonic timestamp per rider.
    const nowMs = Date.now();
    lastTimestampMs = Math.max(nowMs, lastTimestampMs + 1);

    const response = post(
        `/api/riders/${rider.id}/location`,
        {
            latitude: base.lat + offset,
            longitude: base.lng + offset,
            recordedAt: new Date(lastTimestampMs).toISOString(),
        },
        rider.token
    );

    check(response, {
        'rider location accepted': r => r.status === 200,
    });

    sleep(5);
}
