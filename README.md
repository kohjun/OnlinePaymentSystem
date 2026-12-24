# 에브리세일 (EverySale)

에브리세일은 일반 판매, 선착순 한정 판매, 좌석형 티켓 예매, 실시간 경매, 무작위 래플을 지원하는 C2C 마켓플레이스입니다. Redis 재고 선점, Temporal Saga, Toss Payments 결제, 보상 트랜잭션, Outbox 이벤트 발행을 하나의 거래 흐름으로 연결합니다.

공식 웹 화면은 React 기반 `http://localhost:8080/app/`입니다. 루트 URL과 과거 `index.html`, `shared.html`, `seller.html` 진입점도 모두 `/app/`으로 이동합니다. 구매, 판매자 상품 등록·주문·배송·정산, 관리자 검수와 예약 관리 기능은 같은 애플리케이션에서 권한에 따라 표시됩니다. 판매 방식에서 `DROP`은 선착순 한정 판매, `RAFFLE`은 중복 응모를 막은 무작위 추첨을 뜻합니다.

### 거래 복구 원칙

결제 또는 환불 응답이 유실되면 실패로 단정하지 않습니다. 제공자 상태가 확인될 때까지 재고를 유지하고, 환불 확인 중 배송·구매 확정·새 정산 지급을 차단합니다. `202 PENDING`은 결제 성공이 아닙니다. 클라이언트는 소유자 전용 `GET /api/payments/toss/intents/{intentId}`로 최종 상태를 확인합니다. 재접속용 저장소에는 `intentId`만 보관합니다.

승인 재호출 대신 상태 조회, 제공자 취소 영수증별 중복 방지, 독립 트랜잭션 환불 원장, 재고 동기화 작업 원장을 사용합니다. 자동 검증은 로컬 HTTP stub과 Testcontainers만 사용하며 `.env`의 실제 Toss 키를 변경하지 않습니다.

설계와 운영 절차는 [거래 복구 ADR](docs/adr/payment-recovery.md), 실행 증거와 남은 운영 검증은 [복구 검증 기록](docs/payment-recovery-verification.md)을 참고하세요. 로컬 테스트 통과는 상용 운영 승인과 별개입니다.

The public checkout path is Toss Payments intent/confirm:

```text
POST /api/payments/toss/intents
-> Toss Payments payment window
-> POST /api/payments/toss/confirm
```

After Toss confirm, the server invokes the Temporal complete reservation Saga internally:

```text
Reserve inventory in Redis
-> Create order/payment/reservation records in Postgres
-> Confirm Toss payment
-> Confirm inventory
-> Mark order as PAID
-> Record outbox events
-> Publish outbox events to Kafka
```

`POST /api/payments/toss/intents` rejects any product that belongs to a marketplace listing with `409`. Marketplace inventory is sold only through the sale-event checkout routes, which enforce listing review state, sale window, sale type, self-trade and purchase limits and record the marketplace order and seller payout.

`/api/reservations/complete` remains an internal Saga test hook and is disabled by default with `app.checkout.public-complete-enabled=false`. Direct inventory reservation/cancellation is also disabled with `app.checkout.legacy-reservation-api-enabled=false`; customer cancellation must use `POST /api/c2c/orders/{orderId}/cancellations` so refund, inventory, payout, and cancellation ledgers stay consistent. The former public payment process/retry/refund, direct order cancel, non-Toss marketplace checkout, simulation, and demo-auth APIs have been removed. The local mock-auth filter is development-only and is disabled by the `prod` profile.

## Implementation Scope

The backend exposes more than the web client drives. That gap is deliberate, not an oversight — the API surface was built out first, and the React client covers the paths a reviewer needs to walk end to end. This table states where the line currently sits.

| Area | Backend | Web client | Notes |
| --- | --- | --- | --- |
| Fixed-price / drop checkout | Yes | Yes | Toss intent → payment window → confirm |
| Raffle entry, draw result, winner checkout | Yes | Yes | Draw itself is admin-only |
| Auction bidding, live status, winner checkout | Yes | Yes | SSE stream with polling fallback |
| Seat-based ticketing with standby queue | Yes | Yes | One held seat per customer |
| Seller listing, review submission, sale events | Yes | Yes | |
| Seller order fulfillment and payout ledger | Yes | Yes | |
| Buyer order confirmation, dispute filing | Yes | Yes | |
| Seller reviews (write and read) | Yes | Yes | Ratings render on the item detail page |
| Listing reports (submit) | Yes | Yes | |
| Admin operations console and audit trail | Yes | Yes | Server declares the allowed actions |
| Shipping addresses | Yes | Yes | |
| Seller payout account submission | Yes | Yes | |
| Dispute resolution (operator side) | Yes | No | Reachable through the admin operations queue |
| Report and review moderation | Yes | Partial | Surfaces in the admin queue, no dedicated screen |
| Reservation and order lookup APIs | Yes | No | Operational and test surface, not a buyer screen |
| Queue clear, raffle draw, auction close | Yes | Partial | Admin-only actions, driven from the operations queue |

Endpoints outside this table are health, readiness, webhook, and internal Saga hooks that have no user-facing screen by design.

## Stack

