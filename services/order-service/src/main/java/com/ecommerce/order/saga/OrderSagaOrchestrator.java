package com.ecommerce.order.saga;

import com.ecommerce.order.domain.entity.Order;
import com.ecommerce.order.domain.entity.OutboxEvent;
import com.ecommerce.order.repository.OrderRepository;
import com.ecommerce.order.repository.OutboxEventRepository;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.resilience4j.circuitbreaker.annotation.CircuitBreaker;
import io.github.resilience4j.retry.annotation.Retry;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;

/**
 * Order Saga Orchestrator – manages the complete distributed transaction
 * for placing an order.
 *
 * <p><b>Orchestration vs Choreography</b>:
 * This class uses the <em>Orchestration</em> variant where one central
 * coordinator controls all saga steps. This gives:
 * <ul>
 *   <li>Explicit, traceable saga state (stored in {@code order_sagas} table)</li>
 *   <li>Easy monitoring – query saga status at any time</li>
 *   <li>Retry logic per step without relying on consumer idempotency</li>
 * </ul>
 *
 * <p><b>Full saga flow</b>:
 * <pre>
 *  Step 1 – START:     Persist Order (PENDING) + OrderSaga (STARTED)
 *                      Publish RESERVE_STOCK command → stock-events
 *
 *  Step 2 – STOCK:     KafkaListener on stock-result-events
 *    [success]         Update saga → STOCK_RESERVED
 *                      Publish CHARGE_PAYMENT command → payment-events
 *    [failure]         Update saga → COMPENSATING
 *                      Publish CANCEL_ORDER event
 *
 *  Step 3 – PAYMENT:   KafkaListener on payment-result-events
 *    [success]         Order.confirm(), saga → ORDER_CONFIRMED (COMPLETED)
 *                      Publish ORDER_CONFIRMED to notification-events
 *    [failure]         Update saga → COMPENSATING
 *                      Publish RELEASE_STOCK command → stock-events (compensating tx)
 *
 *  Step 4 – COMPENSATE: KafkaListener on stock-released-events
 *                       Order.cancel(), saga → ORDER_CANCELLED (COMPENSATED)
 *                       Publish ORDER_CANCELLED to notification-events
 * </pre>
 *
 * <p>All writes to {@code order_sagas} and {@code outbox_events} happen in the
 * SAME DB transaction – atomicity guaranteed by {@code @Transactional}.
 *
 * <p>Resilience4j protects the critical outbox write path from DB failures.
 *
 * <p>Logging: SLF4J {@code @Slf4j} only – zero logback imports.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class OrderSagaOrchestrator {

    private static final int MAX_RETRIES   = 3;
    private static final int STALE_MINUTES = 5;

    private final OrderSagaRepository   sagaRepository;
    private final OrderRepository       orderRepository;
    private final OutboxEventRepository outboxEventRepository;
    private final ObjectMapper          objectMapper;

    // =========================================================================
    // STEP 1 – Start saga
    // =========================================================================

    /**
     * Called immediately after an Order is persisted.
     * Creates the saga record and writes the first command to the outbox
     * – all in the same DB transaction as the Order.
     *
     * @param order the newly persisted order
     */
    @Transactional
    @CircuitBreaker(name = "sagaOrchestrator", fallbackMethod = "startSagaFallback")
    @Retry(name = "sagaKafkaPublish")
    public void startSaga(Order order) {
        log.info("Starting saga sagaId={} orderId={}", order.getSagaId(), order.getId());

        // Persist saga state
        OrderSaga saga = OrderSaga.builder()
            .sagaId(order.getSagaId())
            .orderId(order.getId())
            .userId(order.getUserId())
            .totalAmount(order.getTotalAmount())
            .build();
        saga.stockReservationPending();
        sagaRepository.save(saga);

        // Write RESERVE_STOCK command to outbox (same TX as saga save)
        writeOutboxEvent(
            "stock-events",
            order.getSagaId().toString(),
            "RESERVE_STOCK",
            buildReserveStockPayload(order)
        );

        log.info("Saga STARTED – RESERVE_STOCK command queued sagaId={}", order.getSagaId());
    }

    // =========================================================================
    // STEP 2 – Stock reservation result
    // =========================================================================

    @KafkaListener(topics = "stock-result-events", groupId = "order-saga-orchestrator")
    @Transactional
    public void onStockResult(String payload) {
        try {
            JsonNode node    = objectMapper.readTree(payload);
            UUID     sagaId  = UUID.fromString(node.get("sagaId").asText());
            boolean  success = node.get("success").asBoolean();

            OrderSaga saga = findSaga(sagaId);
            if (saga == null) return;

            // Guard: only process if we're in the right step
            if (saga.getCurrentStep() != OrderSaga.SagaStep.STOCK_RESERVATION_PENDING) {
                log.warn("Unexpected stock result in step={} sagaId={}", saga.getCurrentStep(), sagaId);
                return;
            }

            if (success) {
                log.info("Stock reserved sagaId={} – proceeding to payment", sagaId);
                saga.stockReserved();
                saga.paymentPending();
                sagaRepository.save(saga);

                // Command: charge payment
                writeOutboxEvent(
                    "payment-events",
                    sagaId.toString(),
                    "CHARGE_PAYMENT",
                    buildPaymentPayload(saga)
                );
            } else {
                String reason = node.path("reason").asText("Insufficient stock");
                log.warn("Stock reservation FAILED sagaId={} reason={}", sagaId, reason);
                handleCompensation(saga, reason, false);
            }

        } catch (Exception e) {
            log.error("Error processing stock result: {}", e.getMessage(), e);
            throw new RuntimeException("Stock result processing failed", e);
        }
    }

    // =========================================================================
    // STEP 3 – Payment result
    // =========================================================================

    @KafkaListener(topics = "payment-result-events", groupId = "order-saga-orchestrator")
    @Transactional
    public void onPaymentResult(String payload) {
        try {
            JsonNode node          = objectMapper.readTree(payload);
            UUID     sagaId        = UUID.fromString(node.get("sagaId").asText());
            boolean  success       = node.get("success").asBoolean();
            String   transactionId = node.path("transactionId").asText(null);

            OrderSaga saga = findSaga(sagaId);
            if (saga == null) return;

            if (saga.getCurrentStep() != OrderSaga.SagaStep.PAYMENT_PENDING) {
                log.warn("Unexpected payment result in step={} sagaId={}", saga.getCurrentStep(), sagaId);
                return;
            }

            if (success) {
                log.info("Payment succeeded sagaId={} txId={}", sagaId, transactionId);
                saga.confirmOrder(transactionId);
                sagaRepository.save(saga);

                // Confirm the Order aggregate
                orderRepository.findBySagaId(sagaId).ifPresent(order -> {
                    order.confirm();
                    orderRepository.save(order);
                });

                // Notify customer (async via notification-service)
                writeOutboxEvent(
                    "notification-events",
                    sagaId.toString(),
                    "ORDER_CONFIRMED",
                    buildOrderConfirmedPayload(saga, transactionId)
                );
                log.info("Saga COMPLETED sagaId={}", sagaId);

            } else {
                String reason = node.path("failureReason").asText("Payment declined");
                log.warn("Payment FAILED sagaId={} reason={} – releasing stock", sagaId, reason);
                handleCompensation(saga, reason, true);   // true = stock was reserved, must release
            }

        } catch (Exception e) {
            log.error("Error processing payment result: {}", e.getMessage(), e);
            throw new RuntimeException("Payment result processing failed", e);
        }
    }

    // =========================================================================
    // STEP 4 – Stock release result (compensating transaction)
    // =========================================================================

    @KafkaListener(topics = "stock-released-events", groupId = "order-saga-orchestrator")
    @Transactional
    public void onStockReleased(String payload) {
        try {
            JsonNode node   = objectMapper.readTree(payload);
            UUID     sagaId = UUID.fromString(node.get("sagaId").asText());

            OrderSaga saga = findSaga(sagaId);
            if (saga == null) return;

            log.info("Stock released sagaId={} – completing compensation", sagaId);
            saga.compensationComplete();
            sagaRepository.save(saga);

            // Cancel the Order aggregate
            orderRepository.findBySagaId(sagaId).ifPresent(order -> {
                order.cancel(saga.getFailureReason());
                orderRepository.save(order);
            });

            // Notify customer of cancellation
            writeOutboxEvent(
                "notification-events",
                sagaId.toString(),
                "ORDER_CANCELLED",
                buildOrderCancelledPayload(saga)
            );
            log.info("Saga COMPENSATED sagaId={}", sagaId);

        } catch (Exception e) {
            log.error("Error processing stock release: {}", e.getMessage(), e);
            throw new RuntimeException("Stock release processing failed", e);
        }
    }

    // =========================================================================
    // Saga recovery – scheduled job to recover stale sagas after restarts
    // =========================================================================

    /**
     * Finds and re-triggers sagas that got stuck (e.g., after a service restart
     * between saving saga state and publishing the Kafka message).
     * Runs every 2 minutes.
     */
    @Scheduled(fixedDelay = 120_000)
    @Transactional
    public void recoverStaleSagas() {
        LocalDateTime cutoff = LocalDateTime.now().minusMinutes(STALE_MINUTES);
        List<OrderSaga> stale = sagaRepository.findStaleSagas(cutoff, MAX_RETRIES);

        if (stale.isEmpty()) return;
        log.info("Recovering {} stale sagas", stale.size());

        for (OrderSaga saga : stale) {
            try {
                saga.incrementRetry();
                sagaRepository.save(saga);
                retriggerStep(saga);
            } catch (Exception e) {
                log.error("Failed to recover saga sagaId={}: {}", saga.getSagaId(), e.getMessage());
                if (saga.getRetryCount() >= MAX_RETRIES) {
                    saga.markFailed("Max retries exceeded: " + e.getMessage());
                    sagaRepository.save(saga);
                    log.error("Saga FAILED after max retries sagaId={}", saga.getSagaId());
                }
            }
        }
    }

    // =========================================================================
    // Private helpers
    // =========================================================================

    private void handleCompensation(OrderSaga saga, String reason, boolean stockWasReserved) {
        saga.startCompensation(reason);
        sagaRepository.save(saga);

        if (stockWasReserved) {
            // Publish compensating transaction: release the reserved stock
            writeOutboxEvent(
                "stock-events",
                saga.getSagaId().toString(),
                "RELEASE_STOCK",
                buildReleaseStockPayload(saga)
            );
        } else {
            // Stock was never reserved; cancel immediately
            saga.compensationComplete();
            sagaRepository.save(saga);
            orderRepository.findBySagaId(saga.getSagaId()).ifPresent(order -> {
                order.cancel(reason);
                orderRepository.save(order);
            });
            writeOutboxEvent(
                "notification-events",
                saga.getSagaId().toString(),
                "ORDER_CANCELLED",
                buildOrderCancelledPayload(saga)
            );
        }
    }

    private void retriggerStep(OrderSaga saga) {
        log.info("Re-triggering saga step={} sagaId={}", saga.getCurrentStep(), saga.getSagaId());
        switch (saga.getCurrentStep()) {
            case STOCK_RESERVATION_PENDING ->
                orderRepository.findBySagaId(saga.getSagaId()).ifPresent(order ->
                    writeOutboxEvent("stock-events", saga.getSagaId().toString(),
                        "RESERVE_STOCK", buildReserveStockPayload(order)));
            case PAYMENT_PENDING ->
                writeOutboxEvent("payment-events", saga.getSagaId().toString(),
                    "CHARGE_PAYMENT", buildPaymentPayload(saga));
            case COMPENSATING ->
                writeOutboxEvent("stock-events", saga.getSagaId().toString(),
                    "RELEASE_STOCK", buildReleaseStockPayload(saga));
            default -> log.debug("No retrigger action for step={}", saga.getCurrentStep());
        }
    }

    private void writeOutboxEvent(String topic, String partitionKey,
                                   String eventType, String payload) {
        outboxEventRepository.save(OutboxEvent.builder()
            .topic(topic)
            .partitionKey(partitionKey)
            .eventType(eventType)
            .payload(payload)
            .build());
    }

    private OrderSaga findSaga(UUID sagaId) {
        return sagaRepository.findBySagaId(sagaId).orElseGet(() -> {
            log.error("OrderSaga not found sagaId={} – event may be out of order", sagaId);
            return null;
        });
    }

    // ── Payload builders ─────────────────────────────────────────────────────

    private String buildReserveStockPayload(Order order) {
        return """
            {"sagaId":"%s","orderId":"%s","items":%s}
            """.formatted(
            order.getSagaId(), order.getId(),
            order.getItems().stream()
                .map(i -> """
                    {"productId":"%s","quantity":%d,"sku":"%s"}
                    """.formatted(i.getProductId(), i.getQuantity(), i.getSku()).strip())
                .reduce("[", (a, b) -> a + (a.equals("[") ? "" : ",") + b) + "]"
        ).strip();
    }

    private String buildPaymentPayload(OrderSaga saga) {
        return """
            {"sagaId":"%s","orderId":"%s","userId":"%s","amount":%s}
            """.formatted(saga.getSagaId(), saga.getOrderId(),
            saga.getUserId(), saga.getTotalAmount()).strip();
    }

    private String buildReleaseStockPayload(OrderSaga saga) {
        return """
            {"sagaId":"%s","orderId":"%s"}
            """.formatted(saga.getSagaId(), saga.getOrderId()).strip();
    }

    private String buildOrderConfirmedPayload(OrderSaga saga, String transactionId) {
        return """
            {"eventType":"ORDER_CONFIRMED","sagaId":"%s","orderId":"%s",
             "userId":"%s","totalAmount":%s,"transactionId":"%s"}
            """.formatted(saga.getSagaId(), saga.getOrderId(), saga.getUserId(),
            saga.getTotalAmount(), transactionId).strip();
    }

    private String buildOrderCancelledPayload(OrderSaga saga) {
        return """
            {"eventType":"ORDER_CANCELLED","sagaId":"%s","orderId":"%s",
             "userId":"%s","reason":"%s"}
            """.formatted(saga.getSagaId(), saga.getOrderId(),
            saga.getUserId(), saga.getFailureReason()).strip();
    }

    // ── Circuit breaker fallback ─────────────────────────────────────────────

    @SuppressWarnings("unused")
    public void startSagaFallback(Order order, Throwable ex) {
        log.error("CRITICAL: Cannot start saga for orderId={} cause={}",
            order.getId(), ex.getMessage(), ex);
        // In production: alert on-call team via PagerDuty/Alertmanager
        // For now, mark order as failed so it doesn't remain in PENDING
        orderRepository.findById(order.getId()).ifPresent(o -> {
            o.cancel("Saga could not start: " + ex.getMessage());
            orderRepository.save(o);
        });
    }
}
