# Tomato Live architecture

```mermaid
flowchart LR
  C[Customer] --> A[Spring MVC + JWT]
  R[Restaurant] --> A
  D[Rider] --> A
  P[Payment provider] --> H[Raw HMAC verifier]
  H --> DB[(SQLite WAL)]
  A --> DB
  DB --> Q[Due jobs]
  Q --> W[Scheduled dispatch]
  W --> G[R*Tree and capacity query]
  G --> O[Offers]
  O --> DB
  DB --> S[SSE snapshots]
  S --> C
  DB --> T[Authorized support snapshot]
  T --> SVC[Support service]
  SVC <-->|Sanitized tool calls| LLM[Optional provider]
  T --> C
```

## Records and boundaries

* actors holds the role, latest coordinates, last server receipt time and capacity. Triggers maintain one geo entry per rider using the integer actor key. A ping replaces the previous position in a single statement.
* orders holds the delivery point, total, payment flag, current state, timestamps, assigned rider and original request. The unique customer/key pair scopes retries. A lost HTTP response can be retried safely.
* payments makes both event ID and order ID unique. A five-minute timestamp window limits replay. HMAC is compared in constant time before parsing JSON. Inserting the event and marking the order paid share one transaction, so a mismatched amount rolls both back.
* jobs is a durable queue indexed by due time. READY and enqueue commit together. A crash before commit leaves neither change. An open offer and its retry deadline also commit together. Cancellation removes the job and closes any active offer.
* offers records history. A partial unique index permits only one open or accepted offer per order. Ownership becomes authoritative in orders.rider_id.

## Contention and expiry

Every 150 ms a worker considers the first 100 due jobs and processes up to 20. SQLite BEGIN IMMEDIATE obtains the writer lock before reading candidates. This serializes conflicting writes, including simultaneous worker calls. WAL keeps ordinary readers available. Each offer reserves a slot. The candidate query counts active deliveries plus unexpired reservations. The accept transaction checks rider, freshness, capacity, deadline and offer state, then conditionally assigns an unassigned READY order and removes the job. Any failure rolls back all effects. Delivery or cancellation releases capacity.

At the 30-second boundary the accept predicate fails even before the worker marks the offer expired. A retry prefers previously untried riders by distance, then the least recently offered rider. With no candidates the job stays due for retry in one second. No synchronous request performs the search.

## Surge scheduling

SurgeQueue ranks orders inside the existing SQLite worker transaction. The candidate window is ordered by due time and queue row ID. No job can run early. The worker skips zone aggregation when all candidates share a zone. Otherwise it computes one snapshot for the tick.

1. Assign restaurant pickups and last rider positions to cells using floor(latitude / spacing) and floor(longitude / spacing). At 0.02 degrees the north-south span is about 2.2 km. East-west span varies by latitude.
2. Demand D counts queued orders in that pickup cell, including retries on backoff and excluding orders with live reservations. Supply S sums available slots for riders seen within 60 seconds. Subtract assigned READY orders and unexpired reservations from the lesser of two and configured capacity. A rider already carrying a PICKED_UP order contributes zero slots.
3. Compute the credit in seconds as `maxBoost * max(0, D - S) / (D + 1)`. Subtract credit from the READY timestamp. Earlier adjusted timestamps win, with due time and order ID as tie breakers. For D=2 and S=0, the default credit is 6.67 seconds. A gap above ten seconds cannot be reversed by the default credit within the ranked window.
4. Take the first 16 ranked jobs, include the four earliest due jobs, then fill remaining space up to 20 in ranked order without duplicates. This keeps retry attempts moving under overload. A successful match still requires a compatible rider. Setting the boost to zero bypasses ranking entirely.

The pressure estimate ignores cross-cell travel and exact route compatibility. Existing distance, freshness, capacity and pairing checks run on each actual match, including reservations made earlier in the same tick. Supply and demand aggregates scan online riders and queued jobs during multi-zone ticks. Large deployments should measure writer lock time before scaling these scans.

## Route planning