- Java 17 or newer
- Spring Boot 4.1 (Spring Framework 7; JSON on Jackson 3 with Jackson 2-compatible defaults, so stored formats are unchanged)
- Gradle wrapper
- Postgres for application data
- Redis Lua scripts for atomic inventory counters
- Temporal for Saga orchestration
- Kafka for event publication
- Flyway for schema migration
- Atomic Redis Lua holds and DB active-seat uniqueness for ticket booking
- JMeter and Python scripts for load-test analysis
- React, TypeScript, and Vite for the consumer marketplace

## Local Requirements

Install a JDK and set `JAVA_HOME` before running Gradle.

PowerShell example:

```powershell
$java = (Get-Command java.exe).Source
$env:JAVA_HOME = Split-Path (Split-Path $java -Parent) -Parent
$env:Path = "$env:JAVA_HOME\bin;$env:Path"
java -version
```

Any JDK 17+ is acceptable. The project compiles with the Gradle wrapper:

```powershell
.\gradlew.bat compileJava compileTestJava --no-daemon
```

## Run Locally

Start the infrastructure:

```powershell
docker compose up -d
```

Services:

- EverySale marketplace and operations app: `http://localhost:8080/app/`
- Root compatibility redirect: `http://localhost:8080/` -> `/app/`
- Postgres: `localhost:5434`, database/user/password `payment`
- Redis: `localhost:6379`
- Kafka: `localhost:9092`
- Temporal gRPC: `localhost:7233`
- Temporal UI: `http://localhost:8088`
- Jaeger UI (distributed traces): `http://localhost:16686`
- OTLP/HTTP trace intake: `localhost:4318`

Create your local `.env`. It is deliberately not tracked, so a fresh clone does not have one:

```powershell
Copy-Item .env.example .env
```

Fill in your own Toss **test** keys (`test_ck_...` / `test_sk_...`) from the Toss Payments dashboard. The application starts without `.env` — the run script warns and falls back to the current process environment — but checkout will not work until the keys are present.

Start the application:

```powershell
powershell.exe -NoProfile -ExecutionPolicy Bypass -File .\scripts\run-local.ps1 -StartInfrastructure
```

The script also turns on mock authentication, so requests from this computer work without signing in, including the API examples below. It stays off when a Spring profile is selected.

The script resolves JDK 17, loads `.env` values without printing them, verifies required Docker services, and runs Spring Boot in the foreground. If infrastructure is already running, omit `-StartInfrastructure`.

The React marketplace is already built into `src/main/resources/static/app`, so `http://localhost:8080/app/` works on a fresh clone without installing the Node toolchain. Install it only if you intend to change the frontend.

## Frontend Development

```powershell
cd .\frontend
npm.cmd ci
npm.cmd run dev
```

The Vite development server runs at `http://localhost:5173/app/` and proxies `/api` to Spring Boot on port 8080. Build and accessibility checks are combined in one command:

```powershell
npm.cmd run verify
```

The production build is written to `src/main/resources/static/app`. Gradle also exposes `frontendInstall` and `frontendBuild` tasks for packaging workflows.


## Production Profile

Run production with `spring.profiles.active=prod` and provide non-local infrastructure endpoints through environment variables. The prod profile intentionally does not fall back to local Docker defaults.

Required production variables:

```text
DATABASE_URL=jdbc:postgresql://db.example.com:5432/payment
DATABASE_USERNAME=payment_app
DATABASE_PASSWORD=...
REDIS_HOST=redis.example.com
KAFKA_BOOTSTRAP_SERVERS=kafka-1.example.com:9092,kafka-2.example.com:9092
TEMPORAL_TARGET=temporal.example.com:7233
OIDC_ISSUER_URI=https://idp.example.com/realms/everysale
OIDC_AUDIENCE=everysale-api
OIDC_AUTHORIZATION_URI=https://idp.example.com/realms/everysale/protocol/openid-connect/auth
OIDC_TOKEN_URI=https://idp.example.com/realms/everysale/protocol/openid-connect/token
OIDC_CLIENT_ID=everysale-web
EVERYSALE_TENANT_ID=everysale
TOSS_CLIENT_KEY=live_...
TOSS_SECRET_KEY=live_...
TOSS_WEBHOOK_PATH_TOKEN=at-least-32-random-characters
CORS_ALLOWED_ORIGINS=https://app.example.com,https://admin.example.com
PAYOUT_TRANSFER_PROVIDER=TOSS_PAYOUTS
PAYOUT_TRANSFER_ADAPTER_ENABLED=true
PAYOUT_TOSS_SECRET_KEY=live_...
PAYOUT_TOSS_SECURITY_KEY=64-hex-security-key-issued-by-toss
PAYOUT_TOSS_MODE=live
PAYOUT_ACCOUNT_ENCRYPTION_KEY=another-64-hex-key
MEDIA_STORAGE_PROVIDER=S3
MEDIA_S3_BUCKET=everysale-private-media
MEDIA_S3_REGION=ap-northeast-2
MEDIA_S3_ENCRYPTION=AES256
MEDIA_MALWARE_SCAN_PROVIDER=CLAMAV
MEDIA_CLAMAV_HOST=clamav.production.internal
MEDIA_CLAMAV_PORT=3310
```

