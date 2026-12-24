package com.example.payment.presentation.controller.v1;

import com.example.payment.application.service.booking.BookingCheckoutService;
import com.example.payment.application.service.booking.BookingView;
import lombok.RequiredArgsConstructor;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.servlet.support.ServletUriComponentsBuilder;

import jakarta.servlet.http.HttpServletResponse;

/**
 * 사람이 여는 결제 페이지와 그 페이지가 부르는 주소. API 키 대신 주소에 든 비밀값으로 예약 하나만 다룬다.
 * 우리 페이지만 쓰는 주소라 v1 계약에는 없다.
 */
@Controller
@RequestMapping("/pay/{checkoutToken}")
@RequiredArgsConstructor
class CheckoutPageController {

    private final BookingCheckoutService checkout;
    private final StrictJsonReader json;

    /** 요청을 받은 주소를 그대로 쓴다. 프록시 뒤에서는 프록시가 넘긴 주소다. */
    static String url(String checkoutToken) {
        return ServletUriComponentsBuilder.fromCurrentContextPath().path("/pay/{checkoutToken}")
                .buildAndExpand(checkoutToken).toUriString();
    }

    @GetMapping
    String page(HttpServletResponse response) {
        response.setHeader(HttpHeaders.CACHE_CONTROL, CacheControl.noStore().getHeaderValue());
        // 주소 자체가 비밀이라 다른 사이트에 넘기거나 검색에 노출하지 않는다.
        response.setHeader("Referrer-Policy", "strict-origin");
        response.setHeader("X-Robots-Tag", "noindex, nofollow");
        return "forward:/app/pay.html";
    }

    @GetMapping("/booking")
    ResponseEntity<CheckoutPageResponse> booking(@PathVariable String checkoutToken) {
        return respond(checkout.get(checkoutToken), null);
    }

    /** 이름과 연락처를 저장하고 결제창을 여는 값을 돌려준다. 무료 예약은 여기서 확정된다. */
    @PostMapping("/contact")
    ResponseEntity<CheckoutPageResponse> contact(@PathVariable String checkoutToken, @RequestBody byte[] body) {
        CheckoutContactInput contact = json.read(body, CheckoutContactInput.class).validated();
        var payment = checkout.enterContact(checkoutToken, contact.name(), contact.phone());
        return respond(checkout.get(checkoutToken), payment);
    }

    @PostMapping("/confirm")
    ResponseEntity<CheckoutPageResponse> confirm(@PathVariable String checkoutToken, @RequestBody byte[] body) {
        CheckoutConfirmInput payment = json.read(body, CheckoutConfirmInput.class).validated();
        return respond(checkout.confirmPayment(checkoutToken, payment.paymentKey(), payment.orderId(),
                payment.amount()), null);
    }

    private ResponseEntity<CheckoutPageResponse> respond(BookingView booking,
                                                         BookingCheckoutService.PaymentWindow payment) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(CheckoutPageResponse.of(booking, payment));
    }
}
