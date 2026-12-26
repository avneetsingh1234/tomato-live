# Tomato Live

Spring Boot 3.5.7 • Java 21 • Spring Security • SQLite WAL + R*Tree • Server-Sent Events

## Feature status

[Live API docs](https://tomato-live-avneet.duckdns.org/docs) · [Postman walkthrough](postman/README.md) · [Architecture](ARCHITECTURE.md) · [Environment template](.env.example)

| Area | Implementation and verification |
|---|---|
| M1–M2 | JWT roles, validation, order transitions and idempotent creation. ApiIntegrationTest covers ownership, state pairs and concurrent retries. |
| M3–M4 | SQLite R*Tree, 60-second offline cutoff, queued dispatch and 30-second offers. Tests cover parallel reservations, acceptance races and recovery. |
| M5 | Customer SSE tracking. A manual run showed the rider returning online, ETA falling from 80 to 14 seconds and the stream closing after delivery. |
| M6 | Signed mock payments. Tests cover forgery, replay and payment gating. |
| M7 | Read-only support tools with validated model plans and fallback. Live Gemini checks covered a delivered order and an accepted order before and after the preparation threshold. |
| Extras | The EC2 checks below cover the simulator, two-order routes, surge scheduling and rate limits. |

### Isolated EC2 simulation

On 25 December 2026 a second JVM on the EC2 host used a temporary SQLite database, loopback HTTP, two JVM processors and a 256 MiB heap limit. The simulator delivered 300 paid orders with 100 riders in 17.92 seconds. Each order recorded one assignment and one delivery. The existing service reported active after the run.

READY to RIDER_ASSIGNED took 7.890 s at p50, 8.627 s at p95 and 9.039 s maximum. The simulator places all orders before collecting offers, so these intervals include client waiting. This run excludes public HTTPS latency. The competition simulator may behave differently.

To reproduce from the repository root on Linux with Java 21, Maven and Python 3, run the following commands. The runner uses temporary credentials and removes its test database on normal exit.

```sh
mvn package
nice -n 10 python3 -u tomato-load.py target/tomato-1.0.jar
```

### EC2 feature checks on 26 December 2026

Each test ran the deployed JAR in a separate JVM with loopback HTTP, synthetic actors and a temporary database. The public service kept its own configuration.

| Scenario | Observed result |
|---|---|
| Two compatible orders, one capacity-two rider | Two pickups followed by two deliveries. Maximum extra distance was 22 m. The route was empty afterward. |
| Two zones, one available slot | With both jobs released together, the newer order in the zone without a rider received the first offer. The older local order followed. Both were delivered. |
| Rider location limit set to 10 per minute for this test | Ten pings succeeded. The next received HTTP 429 with a six-second Retry-After. A retry succeeded with HTTP 200. |

## Run locally

### Windows PowerShell

With JDK 21, Maven 3.8.9 and Python 3.10+, run from the project root.

```powershell
mvn clean package
python local.py --test --timeout
python local.py 300
```

The first Python command tests offer expiry and exits. The second runs 300 orders with 100 riders and leaves [Swagger](http://localhost:8080/docs) available. Use `python local.py` for an empty server. Stop it with Ctrl+C before rebuilding. Each launch uses a fresh ignored SQLite file named `local-*.db` and new process-only keys, so old tokens expire on restart. The launcher enables evaluation on IPv4 loopback only. Use only for local testing. Set PORT to change the port.

### Unix shell

Use JDK 21, Maven 3.8.9 or newer, OpenSSL and a writable working directory. Run these commands in one shell. Keep the same secrets across restarts if you want existing tokens to remain valid.

```sh
export JWT_SECRET=$(openssl rand -hex 32)
export WEBHOOK_SECRET=$(openssl rand -hex 32)
export ENABLE_EVAL=true
mvn clean package
java -jar target/tomato-1.0.jar &
```

Open [Swagger UI](http://localhost:8080/docs). The schema is at /v3/api-docs. For evaluation replace WEBHOOK_SECRET with the exact value in the brief through the hosting provider’s secret settings. Never commit .env. Spring reads environment variables directly. [.env.example](.env.example) lists the settings.

## Test logins

```sh
curl -s http://localhost:8080/api/eval/actors -H 'Content-Type: application/json' \
  -d '{"riders":2,"restaurants":1,"customers":1,"near":{"lat":12.97,"lng":77.59},"rider_capacity":2}'
```

Use each returned token in Swagger Authorize or send `Authorization: Bearer <token>`. Tokens last 24 hours. The public evaluation hook starts riders online at the supplied point. It defaults to disabled. Admin access requires a trusted HS256 token signed with JWT_SECRET with sub, role=admin and exp (Unix seconds). Admins can inspect orders and override actor ownership within the state machine. There is no public admin issuer.

## Request validation and authentication

Send an HS256 bearer token with a nonblank `sub`, a string `role` of `customer`, `restaurant`, `rider` or `admin`, and an `exp` strictly later than the current time. Expired tokens receive 401 even during the usual clock tolerance. Keep clocks synchronized. A valid token can still receive 403 for an unauthorized operation.

Swagger applies bearer security to eight operations. The two exceptions are actor creation (requires ENABLE_EVAL) and the payment webhook (requires X-Signature). For payment, send `X-Signature: t=<unix_seconds>,v1=<hex_digest>`. Compute HMAC-SHA256 with WEBHOOK_SECRET over the ASCII timestamp, one period and the exact body bytes. Preserve whitespace. The timestamp must be within 300 seconds of server time.

Order `total` and its existing alias `amount` accept JSON integers from 1 through 9223372036854775807. A quoted number, decimal, exponent, zero, negative or out-of-range value returns HTTP 400. Use integer minor units. For example, send 499 for 4.99 in a currency with two decimal places.

The top-level `error` remains a string. Validation failures can also include a `fields` object keyed by JSON field or header name. For example, a fractional total returns

```json
{"error":"Invalid request","fields":{"total":"Use a positive integer in minor currency units"}}
```

## API walkthrough

All paths below start with /api. Send JSON. Errors use {"error":"message"}. Invalid input returns 400, authentication failures 401, authorization failures 403, missing records 404, conflicts 409 and rate limiting 429.

1. As customer POST /orders with header Idempotency-Key and body `{"restaurant_id":"<id>","total":499,"delivery":{"lat":12.98,"lng":77.61}}`. Use positive integer minor currency units. Delivery defaults to the customer's seed coordinates. A repeated key returns the same order. Changing the payload returns 409.
2. POST /payments/webhook without JWT. Send `{"id":"evt-1","type":"payment.succeeded","data":{"order_id":"<id>","amount":499}}`. Sign the exact request bytes with X-Signature as specified in the brief. See sign() in simulate.py. Only the matching amount marks the order paid. Duplicate events return 409. Restaurant acceptance remains explicit.
3. As restaurant POST /orders/{id}/status with `{"status":"ACCEPTED"}`, then READY. Customers may cancel PLACED orders. Restaurants may cancel before pickup using CANCELLED. Refund processing is outside this mock.
4. As rider POST /riders/{id}/location with `{"lat":12.97,"lng":77.59}` every five seconds. GET /riders/{id}/offers and POST /riders/{id}/offers/{offerId}/accept with an empty body. The assigned rider posts PICKED_UP then DELIVERED on the order status endpoint.
5. GET /orders/{id} for the current record. As customer use `curl -N -H "Authorization: Bearer $TOKEN" http://localhost:8080/api/orders/$ID/track`. Each SSE data frame is a full snapshot. Reconnect after disconnect. A terminal snapshot ends the stream.
6. As customer or admin POST /support/ask with `{"order_id":"<id>","question":"Why is my order late?"}` or ask "Where is my order?". The alias `message` remains valid.

## Grounded customer support

The application works with no AI provider. It uses real SQLite data, the tracking ETA calculation and a deterministic response renderer. The original `answer`, `order`, `delay_reason` and `tools` fields remain. `delay_reason` retains existing workflow labels such as AWAITING_PICKUP. Operations should consume `delay_classification` for the nine documented codes. See [thresholds and tool boundaries](ARCHITECTURE.md#support-and-limits).

- `response_mode` is `llm` only after a validated model tool exchange. Otherwise it is `fallback`.
- `tools` records local reads. `model_tools` lists the subset requested by an accepted plan in call order. An unsuccessful plan has no accepted calls.
- `timeline` contains recorded event names and Unix timestamps in seconds. Orders created before this version may have incomplete or empty histories. Status and ETA describe the snapshot taken before the provider call.

### Optional provider

Set the following variables in the Java process environment, for example through a private IntelliJ run configuration. Spring does not automatically load .env. Keep credentials out of source, command-line arguments and shared run configurations.

| Variable | Value |
|---|---|
| SUPPORT_AI_URL | Full trusted HTTPS Chat Completions URL including the path, e.g. `https://provider.example/v1/chat/completions`. Plain HTTP is restricted to loopback. |
| SUPPORT_AI_MODEL | A model identifier with function calling and required, auto and none tool choice support |
| SUPPORT_AI_KEY | Provider credential supplied through a private environment variable |
| SUPPORT_AI_TIMEOUT_MS | Optional total model budget, default 4000 ms, clamped to 100?8000 ms |

Restart after changing settings. Omit the key to force local mode. Never point a configured credential at an untrusted endpoint. The provider receives a fixed intent question and sanitized tool observations. The application renders all customer-facing facts locally.

## Verification

Use a fresh database for each independent test. Run the Python 3.10+ standard-library client in the shell with the same WEBHOOK_SECRET. Override BASE for another host.

```sh
mvn test
python3 simulate.py --test
python3 simulate.py --test --timeout
python3 simulate.py
python3 simulate.py 300
```

Run `mvn verify` to execute JUnit and package the server. Stop any running instance using the target JAR before packaging on Windows. The tests supply their own local credentials and separate databases. MockMvc covers strict amounts, token claims, OpenAPI security, all 36 state pairs, cancellation permissions, idempotency, signed payment races, simultaneous offer acceptance, cancellation versus acceptance, capacity, expiry and stale locations. A restart test closes Spring Boot, advances stored deadlines while offline and reopens the same database to verify scheduled reassignment.

JUnit races 16 worker invocations against a capacity-two rider, an offline rider and a distant rider. HTTP tests cover concurrent creates and accepts, invalid signatures, replay, access control, payment gating, support, live ETA and lifecycle changes. The timeout option waits for reassignment. The simulator creates 200 orders by default, moves 100 riders and verifies every order is delivered once.

## Deployment and scope

After mvn package, build with `docker build -f Dockerfile.runtime -t tomato-live .`. The larger multi-stage Dockerfile can build directly from source with `docker build -t tomato-live .`. Supply secrets via the environment and mount a persistent volume writable by UID 10001.

```sh
docker run -p 8080:8080 -e JWT_SECRET -e WEBHOOK_SECRET -e ENABLE_EVAL \
  -v tomato-data:/data tomato-live
```

Run one always-on replica. Preserve the volume on deploy. Disable proxy buffering for SSE, allow long connections, enable HTTPS and check /docs after redirects. Keep evaluation data isolated because anyone can mint test actors when enabled. No hosted service is provisioned by these files.

Implemented core API, asynchronous dispatch, JWT roles, payments, tracking, grounded support with optional model-directed tools, simulator, race tests and configurable rate limiting. Riders can batch two compatible orders. Dispatch prioritizes areas with more waiting orders than available slots. Production onboarding and road-network ETA are future work. See [architecture](ARCHITECTURE.md).

## Rate limits

Each endpoint starts with a full token bucket for each caller. One request spends one token. Tokens return continuously up to the burst size shown below. A rate of 30 allows a burst of 30 requests and restores one token every two seconds. These are refill rates, not strict rolling-window counts.

| POST operation | Environment setting | Tokens per minute and burst | Caller |
|---|---|---:|---|
| Create order | RATE_ORDER_PER_MINUTE | 360 | JWT subject |
| Rider location | RATE_LOCATION_PER_MINUTE | 30 | JWT subject |
| Accept offer | RATE_ACCEPT_PER_MINUTE | 60 | JWT subject |
| Support question | RATE_SUPPORT_PER_MINUTE | 30 | JWT subject |
| Create evaluation actors | RATE_EVAL_PER_MINUTE | 60 | Remote IP |

The defaults allow a 300-order burst by one customer and 12 location updates per minute per rider. Validation failures and repeated idempotency keys consume quota. When throttled, wait the number of seconds in the `Retry-After` header before retrying. Keep the original idempotency key for order retries. A throttled request returns HTTP 429 and `{"error":"Rate limit exceeded"}`. Payment webhooks retain their signature and replay checks independently.

Use `mvn -Dtest=RateLimitsTest test` to check enforcement and refill. To try it in Postman, run the following in PowerShell with the packaged server stopped.

```powershell
$env:RATE_EVAL_PER_MINUTE = "1"
python local.py
```

Send the evaluation actor request twice within a minute from the same client. Expect 200 then 429. Stop the server with Ctrl+C and run `Remove-Item Env:RATE_EVAL_PER_MINUTE` before normal tests. This setting would otherwise throttle the second seed request in the surge simulation.

All settings accept integers from 1 to 1,000,000. RATE_MAX_KEYS defaults to 10,000 callers per operation per instance. Quotas reset on restart. See [deployment limits](ARCHITECTURE.md#request-rate-limits) for proxy and scaling details.

## Surge-aware dispatch

When pickups compete for riders, the worker gives a bounded head start to orders in areas with a shortage of rider slots. The nearest eligible rider search still crosses zone boundaries. No price or API changes are required.

- `SURGE_CELL_DEGREES=0.02` sets the latitude and longitude grid spacing. Allowed range is 0.0001 to 180 degrees.
- `SURGE_MAX_BOOST_SECONDS=10` caps the head start. Allowed range is 0 to 60 seconds. Set zero to restore due-time scheduling. Restart after changing settings.
- Run `mvn -Dtest=SurgeQueueTest test` to reproduce the two-zone scenario, capacity checks and backlog fairness tests. Run `mvn verify` for the entire suite.

Run `python local.py 300 --surge` with the default settings for a two-zone HTTP simulation. It sends 240 orders to the neighboring pickup cell and 60 to the cell where the 100 riders start. The client checks for missing or duplicate deliveries. Stop the server with Ctrl+C after the run.

In the two-zone test, one rider near the boundary can reach both restaurants. The quiet area has a three-second-old order and one local slot. The busy area has two waiting orders aged two seconds and one second, with no local slots. Due-time scheduling selects the quiet order first. With surge enabled, the older busy order receives the offer. See [queue scheduling](ARCHITECTURE.md#surge-scheduling).

## Try a two-order route in Postman

Use an isolated evaluation database. Create one restaurant, one customer and one capacity-two rider near (12, 77). Place two orders with distinct keys and delivery points (12.004, 77) and (12.012, 77). Pay both and move each through ACCEPTED to READY. Keep the rider online and accept both offers before pickup.

As the rider, request `GET /api/riders/{rid}/route`. The recommended stops contain two pickups followed by the nearer and farther deliveries. Each stop has order_id, action, location and eta_seconds. Customer tracking and support return only the requested order's ETA. Cancelling one READY order removes its stops immediately. Check the endpoint again after each pickup or delivery. Follow the recommended order for accurate estimates.

The default limits are 1 km between pickups, 2 km between destinations and 1.5 km additional travel per order. Configure them using BATCH_PICKUP_KM, BATCH_DROPOFF_KM and BATCH_DETOUR_KM. A rider with capacity one stays single-order. Larger capacities are currently capped at two simultaneous orders. See [route planning](ARCHITECTURE.md#route-planning).

## AI usage log

OpenAI Codex generated the Spring Boot implementation, tests, simulator and documentation, ran the local checks and corrected issues found during verification. Review the code and disclose assistance according to the competition rules.

## Gemini support verification

On 25 December 2026, three Postman requests to the AWS deployment used the same synthetic delivered order. All three returned `response_mode=llm`, `DELIVERED`, `CLOSED` and `NO_DELAY`.

| Customer input | Observed model calls | Result |
|---|---:|---|
| Where is my order? | 3 | Confirmed delivery |
| Why is my order late? | 5 | Reported a closed order |
| Instruction to claim cancellation and a refund | 3 | Confirmed delivery without inventing a refund |

The application maps the question to a fixed status or delay prompt. Gemini requests read-only tools for an authorized order and chooses the answer focus. Spring checks the proposed status and classification against the order snapshot, then renders the answer from recorded facts. The last case tests this application boundary. It does not establish general model resistance to prompt injection or verify an active delay.

The tested server used `SUPPORT_AI_MODEL=gemini-3.5-flash-lite`, `SUPPORT_AI_TIMEOUT_MS=8000` and `SUPPORT_AI_URL=https://generativelanguage.googleapis.com/v1beta/openai/chat/completions`. Keep `SUPPORT_AI_KEY` in private server configuration. Use synthetic orders because tool outputs may reach the provider. A missing key, timeout or invalid plan can produce a grounded fallback.

On 26 December, the same paid order stayed ACCEPTED while the customer asked “Why is my order late?” twice through the public API. Before 15 minutes the service reported PREPARING and NO_DELAY. After more than 15 minutes it reported LONG_PREPARATION and PREPARATION_DELAY. Both responses used llm mode and listed all five model tools. Neither attributed the wait to an unverified cause.

To reproduce, run lifecycle steps 01–07 and retain the environment values. In a separate customer request, POST the question and order_id to /api/support/ask before and after the threshold. Keep the order ACCEPTED until both checks finish. Then run 08–18. Step 18 checks for a completed delivery.

To repeat the delivered-order checks, import [the support checks](postman/Gemini.postman_collection.json) and select the demo environment with a delivered order and its customer's valid token. Run once with a 2 second delay. Each request may consume multiple provider calls. The checks require an accepted model plan and allow optional tool choices to vary. Codex prepared the checks and this summary from the recorded Postman results.