Use `.env.prod.example` as the deployment-variable inventory. Do not load it as credentials. After injecting real values from the deployment secret manager, run `powershell.exe -NoProfile -ExecutionPolicy Bypass -File .\scripts\verify-production-env.ps1`; the preflight validates required values without printing secrets.

`GET /api/system/readiness` blocks production when DB, Redis, Kafka, or Temporal still point at localhost, when CORS allows wildcard/local/insecure HTTP origins, when mock auth is enabled, when Toss live keys or webhook token are missing/mismatched, when encrypted S3 marketplace media storage or malware scanning is missing, or when external auth/tenant isolation is not configured. The web client uses OIDC Authorization Code with PKCE; register the exact `{public-origin}/app/` redirect URI and allow the public SPA client to call the configured token endpoint from that origin.

Product images and authenticity evidence are stored in a private bucket. Evidence is served only through seller-authorized endpoints, while product images become public only after the listing reaches a public state. Production must not use local instance storage. Prefer workload identity or an instance role over long-lived `MEDIA_S3_ACCESS_KEY` credentials; use `MEDIA_S3_ENCRYPTION=AWS_KMS` with `MEDIA_S3_KMS_KEY_ID` when customer-managed keys are required. Production also requires ClamAV; uploads fail closed before object storage when the scanner is unavailable or reports malware.

The marketplace UI includes a persistent transaction inbox backed by `marketplace_notifications`. Payment completion, new orders, fulfillment, buyer confirmation, disputes, cancellations, auction offers, raffle offers, and offer expiry use idempotency keys so retries do not create duplicate alerts.

Seller listing lifecycle endpoints are:

```text
POST /api/c2c/listings/{listingId}/pause
POST /api/c2c/listings/{listingId}/resume
POST /api/c2c/listings/{listingId}/archive
```

Live auctions and raffles cannot be paused after participation begins. Fixed-price and drop sales can only be paused when no unexpired Toss checkout intent exists. Archiving is terminal and requires a draft, rejected, or paused listing.
## Toss Checkout API

Create a Toss payment intent:

```powershell
$body = @{
  productId = "SAGA-TEST-001"
  customerId = "CUST-1049"
  quantity = 1
  clientId = "web"
  idempotencyKey = [guid]::NewGuid().ToString()
  correlationId = "COR-demo"
  paymentInfo = @{
    amount = 100.00
    currency = "KRW"
    paymentMethod = "CREDIT_CARD"
  }
} | ConvertTo-Json -Depth 5

Invoke-RestMethod `
  -Method Post `
  -Uri http://localhost:8080/api/payments/toss/intents `
  -ContentType "application/json" `
  -Body $body
```

Confirm after Toss redirects with `paymentKey`, `orderId`, and `amount`:

```powershell
$confirm = @{
  intentId = "{intentId}"
  paymentKey = "{paymentKey}"
  orderId = "{orderId}"
  amount = 100.00
} | ConvertTo-Json

Invoke-RestMethod `
  -Method Post `
  -Uri http://localhost:8080/api/payments/toss/confirm `
  -ContentType "application/json" `
  -Body $confirm
```

Expected responses:

- `200 OK` with `status: SUCCESS` when the Temporal workflow completes within the synchronous wait window.
- `202 Accepted` with `status: PENDING` and `workflowId` when the workflow is still running.
- `202 Accepted` with `status: WAITING_FOR_DEPOSIT` and the account under `payment` when a virtual account was issued.
- `400 Bad Request` with `status: FAILED` when the Saga fails and compensation is attempted.
- `409 Conflict` for amount mismatch or Toss confirm conflicts.

Check a pending workflow:

```powershell
Invoke-RestMethod http://localhost:8080/api/reservations/workflows/{workflowId}
```

Toss webhook recovery endpoint:

```text
POST /api/payments/toss/webhooks/{TOSS_WEBHOOK_PATH_TOKEN}
```

The endpoint stores the raw event first and processes it idempotently. Supported payment events are `PAYMENT_STATUS_CHANGED`, `CANCEL_STATUS_CHANGED`, and `DEPOSIT_CALLBACK` (virtual account issue, deposit, and cancellation). Register all three in the Toss console. The payload is only a signal: the server looks the payment up at Toss before changing anything.

Validate the configured Toss test credentials without creating or approving a payment:

```powershell
powershell.exe -NoProfile -ExecutionPolicy Bypass -File .\scripts\verify-toss-sandbox.ps1
```

The script loads `.env` into the child process without printing values, requires `test_` keys, and performs only a lookup for a random nonexistent order ID.

### Virtual account (off by default)

`TOSS_VIRTUAL_ACCOUNT_ENABLED` (`payment.toss.virtual-account-enabled`) defaults to `false`. While it is off, every checkout-intent endpoint and `/api/reservations/complete` reject `VIRTUAL_ACCOUNT` with `400` before any stock or seat is held, and the storefront hides the option. The storefront reads `virtualAccountEnabled` from `GET /api/payments/health`. Accounts that were already issued keep being processed.

How it works when it is on:

