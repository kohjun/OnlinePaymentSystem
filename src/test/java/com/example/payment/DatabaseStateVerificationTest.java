package com.example.payment;

import com.example.payment.application.dto.PaymentGatewayResult;
import com.example.payment.domain.model.inventory.Inventory;
import com.example.payment.domain.model.inventory.Reservation;
import com.example.payment.domain.repository.InventoryRepository;
import com.example.payment.domain.repository.ReservationRepository;
import com.example.payment.infrastructure.gateway.MockPaymentGateway;
import com.example.payment.infrastructure.util.ResourceReservationService;
import com.example.payment.presentation.dto.request.CompleteReservationRequest;
import com.example.payment.presentation.dto.response.CompleteReservationResponse;
import org.junit.jupiter.api.*;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.boot.resttestclient.TestRestTemplate;
import org.springframework.boot.resttestclient.autoconfigure.AutoConfigureTestRestTemplate;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

/**
 * 데이터베이스 상태 검증 테스트
 *
 * 목적: Redis뿐만 아니라 실제 DB에 저장된 엔티티들의 상태를 검증
 *
 * 검증 대상:
 * 1. Reservation 엔티티 - 예약 상태 (CONFIRMED, CANCELLED 등)
 * 2. Inventory 엔티티 - 재고 수량 변화
 */
@org.junit.jupiter.api.Tag("integration")
@Testcontainers(disabledWithoutDocker = true)
@AutoConfigureTestRestTemplate
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Transactional
@TestInstance(TestInstance.Lifecycle.PER_METHOD)
class DatabaseStateVerificationTest extends TestcontainersIntegrationSupport {

    @LocalServerPort
    private int port;

    @Autowired
    private TestRestTemplate restTemplate;

    @Autowired
    private ResourceReservationService redisReservationService;

    @Autowired
    private ReservationRepository reservationRepository;

    @Autowired
    private InventoryRepository inventoryRepository;

    @Autowired
    private org.springframework.data.redis.core.RedisTemplate<String, Object> redisTemplate;

    @Autowired
    private org.springframework.jdbc.core.JdbcTemplate jdbcTemplate;

    @MockitoBean
    private MockPaymentGateway mockPaymentGateway;

    private static final String TEST_PRODUCT_ID = "DB-TEST-001";
    private static final int INITIAL_STOCK = 10;

    @BeforeEach
    void setUp() {
        System.out.println("\n" + "=".repeat(70));
        System.out.println("📊 Database State Verification Test Setup");
        System.out.println("=".repeat(70));

        // 1. Redis 재고 초기화
        redisReservationService.initializeResource(
                "inventory:" + TEST_PRODUCT_ID,
                INITIAL_STOCK,
                INITIAL_STOCK
        );

        // 2. DB에 Product와 Inventory 초기화 (test-data.sql에 있다고 가정)
        // 만약 없다면 여기서 생성 가능
        Optional<Inventory> inventoryOpt = inventoryRepository.findById(TEST_PRODUCT_ID);
        if (inventoryOpt.isEmpty()) {
            Inventory inventory = Inventory.builder()
                    .productId(TEST_PRODUCT_ID)
                    .totalQuantity(INITIAL_STOCK)
                    .availableQuantity(INITIAL_STOCK)
                    .reservedQuantity(0)
                    .build();
            inventoryRepository.save(inventory);
            System.out.println("✅ DB Inventory initialized: " + TEST_PRODUCT_ID);
        }

        // 3. MockGateway 설정 (결제 성공)
        when(mockPaymentGateway.processPayment(any()))
                .thenReturn(PaymentGatewayResult.builder()
                        .success(true)
                        .transactionId("MOCK_TX_DB_TEST")
                        .approvalNumber("MOCK_APPROVAL_DB")
                        .processedAmount(new BigDecimal("100.00"))
                        .build());
        when(mockPaymentGateway.getGatewayName()).thenReturn("MOCK_PAYMENT_GATEWAY");
    }

