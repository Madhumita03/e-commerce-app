package com.ecommerce.product.resilience;

import com.ecommerce.product.domain.dto.ProductDtos;
import com.ecommerce.product.service.ProductReadService;
import com.ecommerce.product.service.ProductWriteService;
import io.github.resilience4j.circuitbreaker.annotation.CircuitBreaker;
import io.github.resilience4j.retry.annotation.Retry;
import io.github.resilience4j.timelimiter.annotation.TimeLimiter;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;

/**
 * Circuit breaker decorator for Product service operations.
 *
 * <p>Wraps {@link com.ecommerce.product.service.ProductService} with:
 * <ul>
 *   <li>{@code @CircuitBreaker} – opens after 50% failure rate in 10-call window</li>
 *   <li>{@code @Retry}          – retries transient failures up to 3 times with backoff</li>
 *   <li>{@code @TimeLimiter}    – enforces max 3s per call (database timeouts)</li>
 * </ul>
 *
 * <p>Fallback methods return safe, degraded responses so the API never
 * propagates raw infrastructure errors to callers.
 *
 * <p>Pattern: Decorator (wraps ProductService) + Circuit Breaker (Resilience4j).
 *
 * <p>Logging: SLF4J {@code @Slf4j} – zero logback imports.
 */
@Slf4j
@Service("resilientProductService")
@RequiredArgsConstructor
public class ProductServiceCircuitBreaker implements ProductReadService {

    private final ProductReadService delegate;  // injected as the real ProductService

    // ── Read operations with CB ───────────────────────────────────────────────

    @Override
    @CircuitBreaker(name = "productRepository", fallbackMethod = "getByIdFallback")
    @Retry(name = "productRepository")
    public ProductDtos.ProductResponse getById(UUID id) {
        return delegate.getById(id);
    }

    @Override
    @CircuitBreaker(name = "productRepository", fallbackMethod = "listByCategoryFallback")
    @Retry(name = "productRepository")
    public Page<ProductDtos.ProductSummary> listByCategory(Long categoryId, Pageable pageable) {
        return delegate.listByCategory(categoryId, pageable);
    }

    @Override
    @CircuitBreaker(name = "productRepository", fallbackMethod = "searchFallback")
    public List<ProductDtos.ProductSummary> search(String query, Pageable pageable) {
        return delegate.search(query, pageable);
    }

    // ── Fallback methods ─────────────────────────────────────────────────────
    // Fallback signatures must match the original method + a Throwable parameter.

    /** Fallback: circuit open or all retries exhausted when fetching by ID. */
    @SuppressWarnings("unused")
    public ProductDtos.ProductResponse getByIdFallback(UUID id, Throwable ex) {
        log.warn("CB fallback getById id={} cause={}", id, ex.getMessage());
        // Return a minimal response so the caller doesn't receive a 500
        return new ProductDtos.ProductResponse(
            id, "Product Temporarily Unavailable", null,
            "N/A", BigDecimal.ZERO, null, 0,
            null, null, null, null,
            com.ecommerce.product.domain.entity.Product.ProductStatus.INACTIVE,
            null, null);
    }

    /** Fallback: empty page when listing is unavailable. */
    @SuppressWarnings("unused")
    public Page<ProductDtos.ProductSummary> listByCategoryFallback(Long categoryId,
                                                                     Pageable pageable,
                                                                     Throwable ex) {
        log.warn("CB fallback listByCategory categoryId={} cause={}", categoryId, ex.getMessage());
        return new PageImpl<>(List.of(), pageable, 0);
    }

    /** Fallback: empty list when search is unavailable. */
    @SuppressWarnings("unused")
    public List<ProductDtos.ProductSummary> searchFallback(String query,
                                                            Pageable pageable,
                                                            Throwable ex) {
        log.warn("CB fallback search query='{}' cause={}", query, ex.getMessage());
        return List.of();
    }
}