- **Issue.** Every checkout holds stock and commits the authorization fence and the payment row before the Toss call that issues the account. If the response is lost, the payment is looked up, so the buyer still gets the account number. Confirm answers `202`, and the notification inbox keeps a link back to the account.
- **Due date.** Toss leaves an expired account in `WAITING_FOR_DEPOSIT` and sends no webhook, so the checkout workflow wakes up at the due date plus a grace period, cancels the account, looks the payment up again, and only then returns the stock, seat, or winner offer. A lookup that fails releases nothing.
- **Deposit.** The deposit webhook wakes the workflow, which creates the order. The webhook is retried until the order reflects the deposit.
- **Cancellation.** The buyer can cancel an unpaid account from the checkout banner. If the deposit arrived first, the order goes through instead.
- **Refund account.** A virtual account checkout needs `paymentInfo.refundAccount` (`bankCode`, `accountNumber`, `holderName`) and is rejected before any hold without it. The number is stored encrypted and sent as `refundReceiveAccount` with the cancellation. If Toss rejects the account, the refund stops as `FAILED` until the buyer corrects it with `PUT /api/payments/toss/orders/{orderId}/refund-account`.
- **Late deposit.** Money that arrives after the order was closed is refunded to the refund account. Closed accounts are looked up once more a day later, in case the webhook was lost.
- **Reversed deposit.** When Toss moves a payment from `DONE` back to `WAITING_FOR_DEPOSIT`, shipment, buyer confirmation, and payout stop until the money returns. If it does not return by the due date, an unshipped order is cancelled and restocked without a refund, and a shipped one becomes a dispute. A payout that was already sent is marked `RECOVERY_REQUIRED`.
- **Limits.** `WAITING_FOR_DEPOSIT` counts in the purchase limit, duplicate-checkout, seat-release, and listing-pause checks.
- **Method check.** The server reads the method the buyer actually used from Toss. A virtual account issued for a card intent, or one with a longer due date than allowed, is cancelled and never shown to the buyer.

| Setting | Default | Meaning |
| --- | --- | --- |
| `TOSS_VIRTUAL_ACCOUNT_ENABLED` | `false` | Accept virtual accounts |
| `TOSS_VIRTUAL_ACCOUNT_VALID_HOURS` | `24` | Hours to deposit. Stock stays held for this long |
| `TOSS_VIRTUAL_ACCOUNT_EXPIRY_GRACE_MINUTES` | `10` | Extra wait after the due date before the account is closed |

It also needs Temporal, the Toss webhook, Toss reconciliation, and `PAYOUT_ACCOUNT_ENCRYPTION_KEY` (64 hex characters; it encrypts refund accounts as well as seller payout accounts). `GET /api/system/readiness` reports a blocking `toss-virtual-account` failure in production when one is missing. Changing the key makes stored refund accounts unreadable; a refund then stops until the buyer enters the account again.

The automated tests use a local Toss stub. Before turning it on, check these once with Toss test keys, because the stub only follows our reading of the documentation:

- The Toss merchant contract covers virtual accounts and escrow. The payment window asks for escrow (`useEscrow` in `frontend/src/api.ts`); without that contract, remove the option. Ask Toss what escrow requires for shipping and digital tickets.
- Issue an account, deposit, and cancel from the Toss developer console. Confirm that all three `DEPOSIT_CALLBACK` events arrive.
- The issue response carries `virtualAccount.dueDate`. A value without an offset is read as KST. An account without a readable due date is cancelled.
- Cancelling an unpaid account answers `CANCELED` without `refundReceiveAccount`, and cancelling after the deposit without it is rejected.
- Refund a deposit to at least one bank whose Toss code differs from the three-digit code, such as KB (`004` → `06`).
- A wrong refund account is rejected with one of `INVALID_REFUND_ACCOUNT_INFO`, `INVALID_REFUND_ACCOUNT_NUMBER`, `INVALID_BANK`, `FAILED_CLOSED_ACCOUNT_REFUND`, or `FORBIDDEN_BANK_REFUND_REQUEST`. Any other code leaves the refund `UNKNOWN` for an operator.

## Lookup APIs

Useful read endpoints:

```text
GET /api/reservations/{reservationId}
GET /api/reservations/{reservationId}/complete
GET /api/reservations/customer/{customerId}/active?page=0&size=10
GET /api/reservations/customer/{customerId}/complete?page=0&size=10
GET /api/reservations/product/{productId}/stats
GET /api/reservations/system/status
GET /api/payments/{paymentId}
GET /api/payments/reservation/{reservationId}
GET /api/orders/{orderId}
GET /api/orders/customer/{customerId}?page=0&size=10
GET /api/system/health
GET /api/payments/health
```

## Marketplace APIs

EverySale marketplace read APIs expose public sale events backed by sellers, listings, products, and inventory:

```text
GET /api/marketplace/events?status=LIVE&saleType=RAFFLE&keyword=프린트&sort=startsAt
GET /api/marketplace/events/page?category=FASHION&saleType=DROP&keyword=가방&sort=startsAt&page=0&size=24
GET /api/marketplace/events/{eventId}
POST /api/marketplace/events/{eventId}/checkout/toss/intents
```

Supported sale types:

- `FIXED_PRICE`
- `DROP`
- `RAFFLE`
- `AUCTION`

`category` takes the listing codes the seller center uses: `FASHION`, `ELECTRONICS`, `HOME_LIVING`, `COLLECTIBLE`, `BEAUTY`, `CONCERT`.

