# v1 API와 MCP 도구 설계

상태: 설계 확정(2026-12-23). 5단계(MCP 도구)까지 모두 구현했다.
작성일: 2026-12-22

| 파일 | 내용 |
| --- | --- |
| [openapi.yaml](./openapi.yaml) | REST 계약의 원본 |
| [mcp-tools.json](./mcp-tools.json) | 에이전트에 노출하는 MCP 도구 6개의 이름, 설명, 입력 스키마. 서버가 이 파일을 읽어 그대로 알린다 |
| 이 문서 | 설계 이유, 기존 코드와의 연결, 구현 순서 |

## 범위

첫 업종은 좌석·시간 예약(클래스, 공연, 팝업)이다. 재고를 가진 사업자가 고객이고 AI 에이전트는 예약이 들어오는 통로다.
v1은 기존 마켓을 첫 사용자로 삼는다. 같은 배포에서 [다른 사업자](#여러-사업자)도 예약을 받을 수 있고, 아직은 무료 예약만 된다.

v1에 넣지 않는 것: 고객사 셀프 가입, 고객사별 PG 키 등록, 외부로 보내는 웹훅, 부분 환불, 에이전트의 직접 결제,
MCP OAuth, 경매·래플·리뷰·정산. 경매 등은 기존 마켓에 그대로 남는다.

## 흐름

```mermaid
sequenceDiagram
    participant A as 에이전트
    participant S as 예약 API
    participant C as 고객
    participant T as 토스페이먼츠
    A->>S: search_slots
    A->>S: create_booking
    S-->>A: HELD, 만료 시각
    A->>S: create_checkout_link
    S-->>A: AWAITING_PAYMENT, 결제 링크
    A->>C: 링크와 금액 전달
    C->>S: 결제 페이지 열기
    C->>T: 결제 인증
    S->>T: 서버에서 승인
    A->>S: get_booking
    S-->>A: CONFIRMED
```

## 핵심 결정

| 결정 | 이유 |
| --- | --- |
| 식별자는 `bookingId` 하나 | 지금은 선점, 결제 의도, 워크플로, 주문, 결제의 ID가 따로 있다. 에이전트가 여러 ID를 옮기면 틀리기 쉽다. |
| 에이전트는 결제 링크까지만 만든다 | 결제는 사람이 우리 결제 페이지에서 한다. `paymentKey`, 승인 호출, 고객 연락처는 에이전트에 노출하지 않는다. |
| 결제 전 해제와 결제 후 취소를 분리 | "취소해 줘"라는 한마디로 환불이 일어나지 않게 한다. 해제는 돈을 움직이지 않고, 취소는 사업자 승인을 거친다. |
| 결과가 불확실하면 `PAYMENT_PROCESSING` | 결제사 응답이 끊긴 경우를 실패로 알리면 에이전트가 다시 예약해 이중 결제가 생긴다. |
| 모든 응답에 `nextAction` | 다음에 움직일 쪽(에이전트, 고객, 사업자)을 명시해 에이전트가 상태를 추측하지 않게 한다. |
| 가격은 선점할 때 고정, `expectedTotal`로 대조 | 고객에게 안내한 금액과 다르면 선점하지 않는다. MCP에서는 필수, REST에서는 선택이다. |
| 같은 고객은 같은 시간에 진행 중 예약 하나 | 예약이 확정되기 전에는 에이전트가 같은 요청을 반복해도 자리를 두 번 잡지 않는다. DB 유일 제약으로 보장한다. |
| 선점은 5~30분(기본 10분), 연장 없음 | 자리를 계속 묶어 두는 것을 막는다. 키마다 [호출 수와 결제 전 예약 수에도 상한](#키별-상한)을 둔다. |

## 상태

```mermaid
stateDiagram-v2
    [*] --> HELD
    HELD --> AWAITING_PAYMENT: 결제 링크 생성
    HELD --> RELEASED: 해제
    HELD --> EXPIRED: 기한 경과
    AWAITING_PAYMENT --> PAYMENT_PROCESSING: 결제 인증 완료
    AWAITING_PAYMENT --> RELEASED: 해제
    AWAITING_PAYMENT --> EXPIRED: 기한 경과
    PAYMENT_PROCESSING --> CONFIRMED
    PAYMENT_PROCESSING --> PAYMENT_FAILED
    CONFIRMED --> CANCELLED: 환불 완료
```

상태는 `bookings` 행에 저장하고, 결제 전은 `BookingWriter`, 결제가 시작된 뒤는 `BookingPaymentWriter`, 확정된 뒤의 취소는
`BookingCancellationWriter`에서만 바꾼다. 기존 엔진의
상태와는 다음과 같이 대응한다.

| 공개 상태 | 기존 엔진의 상태 |
| --- | --- |
| `HELD` | 재고 선점 `RESERVED`, 결제 의도 없음 |
| `AWAITING_PAYMENT` | 결제 의도 `READY`. 고객이 결제창을 닫거나 카드 인증에 실패해도 기한 안에는 이 상태를 유지한다. |
| `PAYMENT_PROCESSING` | 결제 의도 `AUTHENTICATED` 이후. 결제 `PROCESSING`·`UNKNOWN`과 워크플로 `*_RECONCILING`, `MANUAL_REVIEW`를 모두 포함한다. |
| `CONFIRMED` | 워크플로 `COMPLETED`, 재고 `CONFIRMED` |
| `PAYMENT_FAILED` | 워크플로 `FAILED`이고 재고 반환과 필요한 환불이 끝남 |
| `EXPIRED`, `RELEASED` | 결제 시작 전에 재고를 반환함 |
| `CANCELLED` | 환불과 재고 복원이 끝남 |

취소는 예약 안의 `cancellation`에 따로 표시한다. 환불이 끝나기 전까지 예약은 `CONFIRMED`다. 기존 `REFUND_UNKNOWN`은
`FAILED`가 아니라 `PROCESSING`으로 보여준다.

만료와 결제가 겹치면 결제 인증이 먼저 기록된 쪽이 이긴다. 기존 `ReservationAuthorizationFence`가 이 경쟁을 막는다.

## 재시도

- `POST /bookings`만 `Idempotency-Key`를 요구한다. 키는 고객사별로 구분하고 24시간 보관한다. 예약과 같은 트랜잭션에
  저장하므로 실패한 요청의 키는 남지 않는다.
- 나머지 POST는 이미 원하는 상태면 현재 상태를 돌려주므로 키가 필요 없다.
- MCP의 `create_booking`에는 키가 없다. REST라면 `DUPLICATE_ACTIVE_BOOKING`이 될 요청에서 수량, 좌석, 총액이 같으면 기존 예약을
  정상 결과로 돌려주고, 다르면 오류로 알린다. 총액은 기존 예약에 고정된 금액과 비교한다. `holdMinutes`만 다르면 같은 요청으로
  보며, 처음 정한 기한은 바뀌지 않는다. 다른 AGENT 키의 예약은 내용이 같아도 돌려주지 않는다.
- 클라이언트는 `code`와 `retryable`로만 판단한다.

## 인증

키 하나가 고객사, 종류(`SERVER`·`AGENT`), 권한을 정한다. 요청 본문이나 헤더로 고객사를 바꿀 수 없다.

| 권한 | SERVER | AGENT |
| --- | --- | --- |
| `slots:read`, `bookings:read`, `bookings:write`, `cancellations:request` | 가능 | 가능. 예약은 자기가 만든 것만 |
| `catalog:write`, `cancellations:approve` | 가능 | 발급 단계에서 거절 |

키는 해시로만 저장하고 발급할 때 한 번만 보여준다. 발급과 폐기는 관리자(`ADMIN`)와 예약 담당자(`BOOKING_MANAGER`)만 한다. 키의
고객사는 요청의 고객사(`X-Tenant-Id` 또는 배포 설정)이며, 운영 설정에서는 로그인 토큰의 고객사와 같아야 한다.

| 요청 | 내용 |
| --- | --- |
| `POST /api/admin/api-keys` | `name`, `kind`, `scopes`, 선택 `expiresAt`. 응답의 `key`가 원문이며 다시 볼 수 없다. |
| `GET /api/admin/api-keys` | 고객사의 키 목록. 원문 대신 끝 네 글자(`hint`)만 있다. |
| `POST /api/admin/api-keys/{apiKeyId}/revoke` | 폐기. 다음 요청부터 바로 거절된다. |

키 발급과 폐기, 예약 조회, 취소 결정, 예약 상품과 시간 등록은 관리자나 예약 담당자로 로그인하면 웹 화면의 "예약 관리"에서 할 수 있다. 승인을 기다리는 취소
요청이 있으면 머리글의 "예약 관리" 버튼에 건수가 보인다. 30초마다 새로 세며, 화면을 열어 두지 않은 사업자에게 이메일이나 문자로 알리는 기능은
없다. 화면이 쓰는 나머지 주소는 아래와 같고, 화면 전용이라 `openapi.yaml`에는 넣지 않는다.

| 요청 | 내용 |
| --- | --- |
| `GET /api/admin/bookings/cancellations/summary` | 승인을 기다리는 취소 요청 수(`awaitingApproval`) |
| `GET /api/admin/bookings` | 예약 목록. 최근에 들어온 예약부터 50개씩, 다음 쪽은 `cursor`. `status`, `slotId`, `cancellationStatus`(최근 취소 요청의 상태)로 좁힌다. 고객 연락처가 들어 있다. |
| `POST /api/admin/bookings/{bookingId}/cancellation/approve` | 승인하고 환불을 시작한다. |
| `POST /api/admin/bookings/{bookingId}/cancellation/reject` | 거절한다. `reason`(200자 이하)이 필요하고, 예약을 읽는 키에도 보인다. |
| `GET /api/admin/offerings` | 등록한 예약 상품 전부 |
| `PUT /api/admin/offerings/{offeringId}?updatedAt=…` | 예약 상품을 등록하거나 바꾼다. 본문은 v1의 PUT과 같다. |
| `GET /api/admin/slots?from=…` | `from`부터 시작하는 시간. 판매를 멈췄거나 매진됐거나 마감된 시간도 나오고, `status`는 마감이 지났어도 등록한 값이다. 정원(`capacity`)이 들어 있다. 50개씩, 다음 쪽은 `cursor`. `offeringId`로 좁힌다. |
| `PUT /api/admin/slots/{slotId}?updatedAt=…` | 시간을 등록하거나 바꾼다. 본문은 v1의 PUT과 같다. |

두 PUT의 `updatedAt`은 고치기 전에 읽은 값이다. 그사이 다른 사람이나 사업자의 서버가 바꿨으면 `409 EDIT_CONFLICT`로 거절해, 화면이 모르고 덮어쓰지
않게 한다. 새로 등록할 때는 보내지 않으며, 이미 있는 식별자면 같은 오류로 거절한다. 화면에서 등록한 상품과 시간의 식별자는 화면이 만든 UUID다. v1의
PUT은 사업자의 서버가 기준이므로 이런 확인 없이 덮어쓴다.

- 사업자에게는 `ADMIN`이 아니라 `BOOKING_MANAGER`를 준다. `ADMIN`은 기존 마켓의 운영 관리와 환불, 판매자 심사까지 열지만, `BOOKING_MANAGER`는
  위 표의 주소와 API 키 관리만 열고 나머지는 일반 회원과 같다.
- 역할은 로그인 서비스(OIDC)가 발급하는 토큰의 `roles`(또는 `groups`, `realm_access.roles`, `resource_access`)로 정한다. `BOOKING_MANAGER`의 토큰에는
  고객사(`tenant_id`)도 있어야 하고, 배포 설정과 상관없이 그 고객사의 예약만 다룬다. EverySale에는 역할을 주는 화면이 없고, 자체 이메일 로그인은
  역할을 주지 않는다.
- 역할을 거둬도 그 사람이 발급한 API 키는 남는다. 함께 폐기해야 한다.
- 화면은 요청이 들어온 취소만 다룬다. 요청 없이 사업자가 먼저 취소하거나 실패한 환불을 다시 시도하려면 `cancellations:approve`가 있는 키나
  결제사 화면을 쓴다.

### 여러 사업자

운영 설정(`SINGLE_TENANT`)에서 마켓은 `EVERYSALE_TENANT_ID`의 고객사 하나만 쓴다. 같은 배포에서 다른 사업자의 예약을 받으려면 그 고객사의 `ADMIN`이
"예약 관리"의 "사업자"에서 등록한다. 등록하지 않은 고객사의 키와 로그인은 전과 같이 거절된다.

| 요청 | 내용 |
| --- | --- |
| `GET /api/admin/merchants` | 등록한 사업자 전부 |
| `POST /api/admin/merchants` | `tenantId`, `name`. 이미 쓰는 번호나 배포를 운영하는 고객사의 번호면 409. 번호는 나중에 바꿀 수 없다. |
| `PUT /api/admin/merchants/{tenantId}` | `name`을 바꾼다. |
| `POST /api/admin/merchants/{tenantId}/suspend`, `…/resume` | 키와 로그인을 막거나 다시 연다. 다음 요청부터 바로 적용된다. |

- 사업자의 담당자는 `tenant_id`가 등록한 번호이고 `roles`에 `BOOKING_MANAGER`가 있는 토큰으로 로그인한다. 고객사는 헤더가 아니라 토큰으로 정한다.
  화면에는 자기 예약 관리만 나오고, 첫 API 키도 담당자가 직접 발급한다. 토큰에 `ADMIN`이 함께 있어도 `/api/me`와 예약 관리 주소 말고는 모두 403이다.
- 담당자는 마켓 회원이 아니다. `/api/me`는 회원 정보를 만들지 않고 `merchant`에 사업자를 넣어 돌려준다.
- 배포를 운영하는 `ADMIN`에게도 다른 사업자의 예약과 고객 연락처는 보이지 않는다.
- 결제 계정은 아직 배포에 하나이고 운영하는 고객사의 것이다. 돈이 남의 계정으로 들어가지 않도록 등록한 사업자는 유료 시간을 `OPEN`으로 둘 수 없고
  (`VALIDATION_FAILED`), 이미 열린 유료 시간이 있어도 결제 링크를 만들 수 없다(`PAYMENT_NOT_CONFIGURED`). 규칙은 `MerchantService.canTakePayments`에 있다.
- 중지해도 이미 받은 예약과 키는 지우지 않는다. 고객이 이미 받은 링크로 무료 예약을 확정하는 것도 막지 않는다. 그 링크는 길어야 30분 뒤에 끝난다.
- 결제 페이지에는 등록한 사업자의 이름이 "예약한 곳"으로 나온다.
- 사업자 사이의 구분은 모든 조회에 고객사를 넣어 지킨다. DB의 행 단위 보안(RLS)은 쓰지 않으므로 새 조회를 만들 때도 고객사를 빠뜨리면 안 된다.

`/api/v1/**`에서는 마켓 로그인 토큰이 통하지 않고, API 키는 마켓 API에서 통하지 않는다. MCP도 v1에서는 같은 키를 쓰므로, OAuth만 받는 에이전트 앱에는
아직 연결할 수 없다.

## 키별 상한

| 상한 | SERVER | AGENT | 넘으면 |
| --- | --- | --- | --- |
| 1분 동안의 호출 수. REST 요청과 MCP 도구 호출을 합한다 | 1200 | 300 | `RATE_LIMITED`. 다음 분이 시작되면 풀린다 |
| 동시에 잡아 둘 수 있는 결제 전 예약(`HELD`, `AWAITING_PAYMENT`) 수 | 200 | 20 | `ACTIVE_BOOKING_LIMIT`. 잡아 둔 예약이 결제되거나 해제되거나 만료되면 풀린다 |

- 값은 첫 고객의 규모를 모르고 정한 기본값이다. `API_KEY_SERVER_CALLS_PER_MINUTE`, `API_KEY_SERVER_UNPAID_BOOKINGS`,
  `API_KEY_AGENT_CALLS_PER_MINUTE`, `API_KEY_AGENT_UNPAID_BOOKINGS`로 바꾸고 서버를 다시 시작한다. 키마다 다른 값을 줄 수는 없다.
- 상한은 피해의 크기를 줄일 뿐 없애지 못한다. 정원이 작은 시간이라면 상한 안에서도 키 하나가 남은 자리를 모두 잡을 수 있다. 이런 키는
  폐기하고, 이미 잡은 자리는 만료되기를 기다리거나 SERVER 키로 해제한다. 무료 예약은 연락처만 넣으면 확정되므로 결제 전 예약 수로 막지 못한다.
- 호출 수는 모든 서버가 Redis에서 함께 센다. Redis가 멈추면 세지 않고 통과시킨다. 결제 결과 조회까지 막히면 안 되기 때문이다. 새 예약은 Redis
  없이는 만들 수 없다.
- 결제 전 예약 수는 예약을 만드는 트랜잭션에서 DB로 세고, 같은 키의 요청은 차례로 처리한다. 동시에 요청해도 상한을 넘지 않는다. 이미 만든 예약을
  돌려주는 되풀이 요청은 상한에 걸리지 않는다.
- REST는 429와 `Retry-After`로, MCP는 도구의 오류(`isError`)로 알린다. HTTP 429는 에이전트 앱이 연결 오류로 다뤄 사유가 모델에 전달되지 않을 수
  있다. MCP의 연결과 도구 목록 요청은 세지 않는다.

## MCP

- REST와 같은 서비스 클래스를 호출한다. MCP 전용 업무 규칙은 위의 중복 처리와 다음의 취소 규칙뿐이다.
- `request_cancellation`은 `cancellations:approve` 권한이 있는 키로 불러도 `AWAITING_APPROVAL`까지만 간다. 에이전트가 어떤 키를 쓰든
  MCP로는 환불을 시작할 수 없다. 승인은 REST로만 한다.
- 성공하면 REST의 `Booking` 또는 `SlotPage`와 같은 구조를 돌려준다. 오류는 `isError: true`와 함께 `Problem` JSON을 돌려준다.
- `mcp-tools.json`의 `_meta`는 REST 작업과 권한을 연결한 설계 정보이며 실제 응답에는 넣지 않는다.
- 응답은 JSON을 담은 텍스트 하나다. 도구에 `outputSchema`를 두지 않으므로 `structuredContent`는 쓰지 않는다.
- 주소는 `/mcp` 하나이고 상태도 세션도 없다. 2026-07-28 규격과 `initialize`로 시작하는 이전 규격(2025-03-26부터 2025-11-25까지)을 함께 받는다. 모든
  에이전트 앱이 새 규격을 쓰는지 확인하지 못했기 때문이다. 어느 규격으로 불러도 도구, 결과, 예약이 같다.
- 공식 MCP Java SDK를 직접 쓴다. Spring AI 2.1은 Spring Boot 4.2를 요구하는데 이 저장소는 4.1이다.
- 필요한 권한은 도구마다 다르고 `McpTools`가 확인한다. 권한이 없으면 `ACCESS_DENIED`와 `requiredScope`를 도구의 오류로 돌려준다. 키가
  없거나 틀리면 REST처럼 401이다.
- `Origin`이 있는 요청은 403이다. 키를 브라우저 화면에 두면 안 되므로 서버에서만 부른다.
- 상품 이름과 설명은 사업자가 쓴 글이다. 도구 설명에 지시가 아닌 데이터라고 밝혔고, 승인과 금액 검사는 서버가 한다.

## 결제 페이지

`checkout.url`은 `/pay/{token}` 형태의 우리 페이지다. 토큰은 추측할 수 없는 임의 값이고 예약 하나에만 쓴다. 페이지는 예약 내용, 금액,
취소 기한을 보여주고 이름과 연락처를 받은 뒤 토스 결제창을 연다. 승인은 서버가 한다. 로그인은 요구하지 않는다.
페이지가 쓰는 내부 주소는 v1 계약에 포함하지 않는다.

- 화면은 `frontend/src/pay`, 서버는 `CheckoutPageController`와 `BookingCheckoutService`에 있다. 결제창에서 돌아올 주소는 서버가 정한 이
  페이지 하나뿐이다.
- 고객의 브라우저가 승인 응답을 받지 못하면 같은 요청을 다시 보낸다. 서버는 이미 시작한 결제를 새로 승인하지 않고 지금 상태를
  돌려준다. 브라우저가 닫혀도 워크플로와 복구 작업이 끝까지 처리한다.
- 결제한 금액이나 주문 번호가 예약과 다르면 승인하지 않고, 예약은 `AWAITING_PAYMENT`에 그대로 둔다.
- 금액이 0원인 예약은 결제창 없이 이름과 연락처를 받고 바로 `CONFIRMED`가 된다. 이때는 PG 설정이 없어도 된다.
- 이름과 연락처는 SERVER 키로 조회한 예약에만 보인다. AGENT 키, 결제 페이지, 로그에는 나오지 않는다.
- 토큰은 원문으로 저장한다. 다시 요청하면 같은 링크를 돌려줘야 하기 때문이다. 토큰으로는 그 예약을 보고 결제하는 것만 할 수 있다.
- 링크의 도메인은 요청을 받은 주소를 따른다. 운영 설정은 프록시의 `X-Forwarded-*` 헤더를 반영하므로 프록시가 이 값을 직접 정해야 한다.
- 유료 예약의 확정은 Temporal 워크플로가 한다. `app.temporal.enabled=false`인 구성에서는 유료 예약이 확정되지 않는다.
- 운영 전에 개인정보 수집 안내와 보관 기간을 정해야 한다. 지금은 "예약한 곳에 전달됩니다"라고만 알리고, 저장한 값을 지우는 작업은 없다.

## 기존 코드에서 바꿀 것

시간 하나를 엔진의 상품 하나(`products`, `inventory` 행)에 대응시켜 재고 선점, 결제 복구, Saga를 그대로 쓴다. 가격은
`products`, 정원과 잔여 수량은 `inventory`에만 저장하고 `bookable_slots`에는 중복해서 두지 않는다.

| 영역 | 현재 | 필요한 작업 |
| --- | --- | --- |
| 재고 선점 | `bookingId`를 선점 번호로 쓰고 `origin`은 `BOOKING`(2단계) | 없음 |
| 결제 의도 | 예약의 결제 의도는 `BookingWriter`가 만들고 기한은 예약의 `expiresAt`을 따름(3단계). 승인과 복구는 마켓과 같은 코드를 씀 | 없음 |
| 만료 | `BookingExpiryJob`이 `HELD`와 `AWAITING_PAYMENT`를 5초 간격으로 정리함. 결제 의도도 함께 취소함(3단계) | 없음 |
| 지정 좌석 | `inventory_reservations`의 좌석 한 칸으로만 막아, 선점 한 건에 좌석 하나만 묶을 수 있음 | `booking_units`를 선점과 같은 트랜잭션에 쓰고, 활성 상태의 (시간, 좌석)에 유일 제약 |
| 취소 | `BookingCancellationService`가 `RefundCoordinator`와 `InventoryRestorationService`를 재사용함. 끊긴 환불은 `RefundRecoveryService`가 이어 받음(4단계) | 없음 |
| 멱등성 | 예약 요청은 `booking_idempotency_keys`에 고객사별로 저장(2단계). 결제 의도의 키는 `bookingId`로, 워크플로 번호는 결제 의도 번호로 만듦(3단계) | 없음 |
| 고객사 구분 | v1 테이블과 `merchants`, `payment_idempotencies`에만 `tenant_id`가 있음 | 새 테이블은 처음부터 `tenant_id`를 넣고 유일 제약에도 포함 |
| 인증 | `/api/v1/**`와 `/mcp`는 API 키 전용 필터 체인을 씀(1, 5단계) | 없음 |

현재 마켓에서는 결제가 끝난 좌석이 다시 팔리는 문제가 있었고, 선점에 좌석 번호를 저장하도록 고쳤다(V53,
[결제 복구 ADR](../../adr/payment-recovery.md)). 발급이 끝난 티켓을 분쟁으로 환불하면 좌석이 자동으로 풀리지 않는 규칙은 그대로다.
v1에서 환불된 좌석을 다시 팔려면 이 규칙을 따로 정해야 한다.

## 구현 순서

| 단계 | 내용 | 끝났다고 볼 기준 |
| --- | --- | --- |
| 1 (구현함) | API 키, 예약 상품·시간 등록과 조회 | 권한이 없는 키와 다른 고객사의 키가 거절된다 (`ApiV1CatalogIntegrationTest`) |
| 2 (구현함) | 선점, 조회, 해제, 만료 | 동시 요청에서 정원을 넘지 않고, 같은 멱등키가 예약을 하나만 만든다 (`ApiV1BookingIntegrationTest`) |
| 3 (구현함) | 결제 페이지와 결제 링크 | 승인 응답이 끊겨도 이중 결제 없이 `CONFIRMED` 또는 `PAYMENT_FAILED`로 끝난다 (`ApiV1CheckoutPaymentIntegrationTest`) |
| 4 (구현함) | 취소 요청, 승인, 환불 | AGENT 키로는 어떤 순서로 호출해도 환불이 시작되지 않는다 (`ApiV1CancellationIntegrationTest`) |
| 5 (구현함) | MCP 도구 6개 | 에이전트가 검색부터 확정까지 진행하고, 반복 호출해도 예약이 하나다 (`ApiV1McpIntegrationTest`, 공식 SDK의 클라이언트로 확인) |

지정 좌석은 뒤에 추가한다. 그동안 `ASSIGNED` 시간 등록과 `unitIds`가 있는 예약은 `VALIDATION_FAILED`로 거절한다.

예약 구현에서 지키는 규칙:

- 예약을 만드는 동안 시간 행을 공유 잠금으로 붙든다(`findForBooking`). 예약끼리는 기다리지 않고, 사업자의 시간·가격 변경만
  기다린다.
- 결제 전의 예약 상태는 `BookingWriter`에서만 바꾸고, 재고 선점과 결제 의도도 같은 트랜잭션에서 바꾼다. 잠그는 순서는 시간, API 키,
  예약, 선점, 재고다.
- `PAYMENT_PROCESSING`부터는 결제 엔진이 `BookingPaymentWriter`로 바꾼다. 결제 의도, 주문, 재고를 바꾸는 트랜잭션에 함께 들어가므로 예약만
  다른 상태로 남지 않는다. `PAYMENT_FAILED`는 필요한 환불이 끝난 뒤에만 된다.
- Redis 재고가 모자라면 DB 수량을 확인한 뒤에만 `SOLD_OUT`으로 답한다. DB에 자리가 있으면 잠깐 어긋난 것이므로 다시 시도하고,
  그래도 안 되면 재시도할 수 있는 503을 돌려준다.
- 기한이 지난 선점은 만료 작업이 돌기 전에도 `EXPIRED`로 보이고, 같은 시간에 새 예약이 들어오면 그 자리에서 풀린다.
- 상품 이름, 시각, 금액, 취소 기한은 선점할 때의 값을 예약에 저장한다. 나중에 시간이 바뀌어도 예약 내용은 바뀌지 않는다.
- 재고 선점의 고객 칸에는 `customer.reference` 대신 `bookingId`를 넣는다. 마켓 회원 번호와 같은 값이 들어와도 마켓에서 그
  회원의 예약으로 취급되지 않는다.

취소 구현에서 지키는 규칙:

- 취소 요청은 `booking_cancellations`에 요청마다 한 행으로 남기고, 예약은 가장 최근의 요청을 가리킨다. 거절되거나 실패한 요청을
  고쳐 쓰지 않으므로 누가 요청하고 누가 결정했는지가 남는다.
- 환불은 승인을 저장한 뒤에만 요청한다. `PROCESSING`인 행에는 승인한 키나 사람 중 하나가 반드시 있다(DB 제약).
  사람이 화면에서 결정하면 `decided_by_user`와 보안 감사 기록(`security_audit_events`)에 남는다.
- 환불 멱등키는 취소 요청 번호로 만든다. 요청 하나는 여러 번 처리해도 한 번만 환불하고, 결제사가 거절한 뒤의 새 요청은 새 키를 쓴다.
  새 환불이 생기면 거절된 환불은 더 조회하지 않아 거절된 기록이 그대로 남는다.
- 환불을 요청하기 전에 결제를 조회한다. 조회가 안 되면 환불 기록을 만들지 않고 복구 작업이 다시 시도한다. 기록을 만든 뒤에 결과를
  모르게 되면 다시 요청하지 않고 조회만 한다([결제 복구 ADR](../../adr/payment-recovery.md)). 취소 요청이 결제사에 닿지 않았다면
  `PROCESSING`으로 남으므로, 사업자가 결제사 화면에서 환불해야 끝난다.
- 예약의 `CANCELLED`, 주문의 `REFUNDED`, 재고 복원은 한 트랜잭션에서 저장한다. 시작 시각이 지난 예약도 자리는 돌려놓는다.
- 결제사 화면이나 관리자 화면에서 전액 환불한 예약도 `CANCELLED`로 끝낸다. 일부만 환불했으면 `CONFIRMED`를 유지하고, 남은 금액이
  다음 취소의 환불액이 된다.
- 고객이나 에이전트가 적은 사유는 결제사에 보내지 않는다.

새 REST 주소는 `ApiV1SecurityConfig`에, 새 MCP 도구는 `mcp-tools.json`과 `McpTools`에 권한과 함께 등록한다. 등록하지 않은 주소와 도구는
어떤 키로도 열리지 않는다.

외부 에이전트에 키를 주기 전에 할 것:

- [키별 상한](#키별-상한)이 고객의 정원과 판매량에 맞는지 확인한다.
- 쓰려는 에이전트 앱을 `/mcp`에 실제로 연결해 본다. 지금까지는 SDK의 클라이언트로만 확인했다.

## 확정한 결정

| 질문 | 결정 | 다시 볼 때 |
| --- | --- | --- |
| 에이전트가 요청한 취소를 항상 사업자가 승인하는가 | 그렇다 | 자동 환불을 허용하려면 한도와 기간 규칙이 필요하다 |
| 지정 좌석을 첫 구현에 넣는가 | 정원제부터 만들고 뒤에 추가 | 첫 고객이 공연이면 앞당긴다 |
| 선점 시간은 얼마인가 | 기본 10분, 최대 30분. 연장 없음 | 메신저로 링크를 보내 나중에 결제하는 경우가 많으면 늘린다 |

## 확인하지 못한 것

- 고객사의 PG 계약과 키로 결제하고 돈이 우리를 거치지 않는 구조가 전자금융거래법상 등록 대상이 아닌지는 법률 확인이 필요하다.
- 좌석·시간 예약의 수요는 아직 사업자에게 확인하지 않았다.