    @Test
    @DisplayName("[DB 검증 0] Redis 예약 키에 따옴표가 섞이지 않는지 확인")
    void test_reservationKeyIsNotQuoted() {
        // Lua 스크립트 인자를 JSON 직렬화기로 넘기면 문자열 인자가 따옴표째
        // 전달되어 예약 키가 inventory:reservation:"RES-x" 형태로 저장됐다.
        // 동작은 일관됐지만 키를 사람이 읽거나 다른 도구로 조회할 수 없었다.
        String reservationId = "RES-KEY-FORMAT-001";
        String resourceKey = "inventory:" + TEST_PRODUCT_ID;

        redisReservationService.initializeResource(resourceKey, 5, 5);
        assertTrue(redisReservationService.reserveResource(
                resourceKey, 1, java.time.Duration.ofSeconds(300), reservationId));

        assertTrue(redisTemplate.hasKey("inventory:reservation:" + reservationId),
                "예약 키는 따옴표 없이 저장되어야 합니다");
        assertFalse(redisTemplate.hasKey("inventory:reservation:\"" + reservationId + "\""),
                "따옴표가 포함된 예약 키가 남아 있으면 안 됩니다");

        // 확정과 취소도 같은 키를 찾아야 한다.
        assertTrue(redisReservationService.confirmResource(resourceKey, 1, reservationId));
    }

    @Test
    @DisplayName("[DB 검증 1] 예약 성공 시 Redis와 응답 데이터가 일치하는지 확인")
    void test_reservationSuccessAndDataConsistency() {
        System.out.println("\n[테스트 1] 예약 성공 및 데이터 일관성 검증");

        // [Given] 예약 요청
        String customerId = "DB-CUSTOMER-001";
        CompleteReservationRequest request = createReservationRequest(TEST_PRODUCT_ID, customerId);
        String url = "http://localhost:" + port + "/api/reservations/complete";

        // [When] 예약 생성
        ResponseEntity<CompleteReservationResponse> response =
                restTemplate.postForEntity(url, request, CompleteReservationResponse.class);

        // [Then] API 응답 검증
        assertEquals(HttpStatus.OK, response.getStatusCode());
        assertNotNull(response.getBody());
        assertEquals("SUCCESS", response.getBody().getStatus());
        String reservationId = response.getBody().getReservation().getReservationId();
        String orderId = response.getBody().getOrder().getOrderId();
        String paymentId = response.getBody().getPayment().getPaymentId();

        assertNotNull(reservationId, "❌ Reservation ID가 null입니다!");
        assertNotNull(orderId, "❌ Order ID가 null입니다!");
        assertNotNull(paymentId, "❌ Payment ID가 null입니다!");

        System.out.println("✅ API 응답 성공:");
        System.out.println("  - Reservation ID: " + reservationId);
        System.out.println("  - Order ID: " + orderId);
        System.out.println("  - Payment ID: " + paymentId);

        // [검증 1] Redis에서 재고 상태 확인
        Map<String, Object> inventory = redisReservationService.getResourceStatus("inventory:" + TEST_PRODUCT_ID);
        System.out.println("\n📦 Redis 재고 상태:");
        System.out.println("  - Available: " + inventory.get("available"));
        System.out.println("  - Reserved: " + inventory.get("reserved"));

        // Phase 2 완료 후 재고가 차감되었는지 확인
        assertEquals(INITIAL_STOCK - 1, inventory.get("available"),
                "❌ Redis Available 수량이 올바르지 않습니다!");
        assertEquals(0, inventory.get("reserved"),
                "❌ Reserved 수량이 0이 아닙니다!");

        // [검증 2] 응답 데이터 검증
        assertEquals(TEST_PRODUCT_ID, response.getBody().getReservation().getProductId());
        assertEquals(1, response.getBody().getReservation().getQuantity());
        assertNotNull(response.getBody().getReservation().getReservationId());

        System.out.println("\n✅✅✅ 예약이 성공적으로 완료되고 데이터 일관성이 유지되었습니다!");
    }