In the default `DEMO` distribution mode the seed publishes a curated catalog of 26 listings from six demo sellers across those categories, alongside the original raffle, auction and seated ticket events. Product photos are free Unsplash photos stored under `src/main/resources/static/catalog/`; [docs/catalog-photo-credits.md](docs/catalog-photo-credits.md) lists each source. Demo brands and sellers are fictional. Expired fixed-price and drop events reopen on startup; raffles and auctions reopen only when nobody entered or bid, so a finished draw or settlement is never rewritten.
Public marketplace checkout creates a Toss intent first, opens the Toss payment window, then calls `POST /api/payments/toss/confirm`; confirm records the marketplace order ledger and seller payout for successful Saga responses.
Non-Toss marketplace checkout endpoints have been removed; all public checkout variants create a Toss intent first.

Admin refund path:

```text
POST /api/admin/payments/{paymentId}/refund
{
  "idempotencyKey": "refund-request-id",
  "reason": "customer requested cancellation"
}
```

Manual refunds are admin-only, idempotent by `(paymentId, idempotencyKey)`, recorded in the `refunds` ledger, and emitted through the outbox publisher.
Raffle draw, auction close, queue clear, and reconciliation endpoints are admin-only and audited.
Raffle flow:

```text
POST /api/marketplace/events/{eventId}/raffle/entries
GET /api/marketplace/events/{eventId}/raffle/status?customerId={customerId}
POST /api/marketplace/events/{eventId}/raffle/draw
POST /api/marketplace/events/{eventId}/raffle/winner-checkout/toss/intents
```

Raffle entry is free and idempotency is enforced by `(saleEventId, customerId)`. Payment is only allowed for selected winners through winner checkout.

Auction flow:

```text
POST /api/marketplace/events/{eventId}/bids
GET /api/marketplace/events/{eventId}/auction/status
GET /api/marketplace/events/{eventId}/auction/stream
POST /api/marketplace/events/{eventId}/auction/close
POST /api/marketplace/events/{eventId}/auction/winner-checkout/toss/intents
```

Auction bids are persisted in Postgres. Closing an auction creates an awaiting-payment settlement for the highest bidder, and successful winner checkout creates a `HELD` seller payout.

Marketplace order ledger and fulfillment APIs:

```text
GET /api/marketplace/customers/{customerId}/orders
GET /api/sellers/{sellerId}/orders
PATCH /api/sellers/{sellerId}/orders/{marketplaceOrderId}/fulfillment
```

Successful direct, raffle winner, and auction winner checkout responses create `marketplace_orders` rows. Paid orders become `READY_TO_FULFILL`; sellers can move them through `PROCESSING`, `SHIPPED`, and `DELIVERED`.

Seller payout APIs:

```text
GET /api/sellers/{sellerId}/payouts?status=HELD
POST /api/sellers/{sellerId}/payouts/{payoutId}/release
```

Every paid marketplace order creates one idempotent `HELD` seller payout using `MARKETPLACE_ORDER + marketplaceOrderId` as the source key. The current platform fee policy is 10%.

Seller console APIs create marketplace-ready inventory, listings, and sale events:

```text
POST /api/sellers
GET /api/sellers/{sellerId}
POST /api/sellers/{sellerId}/listings
GET /api/sellers/{sellerId}/listings
POST /api/sellers/{sellerId}/listings/{listingId}/sale-events
POST /api/sellers/{sellerId}/sale-events/{eventId}/publish
```

New listings start as `PENDING_REVIEW`. They are visible in the seller console but are not exposed in the public marketplace feed until approved.

Marketplace moderation APIs:

```text
GET /api/sellers/moderation/listings?status=PENDING_REVIEW
POST /api/sellers/moderation/listings/{listingId}/approve
POST /api/sellers/moderation/listings/{listingId}/reject
```

The desktop partner console uses the seeded seller `SELLER-EVERYSALE-CURATED` until full seller authentication is connected.

## Booking API v1

`/api/v1` is a separate API for merchants that sell time slots through AI agents, and `/mcp` offers the same bookings as MCP tools. Both are authenticated only by API keys, which fix the tenant, the key kind (`SERVER` or `AGENT`) and the scopes; marketplace logins do not work there and API keys do not work anywhere else. On the "예약 관리" (bookings) screen of the web app administrators (`ADMIN`) and booking managers (`BOOKING_MANAGER`) see who booked each slot, approve or reject cancellation requests, register and change offerings and slots, and issue and revoke keys. The screen uses `/api/admin/bookings`, `/api/admin/offerings`, `/api/admin/slots` and `/api/admin/api-keys`. `BOOKING_MANAGER` opens only these addresses, for the tenant in the sign-in token; give it to a merchant instead of `ADMIN`, which also opens the marketplace operations, refunds and seller review. Roles come from the OIDC token ([details](docs/distribution-readiness.md)), not from EverySale. Administrators can register other merchants on the "사업자" (merchants) tab (`/api/admin/merchants`): their API keys work on the same deployment and their booking managers see only their own bookings, never the marketplace. There is still one payment account per deployment, so registered merchants can only take free bookings for now. The header button shows how many requests wait; no email or text message is sent. Implemented so far: registering and searching offerings and slots, holding, listing, releasing and expiring bookings, payment links, and cancelling confirmed bookings with a full refund. A person pays on the hosted page at `/pay/{token}`; paid bookings need Temporal to be enabled. An `AGENT` key can only request a cancellation; the refund starts when an administrator, a booking manager or a key with `cancellations:approve` approves it.

