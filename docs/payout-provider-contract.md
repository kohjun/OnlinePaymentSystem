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

### 송금을 시작하는 조건

`PayoutTransferClaimWriter` 가 계좌 → 주문 → 정산 순서로 잠근 트랜잭션 안에서 `PayoutSubmissionPolicy` 로 확인한다. 하나라도 어긋나면 송금 기록을 만들지 않고 HTTP 409와 아래 코드로 답한다.

| 조건 | 어긋났을 때 |
| --- | --- |
| 제공자 셀러 ID가 있다. `accountRef` 를 대신 보내지 않는다 | `PAYOUT_SELLER_NOT_REGISTERED` |
| 셀러 상태가 `APPROVED` 또는 `PARTIALLY_APPROVED` 다 | `PAYOUT_SELLER_NOT_APPROVED` |
| `PARTIALLY_APPROVED` 셀러는 최근 7일에 보냈거나 보내는 중인 금액까지 더해 1천만 원 미만이다 | `PAYOUT_SELLER_LIMIT_EXCEEDED` |
| 금액이 1원 이상 10억 원 이하의 정수다 | `PAYOUT_AMOUNT_NOT_PAYABLE` |
| 지급일을 `PayoutBusinessCalendar` 의 영업일 표로 정할 수 있다 | `PAYOUT_CALENDAR_OUT_OF_RANGE` |

- `payoutDate` 는 보내는 시점의 한국 날짜로 다음 날 이후의 첫 영업일이다. 정산에 적힌 예정일이 더 뒤면 그날 이후의 첫 영업일을 쓴다. `EXPRESS` 는 켜져 있고 영업일 08:00~15:00일 때만 쓰며, 아니면 `SCHEDULED` 로 보낸다.
- 영업일 표는 2026~2030년의 주말·공휴일·대체공휴일을 담고 있다. 임시공휴일은 `PAYOUT_EXTRA_HOLIDAYS` 로 더한다. 표가 6개월 안에 끝나면 준비도 점검이 경고한다.
- `transactionDescription` 은 7자인 `에브리세일정산` 이다.

### 거절과 재송금

- 송금이 만들어지지 않았다고 보는 응답은 `INVALID_PAYOUT_DATE`, `EXCEEDED_PAYOUT_DATE`, `INVALID_SELLER_INFO`, `FORBIDDEN_SELLER_PAYOUT`, `EXCEEDED_PAYOUT_BALANCE_AMOUNT` 뿐이다. `DUPLICATE_PAYOUT_REQUEST` 를 포함한 나머지 오류와 응답 없음은 `UNKNOWN` 으로 두고 조회로만 확정한다.
- `FAILED`, `CANCELED`, `DELETED`, `REJECTED` 영수증은 거절로 확정한다.
- 결과가 확정되지 않은 송금은 정산 상태와 관계없이 `송금 결과 확인 중` 대기열에 보이고 `정산 지급 대기` 에서는 빠진다. `UNKNOWN` 이 먼저 나오며, 운영자는 `상태 재확인` 으로 조회만 할 수 있다. 건수와 가장 오래된 대기 시간은 `everysale.payout.transfer.unknown`, `everysale.payout.transfer.unknown.oldest.seconds` 로, 거절되어 멈춘 건수는 `everysale.payout.transfer.rejected` 로 본다.
- 거절된 송금은 자동으로 다시 보내지 않는다. 운영자가 `송금 거절 · 재송금 필요` 대기열에서 사유를 적어 다시 보낸다. 보내기 직전에 이전 송금이 나가지 않았는지 토스에 다시 조회하고, 확인되지 않으면 `PAYOUT_RESEND_NOT_CONFIRMED` 로 멈춘다.
- 토스는 `refPayoutId` 를 다시 받지 않으므로 재송금은 `seller-payout:{payoutId}:r{회차}` 라는 새 키와 새 송금 행을 쓴다. 이전 행은 처리자·사유와 함께 남는다. 이전 송금이 뒤늦게 성공으로 확인되면 정산을 `RECOVERY_REQUIRED` 로 바꾼다.

### 기간 조회

토스에는 `refPayoutId` 조회가 없다. 제공자 송금 ID를 받지 못한 송금은 그 송금의 `payoutDate` 앞뒤 7일을 `nextCursor` 로 마지막 페이지까지 읽어 찾는다. 중간에 멈추거나 같은 참조가 두 건이면 결과를 정하지 않는다.