The worker inspects riders in the existing retry and distance order. It counts unexpired reservations alongside active orders inside the write transaction. A second order needs nearby restaurants and destinations. Once pickup starts the rider receives no new orders. Acceptance rechecks compatibility against accepted trips inside the assignment transaction. A conflict returns 409 and the offer can expire through the normal retry queue.

For two READY orders the planner compares both pickup permutations and both delivery permutations, always collecting both meals before the first delivery. For each customer it subtracts the direct solo route length from the cumulative distance to that customer's stop. A candidate must meet the detour budget for both customers. For example, opposite drops 0.89 km either side of the same restaurant pass the 2 km destination test but the second customer incurs 1.78 km extra travel, exceeding 1.5 km.

Only accepted trips appear in the rider itinerary. The shortest feasible itinerary wins, with smaller maximum detour breaking ties. The plan is advisory and recomputed from the latest position and remaining orders. After movement, if no compliant plan remains, show the shortest remaining route. Completed pickups disappear and cancelled or delivered orders leave the plan. Per-order lifecycle checks remain independent. The rider endpoint uses the last known location. Customer ETAs disappear when the rider is offline.

## Geographic and realtime costs

The R*Tree narrows a bounding box before Haversine filtering within 5 km by default. A rider becomes ineligible after 60 seconds without a ping. At 100 riders one ping every five seconds averages 20 location writes/s. Storage for positions grows with riders, independent of ping history. For higher sustained write rates partition by city and move the hot location index to Redis GEO with explicit freshness checks. Keep final assignments and capacity checks transactional.

Each SSE subscriber polls a snapshot every 500 ms and receives changed data plus a 10-second heartbeat snapshot. ETA uses 20 km/h straight-line travel along the recommended route plus two minutes per pending pickup. Stale positions suppress ETA. There is no ETA before assignment. Polling costs grow with connections. A transactional outbox and fan-out gateway would reduce repeat reads.

## Request rate limits

Spring Security authenticates protected routes before the MVC interceptor reads the validated JWT subject. The interceptor checks annotated controller methods before request body binding, controller transactions or AI work. All offer IDs share the caller's acceptance quota. Evaluation uses the servlet remote address. The application does not parse client-supplied forwarding headers. Behind a reverse proxy, clients may share an IP quota. Only enable forwarded address handling when a trusted proxy strips untrusted headers and controls access to the origin.

Each action has a separate synchronized pool. Monotonic elapsed time determines replenishment, so a wall clock adjustment cannot refill a bucket. The debit and refill share one lock per action. Database and network calls happen outside this lock. For insufficient tokens, Retry-After rounds the wait for one token up to a whole second.

Each pool keeps callers ordered by last successful debit. After 60 seconds without a debit, even an empty bucket has refilled. The next request removes such entries from the front. At the key cap, new callers receive 429 with the time to the next expected expiry. Existing active buckets retain their balances. The cap bounds memory while potentially delaying new callers during heavy traffic.

This implementation targets the single-instance SQLite deployment. Multiple instances would grant independent bursts. Use a shared atomic limiter or a gateway when scaling out. Only the five documented operations have quotas. Payment callbacks, SSE and order lifecycle updates use their existing controls.

## Support and limits

Spring Security validates bearer tokens before the request reaches SupportController. SupportService asks SupportAccess for one authorized snapshot. A customer must own the order. Admins retain the documented override. The read transaction ends before provider I/O. SQLite triggers append order_events in the same transaction as creation, payment, assignment or a status transition. Event sequence numbers preserve write order even if timestamps tie. The additive table uses a cascading foreign key and an order/sequence index. No backfill is attempted.

SupportTools can read only the bound snapshot. The five functions accept empty JSON objects. getOrderStatus reads the current state. getRiderLocation returns the last rider observation, calculateETA shares the SSE snapshot calculation, classifyDelayReason applies the following rules, and getOrderTimeline reads committed events. The model sees location freshness and event labels instead of coordinates or timestamps. An offline rider has no current ETA. No historical route or movement is inferred.