`/mcp` is a stateless MCP server with six tools: `search_slots`, `create_booking`, `create_checkout_link`, `get_booking`, `release_booking` and `request_cancellation`. It accepts MCP 2026-07-28 and the earlier versions from 2025-03-26 to 2025-11-25. Connect an agent with the server's `/mcp` address and the header `Authorization: Bearer <API key>`. Repeating `create_booking` for the same customer, slot, quantity and price returns the hold already in progress, and `request_cancellation` always waits for approval on that screen or through the REST API, whichever key is used.

Each key is limited in calls per minute (REST requests and MCP tool calls together) and in bookings held but not yet paid at the same time. The defaults depend on the key kind:

```text
app.api-key-limits.server.calls-per-minute
                                 API_KEY_SERVER_CALLS_PER_MINUTE   default 1200
app.api-key-limits.server.unpaid-bookings
                                 API_KEY_SERVER_UNPAID_BOOKINGS    default 200
app.api-key-limits.agent.calls-per-minute
                                 API_KEY_AGENT_CALLS_PER_MINUTE    default 300
app.api-key-limits.agent.unpaid-bookings
                                 API_KEY_AGENT_UNPAID_BOOKINGS     default 20
```

The limits cap how much one key can hold at once, not whether it can fill a small slot: with the defaults, one agent key can still hold every place in a class of 10 until you revoke it. Lower `API_KEY_AGENT_UNPAID_BOOKINGS` if your slots are small before giving a key to an agent you do not run.

See the [design and stage plan](docs/api/v1/design.md), the [OpenAPI contract](docs/api/v1/openapi.yaml) and the [MCP tools](docs/api/v1/mcp-tools.json).

## Tests

Fast compile check:

```powershell
.\gradlew.bat compileJava compileTestJava --no-daemon
```

Unit test suite (excludes Docker-backed and Toss-sandbox tests by tag):

```powershell
.\gradlew.bat test --no-daemon
```

Docker-backed integration suite:

```powershell
.\gradlew.bat integrationTest --no-daemon --no-problems-report
```

The integration gate starts PostgreSQL, Redis, Kafka, Temporal, and a Toss-compatible HTTP stub for the commercial checkout lifecycle. It fails when Docker is unavailable or when every integration test is skipped; a green task therefore means that at least one Docker scenario actually ran.

Coverage report, merging unit and integration execution data:

```powershell
.\gradlew.bat test integrationTest jacocoTestReport --no-daemon
```

The report is written to `build_sim_new/reports/jacoco/test/html/index.html`. Merging both execution files yields 68.8% instruction and 54.3% branch coverage; unit tests alone are 52.1% / 42.7%, so the Docker-backed suites carry a real share of it (measured 2026-10-25: 405 unit and 48 integration cases).

CI enforces a ratchet below the measured figure:

```powershell
.\gradlew.bat jacocoTestCoverageVerification --no-daemon
```

The integration suite uses Testcontainers PostgreSQL 16 and Redis. It verifies Flyway migrations, reservation compensation, 50 concurrent auction bids, 30 duplicate raffle entries, 100 distinct raffle entries, and 100 concurrent queue joins. Both suites run in CI: the unit suite and the integration suite execute on an `ubuntu-latest` job, because Testcontainers requires Linux containers that the Windows distribution job cannot start.

## Distribution Quality Gate

EverySale release candidates should pass the local distribution gate before packaging or handoff:

```powershell
.\scripts\verify-distribution.ps1
```

If Windows execution policy blocks direct script execution:

```powershell
powershell.exe -NoProfile -ExecutionPolicy Bypass -File .\scripts\verify-distribution.ps1
```

This gate verifies Java 17+, Gradle compile, focused quality tests, EverySale branding/encoding regressions, and the Electron Windows package output at:

```text
desktop-app\dist\EverySale-win32-x64\EverySale.exe
```

Docker/Testcontainers-backed scenarios are separated from the default unit test gate:

```powershell
powershell.exe -NoProfile -ExecutionPolicy Bypass -File .\scripts\verify-integration.ps1
```

Docker Desktop must be running. The suite starts isolated PostgreSQL and Redis containers and does not reuse the local application database.

If an older local Docker volume reports the known V19 checksum mismatch, run the guarded dry-run first. The apply mode creates a custom-format PostgreSQL backup before changing the local index and the single V19 history row:

```powershell
powershell.exe -NoProfile -ExecutionPolicy Bypass -File .\scripts\repair-local-flyway-v19.ps1
powershell.exe -NoProfile -ExecutionPolicy Bypass -File .\scripts\repair-local-flyway-v19.ps1 -Apply
```

C2C seller onboarding, review, listing publication, Toss intent creation, and operations audit can be exercised against a running local server:

