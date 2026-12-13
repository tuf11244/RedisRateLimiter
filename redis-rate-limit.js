
import http from 'k6/http';
import { check, sleep } from 'k6';
http.setResponseCallback(http.expectedStatuses(200, 429));

export const options = {
    vus: 100,
    duration: '30s',
};

export default function () {
    const port = (__VU % 2 === 0) ? 8081 : 8082;

    const response = http.get(
        `http://localhost:${port}/api/orders?customerId=load-test-2`
    );

    check(response, {
        'status is 200 or 429': (r) =>
            r.status === 200 || r.status === 429,
    });

    sleep(0.1);
}