### 셀러 계좌

- 계좌를 제출할 때마다 새 `refSellerId`(20자)를 발급해 등록 전에 저장한다. 등록 응답을 잃으면 같은 값으로 다시 시도한다.
- 계좌번호는 `PAYOUT_ACCOUNT_ENCRYPTION_KEY` 로 암호화한다(`v2:`). 가상계좌 구매자의 환불 계좌도 같은 키를 쓴다. 토스 보안 키로 저장했던 값(`v1:`)은 기동할 때 새 키로 옮긴다. 옮기지 못한 계좌가 있으면 오류 로그에 수가 남으며, 0이 되기 전에는 토스 보안 키를 교체하지 않는다.

## 2. 로컬 개발 샌드박스 (`app.payout.transfer.provider=TOSS_PAYOUTS_SANDBOX`)

- 로컬 개발 기본값은 `TOSS_PAYOUTS_SANDBOX` (`TossPayoutsSandboxGateway`) 이며, 실제 JWE (`dir/A256GCM`) 암복호화 왕복 및 비동기 상태 전이(`APPROVAL_REQUIRED -> APPROVED`, `REQUESTED -> IN_PROGRESS -> COMPLETED`)를 로컬에서 재현한다.
- `TossPayoutsSandboxGateway.providerContractVerified()` 는 항상 `false` 이므로, 운영 프로파일(`application-prod.yml`)이나 배포 준비도 점검(`DistributionReadinessService`)에서는 절대 통과할 수 없다.

## 3. 운영에서 켜기 전에 필요한 것

코드로 할 수 있는 항목은 끝났고 아래는 사람이 토스와 확인하거나 운영 환경에서 해야 한다. 모두 끝낸 같은 변경에서 `providerContractVerified()` 를 `true` 로 바꾼다. 근거 문서는 [지급대행 연동 가이드](https://docs.tosspayments.com/guides/v2/payouts)와 [API 레퍼런스](https://docs.tosspayments.com/reference/additional#지급대행)다.

1. 토스 지급대행 계약과 API 보안 키 발급. 수납용 시크릿 키와 분리해서 관리한다.
2. 토스 테스트 환경에서 셀러 등록부터 지급 완료·실패·조회·웹훅까지 확인한 기록. 테스트 셀러는 유효한 사업자등록번호를 가진 `CORPORATE` 여야 하고, 라이브 요청에는 수수료가 부과된다. 이때 아래 응답 형식도 실제 응답으로 확인한다.
   - 목록 응답에서 `hasMore` 와 `nextCursor` 가 놓이는 위치. 지금은 `items` 와 같은 층과 바깥 봉투를 모두 읽는다. 어디에도 없으면 송금이 없다고 단정하지 않으므로, 접수 단계에서 거절된 송금의 재송금도 막힌다.
   - 오류 응답의 `error.code`. 위 거절 코드가 같은 이름으로 오는지 확인하고, [에러 코드 목록](https://docs.tosspayments.com/reference/error-codes)에서 거절로 더할 코드가 있는지 본다. 목록에 없는 코드는 `UNKNOWN` 으로 남아 재송금할 수 없다.
   - `refPayoutId` 에 쓰는 콜론(`:`)이 허용되는지.
3. 토스의 서면 확인
   - 같은 `refPayoutId` 를 다시 보냈을 때와 `Idempotency-Key` 헤더의 동작. 가이드는 중복 지급을 막으려면 멱등키 헤더를 보내고 오류 뒤에도 바꾸지 말라고 안내한다.
   - 위의 거절 코드를 받으면 지급이 만들어지지 않는다는 것. 재송금이 새 키를 쓰는 근거다.
4. 운영 환경에 `PAYOUT_TOSS_SECRET_KEY`(`live_`), `PAYOUT_TOSS_SECURITY_KEY`, `PAYOUT_TOSS_MODE=live`, 토스 키와 다른 `PAYOUT_ACCOUNT_ENCRYPTION_KEY` 를 넣고 `scripts/verify-production-env.ps1` 을 통과시킨다. 계좌 암호화 키는 잃어버리면 복구할 수 없으므로 따로 백업한다.
5. 임시공휴일이 공고되면 `PAYOUT_EXTRA_HOLIDAYS` 에 더한다. 2028년 이후 공휴일은 월력요항 발표 전에 계산한 값이므로, 해마다 월력요항이 나오면 영업일 표와 대조하고 2030년 안에 표를 연장한다.