```powershell
powershell.exe -NoProfile -ExecutionPolicy Bypass -File .\scripts\verify-c2c-commercial-smoke.ps1
powershell.exe -NoProfile -ExecutionPolicy Bypass -File .\scripts\verify-c2c-commercial-smoke.ps1 -SaleType DROP
```

The smoke script always uses distinct seller and buyer identities. `FIXED_PRICE` and `DROP` also create a Toss test payment intent; `AUCTION` and `RAFFLE` validate publication and operations readiness before their winner flow is exercised in the UI scenario.

See [docs/c2c-commercial-e2e.md](docs/c2c-commercial-e2e.md) for the two-browser auction/raffle scenarios and final success criteria.

Operational readiness is also exposed by:

```text
GET /api/system/readiness
```

See [docs/distribution-readiness.md](docs/distribution-readiness.md) for B2B SaaS release criteria, tenant headers, production mode settings, and manual QA.

## Load Test

The historical JMeter scenario targets the internal-only `POST /api/reservations/complete` endpoint and is not a production release gate. Production payment load tests must use the Toss intent/confirm flow and poll workflow status when confirm returns `202 PENDING`.

Accepted final load-test outcomes:

- `200 SUCCESS`
- `202 PENDING` only after workflow polling later resolves to `SUCCESS`

Run:

```powershell
load-test\scripts\run-load-test.bat
python analysis\analyze_temporal_performance.py load-test\results\{timestamp}\results.jtl
```

Use Temporal UI to inspect workflow duration and activity retries. Use the `outbox_events` table to inspect event publication latency, retry state, and failed events.

## Product Search

Keyword search runs against Elasticsearch when it is enabled, and falls back to the original SQL `LIKE` query otherwise.

```text
app.search.enabled          SEARCH_INDEX_ENABLED   default false
spring.elasticsearch.uris   ELASTICSEARCH_URIS     http://localhost:9200
```

The index holds only searchable text — title, description, seller name, brand, tags. Price, stock, and status stay out of it on purpose: an index is always slightly behind, and reading those from it would show a sold-out item as available. Search picks candidate ids; the database fills in everything the card renders and re-applies the public-visibility conditions, so a stale index cannot surface an item whose sale has ended.

`SaleEventSearchIndexJob` reindexes published events on a fixed delay rather than hooking every write path. The catalog is small, and because volatile fields are not indexed, a lagging index only delays when a new listing becomes findable.

Every index call swallows its own failures and reports "unavailable" rather than throwing. `SaleEventSearchFallbackTest` pins the resulting behaviour, including the distinction that matters most: an empty result means nothing matched, while an unavailable index means fall back to the database. Collapsing those two would make an Elasticsearch outage look like an empty catalog.

## Distributed Tracing

One checkout spans an HTTP request, a Temporal Saga, Redis inventory scripts, Postgres writes, and Kafka publication. The existing `X-Correlation-Id` ties log lines together but says nothing about where the time went, so the application also emits OpenTelemetry spans over OTLP.

```text
management.tracing.export.enabled
                                 TRACING_ENABLED         default true
management.tracing.sampling.probability
                                 TRACING_SAMPLE_RATE     1.0 local, 0.1 in prod
management.opentelemetry.tracing.export.otlp.endpoint
                                 OTLP_TRACES_ENDPOINT    http://localhost:4318/v1/traces
management.otlp.metrics.export.enabled
                                 OTLP_METRICS_ENABLED    default false
```

Metrics are not pushed over OTLP. Prometheus scrapes `/actuator/prometheus`, while the OpenTelemetry starter would otherwise push metrics to `localhost:4318` every minute and log a failure whenever no collector accepts them. Enable `OTLP_METRICS_ENABLED` only together with `management.otlp.metrics.export.url` pointing at a collector that takes metrics; Jaeger takes traces only.

`docker compose up -d` starts Jaeger; open `http://localhost:16686` and pick the `payment` service. Spans cover inbound HTTP, the security filter chain, scheduled jobs, outbound HTTP through both `RestTemplate` beans, Kafka publish/consume, and the Temporal Saga down to each activity.

A failed checkout looks like this in the trace view, compensation included:

```text
http post /api/reservations/complete
  secured request
    StartWorkflow:CompleteReservationWorkflow
      RunWorkflow:CompleteReservationWorkflow
        ReserveInventory
        CreateOrder
        ProcessPayment          <- fails here
        VerifyPaymentStatus
        CancelOrder             <- compensation
        CancelReservation       <- compensation
        BuildFailureResponse
```

Temporal exposes its instrumentation through the OpenTracing API, so `OpenTracingShim` bridges it to OpenTelemetry. Interceptors are registered on **both** the client and the worker: the span context travels in Temporal headers when the workflow starts, so instrumenting only one side leaves the workflow as an orphan trace.

Both `RestTemplate` beans are built through `RestTemplateBuilder`. Constructing one with `new RestTemplate(...)` skips Spring Boot's observation wiring, which would silently drop the outbound Toss and payout calls from every trace — exactly the hops where external latency turns into user-visible wait.

Log lines carry `[trace:{traceId}/{spanId}]` alongside the correlation id, so a log line found in production can be opened directly in the trace view. `TracingLogCorrelationTest` pins that propagation; without it the pattern would keep rendering while the values quietly became `n/a`.

