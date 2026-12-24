# EverySale Distribution Readiness

This document defines the release gate for running EverySale as a production-style payment and reservation platform instead of a local demo.

## Distribution Modes

`app.distribution.mode` controls how strict readiness checks are.

- `DEMO`: local development and portfolio demos. Local Docker infrastructure and mock auth may be used, but readiness should report warnings.
- `PILOT`: limited partner validation. External auth, real payment gateway keys, observability, and non-local infrastructure are strongly recommended.
- `PRODUCTION`: commercial mode. Local infrastructure, mock auth, demo auth, legacy checkout paths, gateway fallback, and missing tenant isolation are blockers.

The production profile sets:

```yaml
spring:
  profiles:
    active: prod
app:
  distribution:
    mode: PRODUCTION
    fail-fast-on-blockers: true
    require-real-payment-gateway: true
    require-external-auth: true
    require-tenant-isolation: true
  tenancy:
    require-tenant-header: true
  security:
    mock-auth:
      enabled: false
    external-auth:
      enabled: true
  media:
    storage-provider: S3
    validate-on-startup: true
payment:
  default-gateway: TOSS_PAYMENTS
  allow-gateway-fallback: false
  legacy-api:
    enabled: false
  toss:
    webhook:
      enabled: true
      path-token: ${TOSS_WEBHOOK_PATH_TOKEN}
```

## Required Production Environment

The `prod` profile intentionally requires explicit external endpoints and credentials.

```text
DATABASE_URL=jdbc:postgresql://db.example.com:5432/payment
DATABASE_USERNAME=payment_app
DATABASE_PASSWORD=...
REDIS_HOST=redis.example.com
REDIS_PORT=6379
REDIS_PASSWORD=...
KAFKA_BOOTSTRAP_SERVERS=kafka-1.example.com:9092,kafka-2.example.com:9092
TEMPORAL_TARGET=temporal.example.com:7233
TEMPORAL_NAMESPACE=payment
TEMPORAL_TASK_QUEUE=payment-reservation-task-queue
OIDC_ISSUER_URI=https://idp.example.com/realms/everysale
OIDC_AUDIENCE=everysale-api
OIDC_AUTHORIZATION_URI=https://idp.example.com/realms/everysale/protocol/openid-connect/auth
OIDC_TOKEN_URI=https://idp.example.com/realms/everysale/protocol/openid-connect/token
OIDC_CLIENT_ID=everysale-web
TOSS_CLIENT_KEY=live_...
TOSS_SECRET_KEY=live_...
TOSS_WEBHOOK_PATH_TOKEN=at-least-32-random-characters
CORS_ALLOWED_ORIGINS=https://app.example.com,https://admin.example.com
EVERYSALE_TENANT_ID=everysale
DEFAULT_PARTNER_ID=...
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

`EVERYSALE_TENANT_ID` replaced the earlier `DEFAULT_TENANT_ID`. It pins anonymous storefront traffic and authenticated JWT tenant claims to one marketplace in `SINGLE_TENANT` mode, and spoofed tenant headers are rejected.

The browser uses OIDC Authorization Code with PKCE. Register the exact `https://your-market-domain/app/` redirect URI for `OIDC_CLIENT_ID`, allow that origin on the IdP token endpoint, and issue access tokens containing the configured audience and EverySale identity claims.

