package com.example.payment.infrastructure.security;

import com.example.payment.domain.entity.InventoryReservationRecord;
import com.example.payment.domain.entity.OrderRecord;
import com.example.payment.domain.entity.PaymentRecord;
import com.example.payment.domain.entity.TossPaymentIntent;
import com.example.payment.domain.model.marketplace.SellerProfile;
import com.example.payment.domain.repository.InventoryReservationRecordRepository;
import com.example.payment.domain.repository.OrderRecordRepository;
import com.example.payment.domain.repository.PaymentRecordRepository;
import com.example.payment.domain.repository.SellerProfileRepository;
import com.example.payment.domain.repository.TossPaymentIntentRepository;
import com.example.payment.infrastructure.tenancy.TenantContext;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

@Service
@RequiredArgsConstructor
public class AuthorizationGuard {

    static final String BOOKING_MANAGER = "ROLE_BOOKING_MANAGER";

    private final PaymentRecordRepository paymentRecordRepository;
    private final InventoryReservationRecordRepository reservationRepository;
    private final OrderRecordRepository orderRecordRepository;
    private final TossPaymentIntentRepository tossPaymentIntentRepository;
    private final SellerProfileRepository sellerProfileRepository;
    private final SecurityAuditService securityAuditService;

    public void requireAuthenticated() {
        if (!isAuthenticated(authentication())) {
            securityAuditService.recordDenied("AUTHENTICATED_ACCESS", "REQUEST", null, "Authentication is required.");
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Authentication is required.");
        }
    }

    public void requireAdmin() {
        requireAuthenticated();
        if (!isAdmin(authentication())) {
            securityAuditService.recordDenied("ADMIN_ACCESS", "ADMIN", "*", "Admin role is required.");
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Admin role is required.");
        }
    }

    /**
     * "예약 관리" 화면. 관리자가 아니면 토큰에 적힌 고객사의 예약만 다룬다.
     * 요청 헤더로 고객사를 고를 수 있는 배포 설정에서도 다른 고객사로 넘어가지 못한다.
     */
    public void requireBookingManager() {
        requireAuthenticated();
        Authentication authentication = authentication();
        if (isAdmin(authentication)) {
            return;
        }
        if (authentication.getAuthorities().stream()
                .noneMatch(authority -> BOOKING_MANAGER.equals(authority.getAuthority()))) {
            throw bookingManagementDenied("Booking manager role is required.");
        }
        if (authentication.getPrincipal() instanceof Jwt) {
            Object tenantId = detailsClaim(authentication, JwtTenantAuthorizationFilter.TENANT_CLAIMS);
            if (tenantId == null || !tenantId.toString().trim().equals(TenantContext.getTenantId())) {
                throw bookingManagementDenied("Tenant ownership mismatch.");
            }
        }
    }

    private ResponseStatusException bookingManagementDenied(String reason) {
        securityAuditService.recordDenied("BOOKING_MANAGEMENT_ACCESS", "TENANT", TenantContext.getTenantId(), reason);
        return new ResponseStatusException(HttpStatus.FORBIDDEN, reason);
    }

    public void requireCustomerAccess(String customerId) {
        requireAuthenticated();
        Authentication authentication = authentication();
        if (isAdmin(authentication)) {
            return;
        }
        String authenticatedCustomerId = customerId(authentication);
        if (authenticatedCustomerId == null || !authenticatedCustomerId.equals(customerId)) {
            securityAuditService.recordDenied("CUSTOMER_ACCESS", "CUSTOMER", customerId, "Customer ownership mismatch.");
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Customer ownership mismatch.");
        }
    }

    public void requireSellerAccess(String sellerId) {
        requireAuthenticated();
        Authentication authentication = authentication();
        if (isAdmin(authentication)) {
            return;
        }
        String authenticatedSellerId = sellerId(authentication);
        if (authenticatedSellerId != null && authenticatedSellerId.equals(sellerId)) {
            return;
        }
        String authenticatedUserId = userId(authentication);
        String authenticatedCustomerId = customerId(authentication);
        SellerProfile seller = sellerProfileRepository.findById(sellerId).orElse(null);
        if (seller != null
                && ((authenticatedUserId != null && authenticatedUserId.equals(seller.getOwnerUserId()))
                || (authenticatedCustomerId != null && authenticatedCustomerId.equals(seller.getOwnerCustomerId())))) {
            return;
        }
        securityAuditService.recordDenied("SELLER_ACCESS", "SELLER", sellerId, "Seller ownership mismatch.");
        throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Seller ownership mismatch.");
    }