    @Test
    @DisplayName("[DB 검증 2] 예약 취소 시 Redis 재고가 롤백되는지 확인")
    void test_reservationCancellationRollsBackInventory() {
        System.out.println("\n[테스트 2] 예약 취소 후 재고 롤백 검증");

        // [Given] 예약 생성
        String customerId = "DB-CUSTOMER-002";
        CompleteReservationRequest request = createReservationRequest(TEST_PRODUCT_ID, customerId);
        String url = "http://localhost:" + port + "/api/reservations/complete";

        ResponseEntity<CompleteReservationResponse> successResponse =
                restTemplate.postForEntity(url, request, CompleteReservationResponse.class);
        assertEquals(HttpStatus.OK, successResponse.getStatusCode());
        String reservationId = successResponse.getBody().getReservation().getReservationId();

        System.out.println("✅ 예약 생성 완료: reservationId=" + reservationId);

        // 예약 후 재고 확인
        Map<String, Object> inventoryAfterReservation = redisReservationService.getResourceStatus("inventory:" + TEST_PRODUCT_ID);
        assertEquals(INITIAL_STOCK - 1, inventoryAfterReservation.get("available"));
        System.out.println("📦 예약 후 재고: " + inventoryAfterReservation.get("available"));

        // [When] 예약 취소
        String cancelUrl = "http://localhost:" + port + "/api/reservations/" + reservationId +
                "?customerId=" + customerId + "&reason=TestCancel";
        ResponseEntity<String> cancelResponse =
                restTemplate.exchange(cancelUrl, HttpMethod.DELETE, null, String.class);
        assertEquals(HttpStatus.OK, cancelResponse.getStatusCode());

        System.out.println("✅ 예약 취소 완료");

        // [Then] Redis에서 재고가 롤백되었는지 확인
        Map<String, Object> inventoryAfterCancel = redisReservationService.getResourceStatus("inventory:" + TEST_PRODUCT_ID);
        System.out.println("\n📊 취소 후 Redis 재고:");
        System.out.println("  - Available: " + inventoryAfterCancel.get("available"));

        // [검증] 재고가 원래대로 복원되었는지 확인
        assertEquals(INITIAL_STOCK, inventoryAfterCancel.get("available"),
                "❌ 재고가 롤백되지 않았습니다!");

        System.out.println("\n✅✅✅ 예약 취소 시 재고가 정상적으로 롤백되었습니다!");
    }

    @Test
    @DisplayName("[DB 검증 3] 예약 성공 시 Redis와 DB Inventory의 수량이 일치하는지 확인")
    void test_inventoryQuantityConsistency() {
        System.out.println("\n[테스트 3] Inventory 수량 일관성 검증");

        // [Given] 초기 Inventory 상태 확인 (DB)
        Optional<Inventory> inventoryOpt = inventoryRepository.findById(TEST_PRODUCT_ID);
        if (inventoryOpt.isEmpty()) {
            System.out.println("⚠️ DB에 Inventory가 없습니다. test-data.sql을 확인하세요.");
            System.out.println("⚠️ 이 테스트는 스킵됩니다.");
            return; // test-data.sql이 없으면 테스트 스킵
        }

        Inventory initialInventory = inventoryOpt.get();
        int initialAvailable = initialInventory.getAvailableQuantity();
        int initialTotal = initialInventory.getTotalQuantity();

        System.out.println("📦 초기 DB Inventory 상태:");
        System.out.println("  - Total: " + initialTotal);
        System.out.println("  - Available: " + initialAvailable);
        System.out.println("  - Reserved: " + initialInventory.getReservedQuantity());

        // [When] 예약 생성 (수량 2개)
        String customerId = "DB-CUSTOMER-003";
        CompleteReservationRequest request = createReservationRequest(TEST_PRODUCT_ID, customerId, 2);
        String url = "http://localhost:" + port + "/api/reservations/complete";

        ResponseEntity<CompleteReservationResponse> response =
                restTemplate.postForEntity(url, request, CompleteReservationResponse.class);
        assertEquals(HttpStatus.OK, response.getStatusCode());

        System.out.println("✅ 예약 완료 (수량: 2)");

        // [Then 1] Redis에서 재고 확인
        Map<String, Object> redisInventory = redisReservationService.getResourceStatus("inventory:" + TEST_PRODUCT_ID);
        System.out.println("\n📦 예약 후 Redis 재고:");
        System.out.println("  - Available: " + redisInventory.get("available"));
        System.out.println("  - Reserved: " + redisInventory.get("reserved"));

        // Redis 재고가 2 감소했는지 확인
        assertEquals(INITIAL_STOCK - 2, redisInventory.get("available"),
                "❌ Redis Available 수량이 올바르게 감소하지 않았습니다!");

        // [Then 2] DB 재고도 같은 수량만큼 줄어야 한다. 영속성 컨텍스트의 이전 값을 피하려고 직접 조회한다.
        Map<String, Object> databaseInventory = jdbcTemplate.queryForMap(
                "select available_quantity, reserved_quantity from inventory where product_id = ?", TEST_PRODUCT_ID);
        assertEquals(initialAvailable - 2, databaseInventory.get("available_quantity"),
                "❌ DB Available 수량이 Redis와 함께 감소하지 않았습니다!");
        assertEquals(initialInventory.getReservedQuantity(), databaseInventory.get("reserved_quantity"),
                "❌ 확정된 예약이 DB Reserved 수량에 남아 있습니다!");
        System.out.println("\n✅✅✅ Redis와 DB Inventory 수량이 정확하게 업데이트되었습니다!");
    }

