package com.ecommerce.payment.resilience;

import com.ecommerce.payment.service.PaymentGateway;
import io.github.resilience4j.circuitbreaker.annotation.CircuitBreaker;
import io.github.resilience4j.retry.annotation.Retry;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.util.UUID;

/**
 * Circuit breaker wrapper around the Stripe payment gateway.
 *
 * <p>Stripe is an external third-party service: network hiccups, rate limits,
 * and maintenance windows can cause spikes in errors. The circuit breaker:
 * <ol>
 *   <li>Opens after 50% failure rate (configurable in application.yml)</li>
 *   <li>Waits 60s before probing recovery (longer because payment issues persist)</li>
 *   <li>Fallback: rejects immediately with DECLINED state so the saga can compensate</li>
 * </ol>
 *
 * <p>Pattern: Decorator + Circuit Breaker (Resilience4j).
 * <p>Logging: SLF4J {@code @Slf4j} – no logback imports.
 */
@Slf4j
@Component("resilientPaymentGateway")
@RequiredArgsConstructor
public class PaymentGatewayCircuitBreaker implements PaymentGateway {

    private final PaymentGateway delegate;  // injected as the real StripePaymentGateway

    @Override
    @CircuitBreaker(name = "stripeGateway", fallbackMethod = "chargeFallback")
    @Retry(name = "stripeGateway")
    public ChargeResult charge(UUID userId, BigDecimal amount, UUID orderId) {
        log.debug("Calling payment gateway via CB wrapper userId={} orderId={}", userId, orderId);
        return delegate.charge(userId, amount, orderId);
    }

    /**
     * Fallback: circuit open or retries exhausted.
     * Returns a synthetic FAILED result so the saga can execute the
     * compensating transaction (release stock, cancel order) immediately.
     */
    @SuppressWarnings("unused")
    public ChargeResult chargeFallback(UUID userId, BigDecimal amount, UUID orderId, Throwable ex) {
        log.error("Payment gateway CB OPEN – userId={} orderId={} cause={}",
            userId, orderId, ex.getMessage());
        return new ChargeResult(false, null,
            "Payment service temporarily unavailable – circuit breaker open");
    }
}