Production samples 10% by default. Tracing every payment makes the collector and the application pay for data nobody reads; raise `TRACING_SAMPLE_RATE` when investigating a specific incident.

Not yet instrumented: Redis command spans. Inventory Lua scripts appear inside the enclosing activity rather than as their own spans, which is usually enough because the activity boundary already isolates them.

`TemporalTracingConfig` deliberately avoids `@ConditionalOnBean`. A user `@Configuration` is evaluated before auto-configuration registers the `OpenTelemetry` bean, so the condition would always be false, the configuration would drop out silently, and the application would start clean with only the workflow spans missing.

## Operational Notes

- The application clock is UTC. `UtcTimeZoneInitializer` pins the JVM default time zone before the Spring context starts (main, SpringBootTest and test child processes alike), Gradle test JVMs run with `user.timezone=UTC`, and API responses write `LocalDateTime` values with a trailing `Z`. Notification text shows deadlines in KST.
- `TOSS_PAYMENTS` is the default payment gateway; local mock beans are disabled unless explicitly enabled for tests.
- Public direct complete and legacy payment APIs are disabled by default.
- Security is deny-by-default for API routes that are not explicitly public; public routes are limited to static pages, health/readiness, and public marketplace/event reads.
- Authorization denials and sensitive admin actions are recorded in `security_audit_events`; production readiness blocks startup if `app.audit.enabled=false`.
- CORS is explicit allowlist based; production readiness blocks wildcard, localhost, unresolved, or plain HTTP origins.
- Mock authentication is off by default because it trusts identity headers. `scripts/run-local.ps1` and the desktop app turn it on for a local run (`APP_SECURITY_MOCK_AUTH_ENABLED=true`), and even then it applies only to requests made directly from the same computer: another machine, a reverse proxy or a tunnel gets `401` and has to sign in. It grants `CUSTOMER` by default; the `.env.example` value `APP_SECURITY_MOCK_AUTH_DEFAULT_ROLES=CUSTOMER,ADMIN` also opens the operations console, and `X-EverySale-Roles: ADMIN` does the same for a single API call. If you start the server with `gradlew bootRun` directly, set these variables yourself.
- Local account tokens are signed with `LOCAL_AUTH_JWT_SECRET`. Without it each process generates a random key, so sign-ins end on restart and are not shared between instances. Set at least 32 bytes to keep them.
- Production must use `spring.profiles.active=prod` with external JWT/OIDC auth and `OIDC_ISSUER_URI`. Readiness blocks production when mock auth is enabled.
- The former simulation runner and static demo-auth API have been removed. Local identity headers are accepted only while the development mock-auth filter is enabled.
- Order, payment, reservation, workflow, Toss intent, queue, seat, seller, and admin APIs perform ownership or role checks server-side; do not rely on client-provided `customerId` alone.
- Inventory counters are maintained in Redis and mirrored in Postgres.
- `app.inventory.reconciliation.enabled=true` enables scheduled mismatch detection between Redis and Postgres.
- `app.outbox.enabled=true` enables scheduled outbox publishing to Kafka.
- Production enables Redis Pub/Sub broadcast for marketplace SSE so auction and raffle updates cross application instances.
- Local payout transfer uses `TOSS_PAYOUTS_SANDBOX`, which simulates Toss inside the application and never moves money; `LEDGER_ONLY` only writes the ledger. Set `PAYOUT_TRANSFER_PROVIDER=TOSS_PAYOUTS` with `PAYOUT_TRANSFER_ADAPTER_ENABLED=true`, `PAYOUT_TOSS_SECRET_KEY` and `PAYOUT_TOSS_SECURITY_KEY` to activate the real transfer adapter; the two gateway beans are mutually exclusive by property value. Production readiness blocks while the stub is still active, and also blocks `TOSS_PAYOUTS` until the contract evidence is complete and the adapter declares it verified — it currently does not; see [payout provider contract check](docs/payout-provider-contract.md).
- The payout adapter treats only Toss's explicit validation rejections as a terminal `FAILED`; every other error and network timeouts are `UNKNOWN`. `UNKNOWN` never triggers a second transfer — the coordinator resolves it through a provider status lookup using the original idempotency key (`seller-payout:{payoutId}`). An operator can resend a `FAILED` transfer from the admin queue, under a new key and only after the provider confirms that the old one moved no money. Misclassifying an indeterminate result as failed is what would send the money twice.
- Payout transfers use a dedicated HTTP client with a longer read timeout than the shared one, because a timeout on a bank transfer means "result unknown" rather than "failed".
- Production also requires the seller payout reconciliation worker. Stale `PROCESSING` or `UNKNOWN` transfers are resolved through provider status lookup with the original idempotency key; they are never submitted as a second transfer.
- The first commercial deployment uses `SINGLE_TENANT` mode. `EVERYSALE_TENANT_ID` pins anonymous storefront traffic and authenticated JWT tenant claims to one marketplace; spoofed tenant headers are rejected. Merchants that an administrator registers can take bookings on the same deployment but never reach the marketplace. `MULTI_TENANT_RLS` remains blocked until database row-level security is explicitly implemented and enabled.
- `app.kafka.listeners.payment-events.enabled=false` keeps the sample payment-event listener disabled by default.