    @Test
    @DisplayName("[DB 검증 4] 결제 실패 시 Redis 재고가 롤백되는지 확인")
    void test_paymentFailureRollsBackInventory() {
        System.out.println("\n[테스트 5] 결제 실패 시 재고 롤백 검증");

        // [Given] 결제 실패 설정
        when(mockPaymentGateway.processPayment(any()))
                .thenReturn(PaymentGatewayResult.failure("MOCK_FAILURE", "의도된 결제 실패"));

        // [When] 예약 시도
        String customerId = "DB-CUSTOMER-005";
        CompleteReservationRequest request = createReservationRequest(TEST_PRODUCT_ID, customerId);
        String url = "http://localhost:" + port + "/api/reservations/complete";

        ResponseEntity<CompleteReservationResponse> response =
                restTemplate.postForEntity(url, request, CompleteReservationResponse.class);

        // [Then] API 응답 확인
        assertEquals(HttpStatus.BAD_REQUEST, response.getStatusCode());
        assertEquals("FAILED", response.getBody().getStatus());

        System.out.println("✅ 예약 실패 응답 확인");
        System.out.println("  - 실패 메시지: " + response.getBody().getMessage());

        // [핵심 검증] Redis 재고는 롤백되었는지 확인
        Map<String, Object> inventory = redisReservationService.getResourceStatus("inventory:" + TEST_PRODUCT_ID);
        System.out.println("\n📦 Redis 재고 상태:");
        System.out.println("  - Available: " + inventory.get("available"));
        System.out.println("  - Reserved: " + inventory.get("reserved"));

        assertEquals(INITIAL_STOCK, inventory.get("available"),
                "❌ Redis 재고가 롤백되지 않았습니다!");
        assertEquals(0, inventory.get("reserved"),
                "❌ Reserved 재고가 0이 아닙니다!");

        System.out.println("\n✅✅✅ 결제 실패 시 보상 트랜잭션이 정상 작동했습니다!");
    }

    // ====================================
    // Helper Methods
    // ====================================

    private CompleteReservationRequest createReservationRequest(String productId, String customerId) {
        return createReservationRequest(productId, customerId, 1);
    }

    private CompleteReservationRequest createReservationRequest(String productId, String customerId, int quantity) {
        return CompleteReservationRequest.builder()
                .productId(productId)
                .customerId(customerId)
                .quantity(quantity)
                .clientId("db-test-client")
                .paymentInfo(CompleteReservationRequest.PaymentInfo.builder()
                        .amount(new BigDecimal("100.00").multiply(BigDecimal.valueOf(quantity)))
                        .currency("KRW")
                        .paymentMethod("CREDIT_CARD")
                        .build())
                .idempotencyKey(UUID.randomUUID().toString())
                .correlationId(UUID.randomUUID().toString())
                .build();
    }
}
