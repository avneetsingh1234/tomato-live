"""Black-box simulator and integration tests. Run against a fresh evaluation database."""

import os, sys, time, json, hmac, uuid, threading, random
from concurrent.futures import ThreadPoolExecutor
from urllib.request import Request, urlopen
from urllib.error import HTTPError

base = os.getenv("BASE", "http://localhost:8080") + "/api/"
secret = os.environ["WEBHOOK_SECRET"].encode()
near = dict(lat=12.97, lng=random.uniform(76, 78))


def call(path, actor=None, body=None, headers=None, expected=(200,)):
    h = {"Content-Type": "application/json", **(headers or {})}
    if actor:
        h["Authorization"] = "Bearer " + actor["token"]
    req = Request(base + path, None if body is None else json.dumps(body).encode(), h)
    try:
        res = urlopen(req, timeout=20)
    except HTTPError as e:
        res = e
    with res:
        data = res.read()
        assert res.code in expected, (path, res.code, data[:400])
        if path.endswith("/track"):
            return data
        return json.loads(data)


def seed(n, capacity):
    a = call(
        "eval/actors",
        body=dict(
            customers=2, restaurants=1, riders=n, near=near, rider_capacity=capacity
        ),
    )
    assert all(r["capacity"] == capacity for r in a["riders"])
    return a["customers"][0], a["restaurants"][0], a["riders"], a["customers"][1]


def sign(event, t=None):
    t = t or int(time.time())
    mac = hmac.digest(secret, f"{t}.{json.dumps(event)}".encode(), "sha256").hex()
    return {"X-Signature": f"t={t},v1={mac}"}


def status(oid, actor, value, code=200):
    return call(f"orders/{oid}/status", actor, {"status": value}, expected=(code,))


def create(key, restaurant=None):
    return call(
        "orders",
        customer,
        dict(
            restaurant_id=(restaurant or shop)["id"],
            total=499,
            delivery=dict(lat=12.98, lng=near["lng"] + 0.02),
        ),
        {"Idempotency-Key": key},
    )["id"]


def ready(key, test=False, restaurant=None):
    restaurant = restaurant or shop
    oid = create(key, restaurant)
    event = dict(
        id=str(uuid.uuid4()),
        type="payment.succeeded",
        data=dict(order_id=oid, amount=499),
    )
    path = "payments/webhook"
    if test:
        assert create(key) == oid
        status(oid, restaurant, "ACCEPTED", 409)
        call(
            path,
            body=event,
            headers=sign(
                {},
            ),
            expected=(401,),
        )
        call(
            path,
            body=event,
            headers=sign(event, int(time.time()) - 600),
            expected=(401,),
        )
        call("orders/" + oid, other, expected=(403,))
    call(path, body=event, headers=sign(event))
    if test:
        call(path, body=event, headers=sign(event), expected=(409,))
    for state in ("ACCEPTED", "READY"):
        status(oid, restaurant, state)
    return oid


def rider(r, path, body=None, expected=(200,)):
    return call("riders/" + r["id"] + "/" + path, r, body, expected=expected)


def offers(r):
    return rider(r, "offers")["offers"]


def accept(r, o, codes=(200,)):
    return rider(r, "offers/" + o["offer_id"] + "/accept", {}, codes)


def smoke():
    r, s = riders
    rider(s, "location", dict(lat=12.98, lng=near["lng"]))
    key = str(uuid.uuid4())
    with ThreadPoolExecutor(12) as pool:
        assert len(set(pool.map(create, [key] * 12))) == 1
        oid = ready(key, True)
        assert call("orders/" + oid, customer)["status"] == "READY"
        for _ in range(50):
            if offers(r):
                break
            time.sleep(0.1)
        (first,) = offers(r)
        assert not offers(s)
        if "--timeout" in sys.argv:
            time.sleep(31)
            assert "error" in accept(r, first, (409,))
            (first,) = offers(s)
            r = s
        results = list(pool.map(lambda _: accept(r, first, (200, 409)), range(12)))
        assert sum(x.get("id") == oid for x in results) == 1
    report = call(
        "support/ask", customer, dict(order_id=oid, question="why is it late?")
    )
    assert report["delay_reason"] == "AWAITING_PICKUP"
    req = Request(
        base + "orders/" + oid + "/track",
        headers={
            "Authorization": "Bearer " + customer["token"],
            "Accept": "text/event-stream",
        },
    )
    with urlopen(req, timeout=5) as stream:

        def event():
            return next(
                json.loads(line[5:]) for line in stream if line.startswith(b"data:")
            )

        initial = event()
        rider(r, "location", dict(lat=12.99, lng=near["lng"]))
        assert event()["eta_seconds"] != initial["eta_seconds"]
        status(oid, r, "PICKED_UP")
        assert event()["status"] == "PICKED_UP"
        status(oid, r, "DELIVERED")
        assert event()["status"] == "DELIVERED"
    print("HTTP, payments, race, support and SSE checks passed")


def simulate(n, surge=False):
    until = time.monotonic() + 120
    stop = threading.Event()

    def ping(r):
        rider(
            r,
            "location",
            dict(lat=near["lat"] + random.uniform(-0.01, 0.01), lng=near["lng"]),
        )

    def move():
        with ThreadPoolExecutor(10) as pool:
            while not stop.is_set():
                start = time.monotonic()
                list(pool.map(ping, riders))
                stop.wait(max(0, 5 + start - time.monotonic()))

    def collect(r):
        batch = offers(r)
        assert len(batch) <= r["capacity"]
        orders = [accept(r, o) for o in batch]
        for order in orders:
            assert order["rider_id"] == r["id"]
            for stage in ["PICKED_UP", "DELIVERED"]:
                status(order["id"], r, stage)
        return [o["id"] for o in orders]

    busy = shop
    if surge:
        busy = call(
            "eval/actors",
            body=dict(customers=0, restaurants=1, riders=0, rider_capacity=2,
                      near=dict(lat=12.99, lng=near["lng"])),
        )["restaurants"][0]
        print(f"Two zones: {n - n // 5} orders at the busy pickup, {n // 5} near riders")

    def place(i):
        restaurant = shop if i % 5 == 4 else busy
        return ready(str(uuid.uuid4()), restaurant=restaurant)

    start = time.monotonic()
    with ThreadPoolExecutor(20) as pool:
        movement = pool.submit(move)
        try:
            pending = set(pool.map(place, range(n)))
            assert len(pending) == n
            while pending and time.monotonic() < until:
                for batch in pool.map(collect, riders):
                    for oid in batch:
                        pending.remove(oid)
                time.sleep(0.25)
            assert not pending, len(pending)
        finally:
            stop.set()
            movement.result()
    print(f"{n} orders delivered with 100 riders in {time.monotonic() - start:.2f}s")


if __name__ == "__main__":
    test = "--test" in sys.argv
    customer, shop, riders, other = seed(2 if test else 100, 1 if test else 2)
    if test:
        smoke()
    else:
        simulate(int(sys.argv[1]) if len(sys.argv) > 1 else 200, "--surge" in sys.argv)
