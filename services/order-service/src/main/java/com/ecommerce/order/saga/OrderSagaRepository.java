package com.ecommerce.order.saga;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Repository for {@link OrderSaga} – persisted saga state.
 *
 * <p>Queries support:
 * <ul>
 *   <li>Finding by saga/order ID for event-driven step transitions</li>
 *   <li>Finding stale IN_PROGRESS sagas for timeout/recovery processing</li>
 *   <li>Finding FAILED sagas for alerting/manual intervention</li>
 * </ul>
 */
@Repository
public interface OrderSagaRepository extends JpaRepository<OrderSaga, UUID> {

    Optional<OrderSaga> findByOrderId(UUID orderId);

    Optional<OrderSaga> findBySagaId(UUID sagaId);

    List<OrderSaga> findByStatus(OrderSaga.SagaStatus status);

    /**
     * Find stale in-progress sagas (started more than N minutes ago).
     * Used by a scheduled recovery job to handle sagas that got stuck
     * due to message loss or service restarts.
     */
    @Query("""
        SELECT s FROM OrderSaga s
        WHERE s.status = 'IN_PROGRESS'
          AND s.updatedAt < :cutoff
          AND s.retryCount < :maxRetries
        ORDER BY s.createdAt ASC
        """)
    List<OrderSaga> findStaleSagas(@Param("cutoff") LocalDateTime cutoff,
                                    @Param("maxRetries") int maxRetries);

    /** Sagas stuck in COMPENSATING state (compensation failed). */
    @Query("""
        SELECT s FROM OrderSaga s
        WHERE s.status = 'COMPENSATING'
          AND s.updatedAt < :cutoff
        """)
    List<OrderSaga> findStuckCompensations(@Param("cutoff") LocalDateTime cutoff);
}
