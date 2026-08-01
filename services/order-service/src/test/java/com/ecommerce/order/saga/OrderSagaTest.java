package com.ecommerce.order.saga;

import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.math.BigDecimal;
import java.util.UUID;

import static org.assertj.core.api.Assertions.*;

/**
 * Unit tests for {@link OrderSaga} state machine transitions.
 * Pure JUnit 5.12 – no mocks needed (entity has no external dependencies).
 */
@DisplayName("OrderSaga – state machine unit tests")
class OrderSagaTest {

    private OrderSaga buildSaga() {
        return OrderSaga.builder()
            .sagaId(UUID.randomUUID())
            .orderId(UUID.randomUUID())
            .userId(UUID.randomUUID())
            .totalAmount(new BigDecimal("99.99"))
            .build();
    }

    @Nested
    @DisplayName("Step transitions")
    class StepTransitionTests {

        @Test
        @DisplayName("default state is STARTED / IN_PROGRESS")
        void shouldHaveCorrectDefaultState() {
            OrderSaga saga = buildSaga();
            assertThat(saga.getCurrentStep()).isEqualTo(OrderSaga.SagaStep.STARTED);
            assertThat(saga.getStatus()).isEqualTo(OrderSaga.SagaStatus.IN_PROGRESS);
        }

        @Test
        @DisplayName("stockReservationPending() transitions to STOCK_RESERVATION_PENDING")
        void shouldTransitionToStockReservationPending() {
            OrderSaga saga = buildSaga();
            saga.stockReservationPending();
            assertThat(saga.getCurrentStep())
                .isEqualTo(OrderSaga.SagaStep.STOCK_RESERVATION_PENDING);
            assertThat(saga.getStatus()).isEqualTo(OrderSaga.SagaStatus.IN_PROGRESS);
        }

        @Test
        @DisplayName("paymentPending() transitions to PAYMENT_PENDING")
        void shouldTransitionToPaymentPending() {
            OrderSaga saga = buildSaga();
            saga.stockReserved();
            saga.paymentPending();
            assertThat(saga.getCurrentStep()).isEqualTo(OrderSaga.SagaStep.PAYMENT_PENDING);
        }

        @Test
        @DisplayName("confirmOrder() transitions to ORDER_CONFIRMED / COMPLETED")
        void shouldTransitionToCompleted() {
            OrderSaga saga = buildSaga();
            saga.stockReserved();
            saga.paymentPending();
            saga.confirmOrder("pi_abc123");

            assertThat(saga.getCurrentStep()).isEqualTo(OrderSaga.SagaStep.ORDER_CONFIRMED);
            assertThat(saga.getStatus()).isEqualTo(OrderSaga.SagaStatus.COMPLETED);
            assertThat(saga.getPaymentTransactionId()).isEqualTo("pi_abc123");
        }

        @Test
        @DisplayName("startCompensation() transitions to COMPENSATING")
        void shouldTransitionToCompensating() {
            OrderSaga saga = buildSaga();
            saga.stockReservationPending();
            saga.startCompensation("Payment declined");

            assertThat(saga.getCurrentStep()).isEqualTo(OrderSaga.SagaStep.COMPENSATING);
            assertThat(saga.getStatus()).isEqualTo(OrderSaga.SagaStatus.COMPENSATING);
            assertThat(saga.getFailureReason()).isEqualTo("Payment declined");
        }

        @Test
        @DisplayName("compensationComplete() transitions to ORDER_CANCELLED / COMPENSATED")
        void shouldTransitionToCompensated() {
            OrderSaga saga = buildSaga();
            saga.startCompensation("reason");
            saga.compensationComplete();

            assertThat(saga.getCurrentStep()).isEqualTo(OrderSaga.SagaStep.ORDER_CANCELLED);
            assertThat(saga.getStatus()).isEqualTo(OrderSaga.SagaStatus.COMPENSATED);
        }

        @Test
        @DisplayName("markFailed() sets status to FAILED with reason")
        void shouldMarkFailed() {
            OrderSaga saga = buildSaga();
            saga.markFailed("Max retries exceeded");

            assertThat(saga.getStatus()).isEqualTo(OrderSaga.SagaStatus.FAILED);
            assertThat(saga.getFailureReason()).isEqualTo("Max retries exceeded");
        }

        @Test
        @DisplayName("incrementRetry() increments counter each call")
        void shouldIncrementRetryCounter() {
            OrderSaga saga = buildSaga();
            assertThat(saga.getRetryCount()).isEqualTo(0);
            saga.incrementRetry();
            saga.incrementRetry();
            assertThat(saga.getRetryCount()).isEqualTo(2);
        }
    }

    @Nested
    @DisplayName("isSuccess / isFailure convenience")
    class StatusConvenienceTests {

        @Test
        @DisplayName("COMPLETED saga reports success correctly")
        void completedSagaShouldSucceed() {
            OrderSaga saga = buildSaga();
            saga.stockReserved();
            saga.paymentPending();
            saga.confirmOrder("tx-001");

            assertThat(saga.getStatus()).isEqualTo(OrderSaga.SagaStatus.COMPLETED);
        }

        @ParameterizedTest
        @EnumSource(value = OrderSaga.SagaStatus.class, names = {"COMPENSATED", "FAILED"})
        @DisplayName("terminal failure statuses are not IN_PROGRESS")
        void failureStatusesShouldNotBeInProgress(OrderSaga.SagaStatus failStatus) {
            OrderSaga saga = buildSaga();
            if (failStatus == OrderSaga.SagaStatus.FAILED) {
                saga.markFailed("test");
            } else {
                saga.startCompensation("test");
                saga.compensationComplete();
            }
            assertThat(saga.getStatus()).isNotEqualTo(OrderSaga.SagaStatus.IN_PROGRESS);
        }
    }
}