    public void requirePaymentAccess(String paymentId) {
        requireAuthenticated();
        Authentication authentication = authentication();
        if (isAdmin(authentication)) {
            return;
        }
        PaymentRecord payment = paymentRecordRepository.findById(paymentId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Payment not found."));
        requireCustomerAccess(payment.getCustomerId());
    }

    public void requireReservationAccess(String reservationId) {
        requireAuthenticated();
        Authentication authentication = authentication();
        if (isAdmin(authentication)) {
            return;
        }
        InventoryReservationRecord reservation = reservationRepository.findByReservationId(reservationId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Reservation not found."));
        requireCustomerAccess(reservation.getCustomerId());
    }

    public void requireOrderAccess(String orderId) {
        requireAuthenticated();
        Authentication authentication = authentication();
        if (isAdmin(authentication)) {
            return;
        }
        OrderRecord order = orderRecordRepository.findById(orderId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Order not found."));
        requireCustomerAccess(order.getCustomerId());
    }
    public void requireWorkflowAccess(String workflowId) {
        requireAuthenticated();
        Authentication authentication = authentication();
        if (isAdmin(authentication)) {
            return;
        }
        TossPaymentIntent intent = tossPaymentIntentRepository.findByWorkflowId(workflowId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Workflow not found."));
        requireCustomerAccess(intent.getCustomerId());
    }

    public void requireTossIntentAccess(String intentId) {
        requireAuthenticated();
        Authentication authentication = authentication();
        if (isAdmin(authentication)) {
            return;
        }
        TossPaymentIntent intent = tossPaymentIntentRepository.findById(intentId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Toss payment intent not found."));
        requireCustomerAccess(intent.getCustomerId());
    }

    public void requireTossOrderAccess(String orderId) {
        requireAuthenticated();
        TossPaymentIntent intent = tossPaymentIntentRepository.findByOrderId(orderId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Toss payment intent not found."));
        requireCustomerAccess(intent.getCustomerId());
    }

    public EverySalePrincipal currentPrincipal() {
        requireAuthenticated();
        Authentication authentication = authentication();
        if (authentication.getPrincipal() instanceof EverySalePrincipal principal) {
            return principal;
        }
        return new EverySalePrincipal(
                userId(authentication),
                customerId(authentication),
                sellerId(authentication),
                authentication.getAuthorities().stream()
                        .map(GrantedAuthority::getAuthority)
                        .map(authority -> authority.startsWith("ROLE_") ? authority.substring(5) : authority)
                        .collect(java.util.stream.Collectors.toUnmodifiableSet())
        );
    }

    public String currentCustomerId() {
        EverySalePrincipal principal = currentPrincipal();
        if (principal.customerId() == null || principal.customerId().isBlank()) {
            securityAuditService.recordDenied(
                    "CUSTOMER_IDENTITY_REQUIRED",
                    "CUSTOMER",
                    null,
                    "Authenticated principal does not contain a customer identity."
            );
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Customer identity is required.");
        }
        return principal.customerId();
    }

    public CommerceActor currentCommerceActor() {
        EverySalePrincipal principal = currentPrincipal();
        String customerId = currentCustomerId();
        return new CommerceActor(principal.userId(), customerId);
    }

    private Authentication authentication() {
        return SecurityContextHolder.getContext().getAuthentication();
    }

    private boolean isAuthenticated(Authentication authentication) {
        return authentication != null
                && authentication.isAuthenticated()
                && !(authentication instanceof AnonymousAuthenticationToken);
    }

    private boolean isAdmin(Authentication authentication) {
        return isAuthenticated(authentication) && authentication.getAuthorities().stream()
                .map(GrantedAuthority::getAuthority)
                .anyMatch(authority -> "ROLE_ADMIN".equals(authority) || "SCOPE_admin".equals(authority));
    }

    private String customerId(Authentication authentication) {
        if (authentication.getPrincipal() instanceof EverySalePrincipal principal) {
            return principal.customerId();
        }
        Object claim = detailsClaim(authentication, "customerId", "customer_id", "cid");
        return claim != null ? claim.toString() : authentication.getName();
    }

    private String userId(Authentication authentication) {
        if (authentication.getPrincipal() instanceof EverySalePrincipal principal) {
            return principal.userId();
        }
        Object claim = detailsClaim(authentication, "userId", "user_id", "uid", "sub");
        return claim != null ? claim.toString() : authentication.getName();
    }

    private String sellerId(Authentication authentication) {
        if (authentication.getPrincipal() instanceof EverySalePrincipal principal) {
            return principal.sellerId();
        }
        Object claim = detailsClaim(authentication, "sellerId", "seller_id", "sid");
        return claim != null ? claim.toString() : null;
    }

    private Object detailsClaim(Authentication authentication, String... names) {
        if (authentication.getPrincipal() instanceof Jwt jwt) {
            for (String name : names) {
                Object value = jwt.getClaims().get(name);
                if (value != null && !value.toString().isBlank()) {
                    return value;
                }
            }
        }
        return null;
    }
}
