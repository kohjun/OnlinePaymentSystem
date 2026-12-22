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

- `TossPayoutsSellerPayoutTransferGateway.providerContractVerified()` 는 항상 `false` 를 반환한다. 키가 모두 설정되어도 토스 계약과 테스트 환경 증빙이 없으면 배포 준비도 점검이 상용 지급을 막는다. 아래 3절의 조건을 모두 채운 변경에서만 `true` 로 바꾼다.
- 비동기 지급 응답(`REQUESTED`, `IN_PROGRESS`)은 `PayoutTransferStatus.PROCESSING` 으로 기록되며, `payout.changed` 웹훅을 받았을 때 또는 `SellerPayoutTransferReconciliationJob` 이 제공자에게 다시 조회해 `COMPLETED` 영수증을 검증한 뒤 `RELEASED` 로 종결한다.
- `payout.changed`, `seller.changed` 본문은 대상을 찾는 신호로만 쓴다. 상태·금액·ID는 `GET /v2/payouts`, `GET /v2/sellers/{id}` 조회 결과만 저장하고, 조회가 실패하거나 결과가 불확실하면 이벤트를 재시도 대상으로 남긴다.
- 셀러 등록에는 판매자가 입력한 계좌번호만 쓴다. 저장된 번호가 없거나 복호화할 수 없으면 승인·동기화를 거절하고 다시 입력받는다.

## 2. 로컬 개발 샌드박스 (`app.payout.transfer.provider=TOSS_PAYOUTS_SANDBOX`)

- 로컬 개발 기본값은 `TOSS_PAYOUTS_SANDBOX` (`TossPayoutsSandboxGateway`) 이며, 실제 JWE (`dir/A256GCM`) 암복호화 왕복 및 비동기 상태 전이(`APPROVAL_REQUIRED -> APPROVED`, `REQUESTED -> IN_PROGRESS -> COMPLETED`)를 로컬에서 재현한다.
- `TossPayoutsSandboxGateway.providerContractVerified()` 는 항상 `false` 이므로, 운영 프로파일(`application-prod.yml`)이나 배포 준비도 점검(`DistributionReadinessService`)에서는 절대 통과할 수 없다.

## 3. 운영에서 켜기 전에 필요한 것

아래 항목을 모두 끝낸 같은 변경에서 `providerContractVerified()` 를 `true` 로 바꾼다. 근거 문서는 [지급대행 연동 가이드](https://docs.tosspayments.com/guides/v2/payouts)와 [API 레퍼런스](https://docs.tosspayments.com/reference/additional#지급대행)다.

계약과 증빙

1. 토스 지급대행 계약과 API 보안 키 발급. 수납용 시크릿 키와 분리해서 관리한다.
2. 토스 테스트 환경에서 셀러 등록부터 지급 완료·실패·조회·웹훅까지 확인한 기록. 테스트 셀러는 유효한 사업자등록번호를 가진 `CORPORATE` 여야 하고, 라이브 요청에는 수수료가 부과된다.
3. 같은 `refPayoutId` 를 다시 보냈을 때와 `Idempotency-Key: seller-payout:{payoutId}` 헤더의 동작에 대한 토스의 서면 확인. 가이드는 중복 지급을 막으려면 멱등키 헤더를 보내고 오류 뒤에도 바꾸지 말라고 안내한다.

지급 전 확인

4. 제공자 셀러 상태가 `APPROVED` 이거나 한도(주 1천만 원 미만) 안의 `PARTIALLY_APPROVED` 이고 제공자 셀러 ID가 있을 때만 지급을 요청한다. 지금은 내부 검수 상태(`VERIFIED`)만 확인하며, 셀러 ID가 없으면 `accountRef` 를 `destination` 으로 보낸다.
5. `payoutDate` 를 지급 요청 시점에 미래 영업일로 계산한다. 토스는 과거 날짜·주말·공휴일을 거절하는데, 지금은 결제 시점에 정한 날짜를 그대로 보낸다. `EXPRESS` 를 쓰려면 영업일 08:00~15:00 제한도 지켜야 한다.
6. `transactionDescription` 을 7자 이하로 줄인다. 지금은 `EverySale 정산 (주문 ID)` 를 보낸다.
7. 원 단위 반올림을 적용하기 전에 만들어져 `net_amount` 에 소수점이 남은 정산 건을 정리한다.

실패와 복구

8. 토스가 검증 오류로 명확히 거절한 지급을 다시 요청하는 방법. 지금은 송금 기록이 한 번 생기면 조회만 하고 다시 보내지 않는다.
9. 기간 조회의 페이지 처리와 조회 기간. 지금은 오늘 기준 7일 전부터 14일 뒤까지 첫 100건만 보므로, 송금 건의 지급일을 기준으로 끝 페이지까지 찾아야 한다.
10. `DELETED`, `REJECTED` 지급 상태의 처리. 지금은 `UNKNOWN` 으로 남아 계속 조회한다.

셀러 계좌

11. 계좌가 바뀌면 새 `refSellerId` 로 등록한다. 토스는 한 번 쓴 값을 삭제 뒤에도 다시 받지 않는데, 지금은 셀러마다 값이 고정되어 있다.
12. 저장된 계좌번호의 암호화 키를 토스 보안 키와 분리한다. 지금은 토스 보안 키를 교체하면 아직 등록하지 않은 계좌번호를 읽을 수 없어 다시 입력받아야 한다.

배포 설정

13. `PAYOUT_TOSS_SECURITY_KEY` 를 `.env.prod.example` 과 `scripts/verify-production-env.ps1` 에서 안내·검사한다. `.env.prod.example` 에는 추가했고, 스크립트 검사(64자리 16진수)는 남아 있다.
14. 운영에서 지급대행 키가 라이브 키(`live_`)이고 `PAYOUT_TOSS_MODE=live` 인지 준비도 점검에서 확인한다. 테스트 키로는 돈이 움직이지 않아도 `COMPLETED` 가 돌아올 수 있다.
