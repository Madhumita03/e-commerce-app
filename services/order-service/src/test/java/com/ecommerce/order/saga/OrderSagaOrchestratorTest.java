package com.ecommerce.order.saga;

import com.ecommerce.order.domain.entity.Order;
import com.ecommerce.order.domain.entity.OutboxEvent;
import com.ecommerce.order.repository.OrderRepository;
import com.ecommerce.order.repository.OutboxEventRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.*;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

import java.math.BigDecimal;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.BDDMockito.*;

/**
 * Unit tests for {@link OrderSagaOrchestrator}.
 *
 * Tests verify saga state transitions without real Kafka/DB.
 * JUnit 5.12 + Mockito 5.17 | SLF4J implicit.
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.STRICT_STUBS)
@DisplayName("OrderSagaOrchestrator – unit tests")
class OrderSagaOrchestratorTest {

    @Mock private OrderSagaRepository   sagaRepository;
    @Mock private OrderRepository       orderRepository;
    @Mock private OutboxEventRepository outboxEventRepository;
    @Spy  private ObjectMapper          objectMapper = new ObjectMapper();

    @InjectMocks private OrderSagaOrchestrator orchestrator;

    private final UUID sagaId  = UUID.randomUUID();
    private final UUID orderId = UUID.randomUUID();
    private final UUID userId  = UUID.randomUUID();

    private Order buildOrder() {
        return Order.builder()
            .id(orderId).userId(userId)
            .sagaId(sagaId).totalAmount(new BigDecimal("149.99"))
            .build();
    }

    private OrderSaga buildSaga(OrderSaga.SagaStep step) {
        OrderSaga saga = OrderSaga.builder()
            .sagaId(sagaId).orderId(orderId).userId(userId)
            .totalAmount(new BigDecimal("149.99")).build();
        // Advance to the requested step
        switch (step) {
            case STOCK_RESERVATION_PENDING -> saga.stockReservationPending();
            case PAYMENT_PENDING -> { saga.stockReserved(); saga.paymentPending(); }
            default -> {}
        }
        return saga;
    }

    // ── startSaga() ───────────────────────────────────────────────────────────

    @Nested
    @DisplayName("startSaga()")
    class StartSagaTests {

        @Test
        @DisplayName("persists OrderSaga and writes RESERVE_STOCK outbox event")
        void shouldPersistSagaAndQueueReserveStock() {
            Order order = buildOrder();
            given(sagaRepository.save(any(OrderSaga.class))).willAnswer(inv -> inv.getArgument(0));

            orchestrator.startSaga(order);

            // Verify saga created with correct initial state
            var sagaCaptor = ArgumentCaptor.forClass(OrderSaga.class);
            then(sagaRepository).should().save(sagaCaptor.capture());
            assertThat(sagaCaptor.getValue().getCurrentStep())
                .isEqualTo(OrderSaga.SagaStep.STOCK_RESERVATION_PENDING);
            assertThat(sagaCaptor.getValue().getStatus())
                .isEqualTo(OrderSaga.SagaStatus.IN_PROGRESS);

            // Verify outbox event written
            var outboxCaptor = ArgumentCaptor.forClass(OutboxEvent.class);
            then(outboxEventRepository).should().save(outboxCaptor.capture());
            assertThat(outboxCaptor.getValue().getTopic()).isEqualTo("stock-events");
            assertThat(outboxCaptor.getValue().getEventType()).isEqualTo("RESERVE_STOCK");
        }
    }

    // ── onStockResult() ──────────────────────────────────────────────────────

    @Nested
    @DisplayName("onStockResult()")
    class StockResultTests {

        @Test
        @DisplayName("stock reserved → updates saga to PAYMENT_PENDING and queues CHARGE_PAYMENT")
        void shouldAdvanceToPaymentPending_onStockSuccess() throws Exception {
            OrderSaga saga = buildSaga(OrderSaga.SagaStep.STOCK_RESERVATION_PENDING);
            given(sagaRepository.findBySagaId(sagaId)).willReturn(Optional.of(saga));
            given(sagaRepository.save(any())).willAnswer(inv -> inv.getArgument(0));

            String payload = "{\"sagaId\":\"%s\",\"success\":true}".formatted(sagaId);
            orchestrator.onStockResult(payload);

            assertThat(saga.getCurrentStep()).isEqualTo(OrderSaga.SagaStep.PAYMENT_PENDING);

            var captor = ArgumentCaptor.forClass(OutboxEvent.class);
            then(outboxEventRepository).should().save(captor.capture());
            assertThat(captor.getValue().getTopic()).isEqualTo("payment-events");
            assertThat(captor.getValue().getEventType()).isEqualTo("CHARGE_PAYMENT");
        }

        @Test
        @DisplayName("stock failure → triggers compensation without stock release")
        void shouldTriggerCompensation_onStockFailure() throws Exception {
            OrderSaga saga = buildSaga(OrderSaga.SagaStep.STOCK_RESERVATION_PENDING);
            given(sagaRepository.findBySagaId(sagaId)).willReturn(Optional.of(saga));
            given(sagaRepository.save(any())).willAnswer(inv -> inv.getArgument(0));
            given(orderRepository.findBySagaId(sagaId)).willReturn(Optional.of(buildOrder()));
            given(orderRepository.save(any())).willAnswer(inv -> inv.getArgument(0));

            String payload = "{\"sagaId\":\"%s\",\"success\":false,\"reason\":\"No stock\"}"
                .formatted(sagaId);
            orchestrator.onStockResult(payload);

            assertThat(saga.getStatus()).isEqualTo(OrderSaga.SagaStatus.COMPENSATED);
            // No stock to release, so order is cancelled directly
            then(orderRepository).should().save(any());
        }

        @Test
        @DisplayName("ignores event if saga not found")
        void shouldIgnore_whenSagaNotFound() throws Exception {
            given(sagaRepository.findBySagaId(any())).willReturn(Optional.empty());

            orchestrator.onStockResult("{\"sagaId\":\"%s\",\"success\":true}".formatted(sagaId));

            then(outboxEventRepository).should(never()).save(any());
        }

        @Test
        @DisplayName("ignores event if saga is in wrong step (idempotency)")
        void shouldIgnore_whenWrongStep() throws Exception {
            OrderSaga saga = buildSaga(OrderSaga.SagaStep.PAYMENT_PENDING); // already past stock step
            given(sagaRepository.findBySagaId(sagaId)).willReturn(Optional.of(saga));

            orchestrator.onStockResult("{\"sagaId\":\"%s\",\"success\":true}".formatted(sagaId));

            then(outboxEventRepository).should(never()).save(any());
        }
    }

    // ── onPaymentResult() ────────────────────────────────────────────────────

    @Nested
    @DisplayName("onPaymentResult()")
    class PaymentResultTests {

        @Test
        @DisplayName("payment success → confirms order, saga COMPLETED, queues ORDER_CONFIRMED notification")
        void shouldConfirmOrder_onPaymentSuccess() throws Exception {
            OrderSaga saga = buildSaga(OrderSaga.SagaStep.PAYMENT_PENDING);
            Order order    = buildOrder();
            given(sagaRepository.findBySagaId(sagaId)).willReturn(Optional.of(saga));
            given(sagaRepository.save(any())).willAnswer(inv -> inv.getArgument(0));
            given(orderRepository.findBySagaId(sagaId)).willReturn(Optional.of(order));
            given(orderRepository.save(any())).willAnswer(inv -> inv.getArgument(0));

            String payload = "{\"sagaId\":\"%s\",\"success\":true,\"transactionId\":\"pi_abc\"}"
                .formatted(sagaId);
            orchestrator.onPaymentResult(payload);

            assertThat(saga.getStatus()).isEqualTo(OrderSaga.SagaStatus.COMPLETED);
            assertThat(saga.getCurrentStep()).isEqualTo(OrderSaga.SagaStep.ORDER_CONFIRMED);
            assertThat(saga.getPaymentTransactionId()).isEqualTo("pi_abc");

            var captor = ArgumentCaptor.forClass(OutboxEvent.class);
            then(outboxEventRepository).should().save(captor.capture());
            assertThat(captor.getValue().getTopic()).isEqualTo("notification-events");
            assertThat(captor.getValue().getEventType()).isEqualTo("ORDER_CONFIRMED");
        }

        @Test
        @DisplayName("payment failure → triggers compensation with stock release")
        void shouldTriggerStockRelease_onPaymentFailure() throws Exception {
            OrderSaga saga = buildSaga(OrderSaga.SagaStep.PAYMENT_PENDING);
            given(sagaRepository.findBySagaId(sagaId)).willReturn(Optional.of(saga));
            given(sagaRepository.save(any())).willAnswer(inv -> inv.getArgument(0));

            String payload = "{\"sagaId\":\"%s\",\"success\":false,\"failureReason\":\"Declined\"}"
                .formatted(sagaId);
            orchestrator.onPaymentResult(payload);

            assertThat(saga.getStatus()).isEqualTo(OrderSaga.SagaStatus.COMPENSATING);

            var captor = ArgumentCaptor.forClass(OutboxEvent.class);
            then(outboxEventRepository).should().save(captor.capture());
            assertThat(captor.getValue().getTopic()).isEqualTo("stock-events");
            assertThat(captor.getValue().getEventType()).isEqualTo("RELEASE_STOCK");
        }
    }

    // ── onStockReleased() ────────────────────────────────────────────────────

    @Nested
    @DisplayName("onStockReleased()")
    class StockReleasedTests {

        @Test
        @DisplayName("completes compensation, cancels order, notifies customer")
        void shouldCompleteCompensation() throws Exception {
            OrderSaga saga = OrderSaga.builder()
                .sagaId(sagaId).orderId(orderId).userId(userId)
                .totalAmount(BigDecimal.TEN)
                .failureReason("Payment declined").build();
            saga.startCompensation("Payment declined");

            Order order = buildOrder();
            given(sagaRepository.findBySagaId(sagaId)).willReturn(Optional.of(saga));
            given(sagaRepository.save(any())).willAnswer(inv -> inv.getArgument(0));
            given(orderRepository.findBySagaId(sagaId)).willReturn(Optional.of(order));
            given(orderRepository.save(any())).willAnswer(inv -> inv.getArgument(0));

            orchestrator.onStockReleased("{\"sagaId\":\"%s\"}".formatted(sagaId));

            assertThat(saga.getStatus()).isEqualTo(OrderSaga.SagaStatus.COMPENSATED);

            var captor = ArgumentCaptor.forClass(OutboxEvent.class);
            then(outboxEventRepository).should().save(captor.capture());
            assertThat(captor.getValue().getEventType()).isEqualTo("ORDER_CANCELLED");
        }
    }

    // ── startSaga() fallback ─────────────────────────────────────────────────

    @Test
    @DisplayName("startSagaFallback cancels order when saga cannot start")
    void startSagaFallback_shouldCancelOrder() {
        Order order = buildOrder();
        given(orderRepository.findById(orderId)).willReturn(Optional.of(order));
        given(orderRepository.save(any())).willAnswer(inv -> inv.getArgument(0));

        orchestrator.startSagaFallback(order, new RuntimeException("DB down"));

        then(orderRepository).should().save(argThat(o ->
            o.getStatus() == Order.OrderStatus.CANCELLED));
    }
}