| Operations code | Evidence at snapshot time | Legacy delay_reason |
|---|---|---|
| PAYMENT_PENDING | PLACED with no recorded payment | AWAITING_PAYMENT |
| RESTAURANT_CONFIRMATION_PENDING | PLACED and paid | AWAITING_RESTAURANT |
| PREPARATION_DELAY | ACCEPTED for more than 900 seconds | LONG_PREPARATION |
| RIDER_UNAVAILABLE | READY with no rider assigned | SEARCHING_FOR_RIDER |
| PICKUP_DELAY | READY with a fresh rider more than 600 seconds after assignment | LONG_PICKUP |
| RIDER_OFFLINE | Assigned READY or PICKED_UP with last ping at least 60 seconds old | STALE_LOCATION |
| DELIVERY_DELAY | PICKED_UP for more than 1800 seconds with fresh rider data | LONG_TRANSIT |
| NO_DELAY | Below or exactly at the preparation, pickup or transit threshold, or closed | PREPARING, AWAITING_PICKUP, IN_TRANSIT or CLOSED |
| UNKNOWN | Inconsistent snapshot such as pickup without a rider, future changed time or unrecognized state | UNKNOWN |

Elapsed time uses orders.changed, which is reset at assignment. Offline takes precedence over pickup and transit duration. RIDER_UNAVAILABLE describes lack of assignment, even while matching is in progress. NO_DELAY on a closed order means no active delay assessment. None of these flags establishes traffic, rider intent, restaurant fault or a missed delivery promise.

### Model boundary

The local intent classifier maps input to one of two fixed questions. No user text, IDs, bearer tokens, payment details or exact coordinates enter the provider payload. Java HttpClient sends Chat Completions requests to the configured provider, with redirects disabled. The provider receives its own credential in the authorization header. It chooses functions and receives tool-role messages correlated by call ID. Unknown functions, nonempty arguments, repeated calls, invalid replies and extra final fields reject the plan. A valid plan must call getOrderStatus and classifyDelayReason and echo both facts exactly. It can emphasize status, delay, location, ETA or timeline only with the corresponding tool. The server writes the final sentences from the authorized snapshot. Model prose cannot enter the response.

Two batches of up to five distinct functions total and one final reply fit within three HTTP calls. Each response is limited to 64 KiB. One wall-clock budget covers the provider conversation, including body reads. It excludes local database work. Missing settings, interruptions, timeouts, HTTP errors including 429 and invalid plans select local rendering without retry. The application's own quota still returns HTTP 429.

This design favors a single persistent volume and a short walkthrough. One SQLite writer limits horizontal scaling. A replicated service would need a shared transactional database, row-level locking on order and rider, and claimed jobs. The local simulator exercises a burst on one machine and does not establish production capacity.


## HTTP and trust boundaries

The bearer filter validates the signed token before controller execution. Nimbus verifies HS256 and Spring's default validators remain active. An additional validator checks for a nonblank subject, one recognized role string and a future expiration instant. The strict expiration check prevents an already expired token from opening a tracking stream. Authorization still depends on the operation and the actor's relationship to the order.

OpenAPI inherits bearer security globally. Empty operation security arrays remove that inheritance on evaluation actor creation and payment callbacks. The evaluation feature flag and the webhook signature are enforced separately.

A Jackson deserializer scoped to the order total checks the token type before reading a signed 64-bit integer. Bean Validation enforces presence and positivity. This prevents rounding or truncation while preserving floating-point coordinates. The error advice maps binding failures to field names, including snake_case request names, without returning rejected values or parser internals. The payment callback continues to read raw bytes before JSON parsing.

## Concurrency and recovery tests

The API tests use MockMvc through the security filter chain and real SQLite transactions. A barrier releases concurrent clients together. Repeated creates must resolve to one order. Payment and offer races must each produce one success. Restaurant cancellation may win before rider acceptance, or follow successful assignment while the order is READY. Both paths must leave the order cancelled, remove its job, close its offer and free capacity.

The restart test starts two successive application contexts against one temporary file. A future deadline keeps the first worker from touching the fixture. Between contexts, the test moves the offer and job deadlines into the past. It then waits for the second scheduler to expire the old offer, select a rider and persist another retry deadline. This checks recovery after an orderly restart. Abrupt termination during a write and disk failure remain untested.
