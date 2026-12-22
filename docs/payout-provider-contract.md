# 지급대행 공급자 계약 (`TossPayments v2 Payouts & Sellers`)

이 문서는 에브리세일 플랫폼의 실제 정산/지급대행 연동(`TossPayoutsSellerPayoutTransferGateway`, `TossPayoutsSellerOnboardingGateway`, `TossPayoutsSandboxGateway`)과 환경별 안전 게이트 계약을 정의한다.

## 1. 운영 어댑터 계약 (`app.payout.transfer.provider=TOSS_PAYOUTS`)

| 항목 | 운영 계약 (`Toss Payments v2`) | 구현 클래스 |
| --- | --- | --- |
| 셀러 등록/KYC 조회 | `POST /v2/sellers`, `GET /v2/sellers/{id}` | `TossPayoutsSellerOnboardingGateway` |
| 정산 지급 요청 | `POST /v2/payouts` (최대 100건 배열, `refPayoutId`, `destination`, `scheduleType`, `payoutDate`, `amount`, `transactionDescription`) | `TossPayoutsSellerPayoutTransferGateway` |
| 정산 단건/기간 조회 | `GET /v2/payouts/{id}` 및 `GET /v2/payouts?payoutDateGte=...&payoutDateLte=...` | `TossPayoutsSellerPayoutTransferGateway` |
| 본문 보안 모드 | `Content-Type: text/plain`, `TossPayments-api-security-mode: ENCRYPTION`, JWE `alg=dir` / `enc=A256GCM` (`iat`, `nonce`) | `TossPayoutJweCodec` |
| 웹훅 이벤트 | `PAYMENT_STATUS_CHANGED`, `CANCEL_STATUS_CHANGED`, `DEPOSIT_CALLBACK`, `payout.changed`, `seller.changed` | `TossWebhookService` |

- `TossPayoutsSellerPayoutTransferGateway.providerContractVerified()` 는 `app.payout.transfer.toss.secret-key` 와 64-hex `app.payout.transfer.toss.security-key` 가 모두 설정된 경우에만 `true` 를 반환한다.
- 비동기 지급 응답(`REQUESTED`, `IN_PROGRESS`)은 `PayoutTransferStatus.PROCESSING` 으로 기록되며, `payout.changed` 웹훅 또는 `SellerPayoutTransferReconciliationJob` 이 `COMPLETED` 영수증을 검증한 뒤 `RELEASED` 로 종결한다.

## 2. 로컬 개발 샌드박스 (`app.payout.transfer.provider=TOSS_PAYOUTS_SANDBOX`)

- 로컬 개발 기본값은 `TOSS_PAYOUTS_SANDBOX` (`TossPayoutsSandboxGateway`) 이며, 실제 JWE (`dir/A256GCM`) 암복호화 왕복 및 비동기 상태 전이(`APPROVAL_REQUIRED -> APPROVED`, `REQUESTED -> IN_PROGRESS -> COMPLETED`)를 로컬에서 재현한다.
- `TossPayoutsSandboxGateway.providerContractVerified()` 는 항상 `false` 이므로, 운영 프로파일(`application-prod.yml`)이나 배포 준비도 점검(`DistributionReadinessService`)에서는 절대 통과할 수 없다.