Roles also come from the access token (`roles`, `groups`, `realm_access.roles` or the audience's `resource_access` entry); EverySale has no screen for granting them. Every token needs `tenant_id` equal to `EVERYSALE_TENANT_ID`, except those of other merchants' booking staff (below). `ADMIN` opens the operations console and everything else. Give a merchant's booking staff `BOOKING_MANAGER` instead: it opens only the "예약 관리" (bookings) screen — bookings, cancellations, offerings, time slots and API keys — for the tenant in the token. When you remove the role, also revoke the API keys that person issued.

To take bookings for another merchant on the same deployment, sign in as `ADMIN` and register it under "예약 관리" > "사업자", then issue its staff tokens with that `tenant_id` and `BOOKING_MANAGER`. Leave out partner claims (`partner_id`, `pid`, `merchant_id`): a value that differs from the deployment's partner is rejected. These accounts reach only the bookings screen of their own merchant, even if the token also carries `ADMIN`. Suspending the merchant blocks its API keys and logins from the next request. Registered merchants can only take free bookings, because the deployment has a single Toss account.

Payout transfer variables activate the real seller payout adapter. While `PAYOUT_TRANSFER_PROVIDER` is unset or `LEDGER_ONLY`, the stub only writes the ledger and never moves money, and production readiness blocks. With `TOSS_PAYOUTS`, readiness also requires a live payout secret key, the 64-hex Toss security key and `PAYOUT_TOSS_MODE=live`, because a test key can report a payout as completed without moving money. `PAYOUT_ACCOUNT_ENCRYPTION_KEY` encrypts stored seller account numbers and must differ from the Toss security key. Add newly announced holidays to `PAYOUT_EXTRA_HOLIDAYS`.

Marketplace media variables activate private S3-compatible object storage for product images and authenticity evidence. Production startup validates bucket and ClamAV connectivity, blocks local-disk storage, and rejects uploads when malware scanning cannot return a clean result. Leave static media credentials empty when the deployment platform provides workload identity. `AWS_KMS` encryption additionally requires `MEDIA_S3_KMS_KEY_ID`.

Optional Kafka security variables:

```text
KAFKA_SECURITY_PROTOCOL=SASL_SSL
KAFKA_SASL_MECHANISM=PLAIN
KAFKA_SASL_JAAS_CONFIG=...
```

## Readiness API

Check readiness before release:

```text
GET /api/system/readiness
```

Statuses:

- `READY`: no blocking issue and no warning.
- `ATTENTION_REQUIRED`: warnings exist, but release is not blocked in the current mode.
- `BLOCKED`: at least one blocking issue exists. In production this should be treated as a failed release gate.

Production blockers include:

- Redis connectivity failure.
- Temporal workflow path disabled.
- Outbox publisher disabled.
- Legacy WAL path enabled.
- Java version below the required version.
- Missing or mismatched Toss live keys.
- Local or incomplete marketplace media storage configuration.
- Disabled or incomplete marketplace malware scanning.
- Toss webhook disabled or missing a strong path token.
- Public direct `/api/reservations/complete` enabled.
- Direct inventory reservation or reservation cancellation API enabled.
- Legacy payment or marketplace checkout APIs enabled.
- Demo auth API enabled.
- Mock authentication filter enabled.
- Security audit trail disabled.
- Payment gateway fallback enabled.
- External auth disabled or missing OIDC issuer/JWK configuration.
- Missing or insecure frontend OIDC Authorization Code with PKCE settings.
- Tenant header isolation disabled.
- DB, Redis, Kafka, or Temporal endpoint missing, unresolved, or pointing at localhost.
- CORS allowlist containing `*`, localhost, unresolved placeholders, or plain `http://` origins.
- Release channel still marked as local.

## API Contract

Production requests should include tenant and trace headers:

```text
X-Tenant-Id: partner-company
X-Partner-Id: commerce-team
X-Correlation-Id: request-or-trace-id
```

`app.tenancy.require-tenant-header=true` rejects missing tenant headers in production.

## Manual QA Checklist

- Start the app with `spring.profiles.active=prod` and production-like env vars.
- Confirm `/api/system/readiness` returns `READY` or intentionally reviewed `ATTENTION_REQUIRED` outside production.
- Confirm `POST /api/payments/toss/intents` creates an intent with server-side price validation.
- Complete Toss redirect and call `POST /api/payments/toss/confirm`.
- Send a Toss payment status webhook to `POST /api/payments/toss/webhooks/{TOSS_WEBHOOK_PATH_TOKEN}` and confirm duplicate delivery is idempotent.
- Confirm Temporal workflow status via `GET /api/reservations/workflows/{workflowId}`.
- Confirm order, payment, reservation, refund, and outbox rows are written to Postgres.
- Confirm sensitive admin actions write rows to `security_audit_events`.
- Confirm raffle draw, auction close, queue clear, reconciliation, and refund APIs require admin role.
- Confirm a non-owner customer cannot read another customer's order, payment, reservation, workflow, Toss intent, seat, or queue state.
- Confirm outbox events progress through `PENDING`, `IN_PROGRESS`, and `PUBLISHED`, or retry to `FAILED` after max attempts.

## Automated Verification

Run the fast release gate before packaging:

```powershell
powershell.exe -NoProfile -ExecutionPolicy Bypass -File .\scripts\verify-distribution.ps1
```

Run Docker-backed integration scenarios separately when Docker Desktop is available:

```powershell
powershell.exe -NoProfile -ExecutionPolicy Bypass -File .\scripts\verify-integration.ps1
```

## Remaining Platform Work

These items are outside the current local code gate but required for a real production rollout:

- Managed secret storage and key rotation.
- TLS termination, WAF/rate-limit policy, and strict CORS for public domains.
- Centralized metrics, logs, traces, alerts, and SLO dashboards.
- Database backup/restore drills and migration rollback procedures.
- Redis persistence/HA policy and reconciliation runbook.
- Kafka dead-letter topic monitoring and replay runbook.
- Formal PCI/privacy review for payment metadata and audit logs.
- Object-storage retention and evidence access-retention policy; malware signature updates and scanner capacity still require an operations runbook.
