package com.ecommerce.gateway.circuitbreaker;

import org.junit.jupiter.api.*;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.HttpStatus;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;

import java.util.Map;

import static org.assertj.core.api.Assertions.*;

/**
 * Unit tests for the Gateway Circuit Breaker fallback controller.
 * JUnit 5.12 | No Mockito needed – pure unit tests.
 * SLF4J implicit via @Slf4j in production class.
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("CircuitBreakerFallbackController – unit tests")
class CircuitBreakerFallbackControllerTest {

    private final CircuitBreakerFallbackController controller =
        new CircuitBreakerFallbackController();

    @Nested
    @DisplayName("Generic fallback()")
    class GenericFallbackTests {

        @ParameterizedTest
        @ValueSource(strings = {"product-service", "order-service", "payment-service", "ai-service"})
        @DisplayName("returns 503 with circuit state OPEN for any service")
        void shouldReturn503WithOpenState(String service) {
            var request  = MockServerHttpRequest.get("/fallback/" + service).build();
            var exchange = MockServerWebExchange.from(request);

            Map<String, Object> result = controller.fallback(exchange, service).block();

            assertThat(result).isNotNull();
            assertThat(result.get("status")).isEqualTo(503);
            assertThat(result.get("circuitState")).isEqualTo("OPEN");
            assertThat(result.get("service")).isEqualTo(service);
            assertThat(result.get("retryAfter")).isEqualTo("15s");
            assertThat(result.get("timestamp")).isNotNull();
            assertThat(exchange.getResponse().getStatusCode())
                .isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
        }

        @Test
        @DisplayName("error message includes service name")
        void shouldIncludeServiceNameInMessage() {
            var exchange = MockServerWebExchange.from(
                MockServerHttpRequest.get("/fallback/search-service").build());

            Map<String, Object> result = controller.fallback(exchange, "search-service").block();

            assertThat(result).isNotNull();
            assertThat(result.get("message").toString()).contains("search-service");
        }
    }

    @Nested
    @DisplayName("Product-specific fallback")
    class ProductFallbackTests {

        @Test
        @DisplayName("product fallback returns 503 with product-specific message")
        void shouldReturnProductSpecificFallback() {
            var exchange = MockServerWebExchange.from(
                MockServerHttpRequest.get("/fallback/product-service").build());

            Map<String, Object> result = controller.productFallback(exchange).block();

            assertThat(result).isNotNull();
            assertThat(result.get("status")).isEqualTo(503);
            assertThat(result.get("service")).isEqualTo("product-service");
            assertThat(result.get("message").toString()).contains("catalog");
        }
    }

    @Nested
    @DisplayName("AI-specific fallback")
    class AiFallbackTests {

        @Test
        @DisplayName("AI fallback returns 503 with AI-specific message")
        void shouldReturnAiSpecificFallback() {
            var exchange = MockServerWebExchange.from(
                MockServerHttpRequest.get("/fallback/ai-service").build());

            Map<String, Object> result = controller.aiFallback(exchange).block();

            assertThat(result).isNotNull();
            assertThat(result.get("service")).isEqualTo("ai-service");
            assertThat(result.get("message").toString()).contains("AI");
        }
    }

    @Nested
    @DisplayName("Order-specific fallback")
    class OrderFallbackTests {

        @Test
        @DisplayName("order fallback returns 503 with order-specific message")
        void shouldReturnOrderSpecificFallback() {
            var exchange = MockServerWebExchange.from(
                MockServerHttpRequest.get("/fallback/order-service").build());

            Map<String, Object> result = controller.orderFallback(exchange).block();

            assertThat(result).isNotNull();
            assertThat(result.get("service")).isEqualTo("order-service");
            assertThat(result.get("message").toString()).contains("cart");
        }
    }
}
