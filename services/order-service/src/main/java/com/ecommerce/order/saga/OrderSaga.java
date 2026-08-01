package com.ecommerce.order.saga;

import jakarta.persistence.*;
import lombok.*;
import org.hibernate.annotations.CreationTimestamp;
import org.hibernate.annotations.UpdateTimestamp;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.UUID;

/**
 * Persisted saga state for order placement.
 *
 * <p>Why persist the saga?
 * Without a persistent record, a service restart during step 2 (stock reservation)
 * would leave the saga in an unknown state — stock might be reserved but the order
 * could never be confirmed or compensated.
 *
 * <p>The {@link SagaStep} enum models the exact step the saga is currently at.
 * The orchestrator always transitions from one step to the next atomically
 * (saga state update + outbox event write in the same DB transaction).
 *
 * <p>Pattern: Saga (Orchestration variant for explicit state tracking).
 *
 * <p>Saga lifecycle:
 * <pre>
 *   STARTED
 *     │ → stock-events (RESERVE_STOCK)
 *   STOCK_RESERVATION_PENDING
 *     │ success → payment-events (CHARGE)
 *   PAYMENT_PENDING
 *     │ success → ORDER_CONFIRMED (terminal)
 *     │ failure → stock-events (RELEASE_STOCK) → COMPENSATING
 *   COMPENSATING
 *     │ done    → ORDER_CANCELLED (terminal)
 *   FAILED (terminal – manual intervention needed after max retries)
 * </pre>
 */
@Entity
@Table(name = "order_sagas", indexes = {
    @Index(name = "idx_saga_order_id", columnList = "order_id", unique = true),
    @Index(name = "idx_saga_status",   columnList = "status")
})
@Getter @Setter @Builder @NoArgsConstructor @AllArgsConstructor
public class OrderSaga {

    @Id
    @Column(name = "saga_id")
    private UUID sagaId;

    @Column(name = "order_id", nullable = false, unique = true)
    private UUID orderId;

    @Column(name = "user_id", nullable = false)
    private UUID userId;

    @Column(name = "total_amount", nullable = false, precision = 12, scale = 2)
    private BigDecimal totalAmount;

    /**
     * Current step of the saga.
     * Stored as VARCHAR so it's human-readable in the DB.
     */
    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 50)
    @Builder.Default
    private SagaStep currentStep = SagaStep.STARTED;

    /**
     * Overall saga status (running / terminal).
     */
    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 30)
    @Builder.Default
    private SagaStatus status = SagaStatus.IN_PROGRESS;

    /** Reason for failure (populated when status = FAILED or COMPENSATED). */
    @Column(name = "failure_reason", length = 500)
    private String failureReason;

    /** Number of times this saga has been retried (circuit breaker aware). */
    @Builder.Default
    @Column(name = "retry_count")
    private int retryCount = 0;

    /** Stripe transaction ID – set after successful payment. */
    @Column(name = "payment_transaction_id", length = 200)
    private String paymentTransactionId;

    @CreationTimestamp
    @Column(name = "created_at", updatable = false)
    private LocalDateTime createdAt;

    @UpdateTimestamp
    @Column(name = "updated_at")
    private LocalDateTime updatedAt;

    @Version
    private Long version;  // Optimistic locking – prevent concurrent saga updates

    // ── Step transitions ──────────────────────────────────────────────────────

    public void stockReservationPending() {
        this.currentStep = SagaStep.STOCK_RESERVATION_PENDING;
    }

    public void stockReserved() {
        this.currentStep = SagaStep.STOCK_RESERVED;
    }

    public void paymentPending() {
        this.currentStep = SagaStep.PAYMENT_PENDING;
    }

    public void confirmOrder(String transactionId) {
        this.currentStep = SagaStep.ORDER_CONFIRMED;
        this.status      = SagaStatus.COMPLETED;
        this.paymentTransactionId = transactionId;
    }

    public void startCompensation(String reason) {
        this.currentStep   = SagaStep.COMPENSATING;
        this.status        = SagaStatus.COMPENSATING;
        this.failureReason = reason;
    }

    public void compensationComplete() {
        this.currentStep = SagaStep.ORDER_CANCELLED;
        this.status      = SagaStatus.COMPENSATED;
    }

    public void markFailed(String reason) {
        this.status        = SagaStatus.FAILED;
        this.failureReason = reason;
    }

    public void incrementRetry() {
        this.retryCount++;
    }

    // ── Enums ─────────────────────────────────────────────────────────────────

    public enum SagaStep {
        STARTED,
        STOCK_RESERVATION_PENDING,
        STOCK_RESERVED,
        PAYMENT_PENDING,
        ORDER_CONFIRMED,
        COMPENSATING,
        ORDER_CANCELLED
    }

    public enum SagaStatus {
        IN_PROGRESS,
        COMPLETED,
        COMPENSATING,
        COMPENSATED,
        FAILED
    }
}
