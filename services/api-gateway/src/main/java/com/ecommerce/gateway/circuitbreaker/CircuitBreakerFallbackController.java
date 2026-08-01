package com.ecommerce.gateway.circuitbreaker;

import lombok.extern.slf4j.Slf4j;
import org.springframework.cloud.gateway.support.ServerWebExchangeUtils;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

import java.net.URI;
import java.time.Instant;
import java.util.Map;

/**
 * Fallback controller for Spring Cloud Gateway circuit breakers.
 *
 * <p>When Resilience4j opens the circuit for a downstream service, the gateway
 * forwards the request to {@code /fallback/**} instead of returning an error.
 * This controller returns structured JSON fallback responses so the caller
 * receives a meaningful message rather than a raw 503.
 *
 * <p>Pattern: Circuit Breaker (Resilience4j) + Fallback (graceful degradation).
 *
 * <p>Gateway route config (in application.yml) wires this via:
 * <pre>
 *   filters:
 *     - name: CircuitBreaker
 *       args:
 *         name: product-service
 *         fallbackUri: forward:/fallback/product-service
 * </pre>
 *
 * <p>Logging: SLF4J {@code @Slf4j} – no logback imports.
 */
@Slf4j
@RestController
public class CircuitBreakerFallbackController {

    /**
     * Generic fallback – extracts the originating service name from the path
     * and returns a 503 response with circuit-breaker metadata.
     */
    @RequestMapping("/fallback/{service}")
    public Mono<Map<String, Object>> fallback(ServerWebExchange exchange,
                                               org.springframework.web.bind.annotation.PathVariable("service") String service) {

        URI originalUri = exchange.getAttribute(
            ServerWebExchangeUtils.GATEWAY_ORIGINAL_REQUEST_URL_ATTR) != null
            ? exchange.getAttribute(ServerWebExchangeUtils.GATEWAY_ORIGINAL_REQUEST_URL_ATTR)
            : exchange.getRequest().getURI();

        String method = exchange.getRequest().getMethod() != null
            ? exchange.getRequest().getMethod().name() : "UNKNOWN";

        log.warn("Circuit breaker OPEN for service={} method={} path={}",
            service, method, originalUri);

        exchange.getResponse().setStatusCode(HttpStatus.SERVICE_UNAVAILABLE);
        exchange.getResponse().getHeaders().setContentType(MediaType.APPLICATION_JSON);

        // Return a structured fallback payload so clients can detect CB state
        Map<String, Object> body = Map.of(
            "status",        503,
            "error",         "Service Temporarily Unavailable",
            "message",       "The " + service + " is temporarily unavailable. Please try again shortly.",
            "service",       service,
            "circuitState",  "OPEN",
            "timestamp",     Instant.now().toString(),
            "retryAfter",    "15s"
        );

        return Mono.just(body);
    }

    /** Specific fallback for the product service – returns an empty catalog hint. */
    @RequestMapping("/fallback/product-service")
    public Mono<Map<String, Object>> productFallback(ServerWebExchange exchange) {
        log.warn("Product service circuit breaker OPEN");
        exchange.getResponse().setStatusCode(HttpStatus.SERVICE_UNAVAILABLE);
        return Mono.just(Map.of(
            "status", 503,
            "error",  "Product service unavailable",
            "message", "Product catalog is temporarily unavailable. Please try again in a few seconds.",
            "service", "product-service",
            "circuitState", "OPEN",
            "timestamp", Instant.now().toString()
        ));
    }

    /** Specific fallback for the AI service – AI chatbot degraded gracefully. */
    @RequestMapping("/fallback/ai-service")
    public Mono<Map<String, Object>> aiFallback(ServerWebExchange exchange) {
        log.warn("AI service circuit breaker OPEN");
        exchange.getResponse().setStatusCode(HttpStatus.SERVICE_UNAVAILABLE);
        return Mono.just(Map.of(
            "status", 503,
            "error",  "AI assistant unavailable",
            "message", "Our AI assistant is temporarily unavailable. Please browse the catalog manually or try again later.",
            "service", "ai-service",
            "circuitState", "OPEN",
            "timestamp", Instant.now().toString()
        ));
    }

    /** Specific fallback for the order service. */
    @RequestMapping("/fallback/order-service")
    public Mono<Map<String, Object>> orderFallback(ServerWebExchange exchange) {
        log.warn("Order service circuit breaker OPEN");
        exchange.getResponse().setStatusCode(HttpStatus.SERVICE_UNAVAILABLE);
        return Mono.just(Map.of(
            "status", 503,
            "error",  "Order service unavailable",
            "message", "Order processing is temporarily unavailable. Your cart is safe – please try again in a moment.",
            "service", "order-service",
            "circuitState", "OPEN",
            "timestamp", Instant.now().toString()
        ));
    }
}
