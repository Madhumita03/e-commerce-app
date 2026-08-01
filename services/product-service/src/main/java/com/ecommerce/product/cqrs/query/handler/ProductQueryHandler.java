package com.ecommerce.product.cqrs.query.handler;

import com.ecommerce.product.cqrs.query.model.ProductQueries;
import com.ecommerce.product.domain.entity.Product;
import com.ecommerce.product.repository.ProductRepository;
import com.ecommerce.product.service.ProductNotFoundException;
import io.github.resilience4j.circuitbreaker.annotation.CircuitBreaker;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.cache.annotation.Cacheable;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Optional;

/**
 * CQRS Query Handler for product reads.
 *
 * <p>Responsibility: handle all read queries against the product read model.
 * This is the "Q" side of CQRS – it serves optimised read-model projections.
 *
 * <p>Read-side optimisations:
 * <ul>
 *   <li>{@code @Transactional(readOnly = true)} – routes to PostgreSQL replica</li>
 *   <li>{@code @Cacheable} – L1 Caffeine + L2 Redis via {@link com.ecommerce.product.config.CacheConfig}</li>
 *   <li>Returns {@link ProductQueries} projections, never raw entities</li>
 *   <li>Projections include computed fields (discount %, availability text)</li>
 * </ul>
 *
 * <p>CQRS separation benefit: the query side can use a completely different
 * data source in the future (e.g., Elasticsearch, a denormalized read DB)
 * without affecting the command side.
 *
 * <p>Logging: SLF4J {@code @Slf4j} – zero logback imports.
 */
@Slf4j
@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)   // All queries are read-only → routed to replica
public class ProductQueryHandler {

    private final ProductRepository productRepository;

    // =========================================================================
    // Get single product
    // =========================================================================

    /**
     * Query: full product detail by ID.
     * Cached in Caffeine L1 (5 min) and Redis L2 (30 min).
     */
    @CircuitBreaker(name = "productRepository", fallbackMethod = "getByIdFallback")
    @Cacheable(value = "products", key = "'detail:' + #query.productId()")
    public ProductQueries.ProductDetailProjection handle(ProductQueries.GetProductByIdQuery query) {
        log.debug("QUERY GetProductById id={}", query.productId());

        Product product = productRepository.findById(query.productId())
            .orElseThrow(() -> new ProductNotFoundException(
                "Product not found: " + query.productId()));

        return ProductQueries.ProductDetailProjection.from(product, resolveCategoryName(product));
    }

    // =========================================================================
    // List by category (catalog page)
    // =========================================================================

    @CircuitBreaker(name = "productRepository", fallbackMethod = "listByCategoryFallback")
    @Cacheable(value = "product-list",
               key = "'cat:' + #query.categoryId() + ':' + #query.page() + ':' + #query.size()")
    public ProductQueries.ProductPage<ProductQueries.ProductCatalogProjection> handle(
            ProductQueries.GetProductsByCategoryQuery query) {

        log.debug("QUERY GetProductsByCategory categoryId={} page={}",
            query.categoryId(), query.page());

        Sort sort = Sort.by(
            "desc".equalsIgnoreCase(query.sortDir())
                ? Sort.Direction.DESC : Sort.Direction.ASC,
            Optional.ofNullable(query.sortBy()).orElse("name"));

        Pageable pageable = PageRequest.of(query.page(), query.size(), sort);
        Page<Product> page = productRepository.findByCategoryId(query.categoryId(), pageable);

        return ProductQueries.ProductPage.from(
            page.map(ProductQueries.ProductCatalogProjection::from));
    }

    // =========================================================================
    // Search
    // =========================================================================

    @CircuitBreaker(name = "productRepository", fallbackMethod = "searchFallback")
    public List<ProductQueries.ProductCatalogProjection> handle(
            ProductQueries.SearchProductsQuery query) {

        log.debug("QUERY SearchProducts keyword='{}' page={}", query.keyword(), query.page());
        Pageable pageable = PageRequest.of(query.page(), query.size());
        return productRepository.searchByName(query.keyword(), pageable).stream()
            .map(ProductQueries.ProductCatalogProjection::from)
            .toList();
    }

    // =========================================================================
    // Admin: low stock
    // =========================================================================

    /**
     * Query: products with stock below a threshold.
     * Used for inventory replenishment dashboards.
     * Not cached – must always be fresh.
     */
    public List<ProductQueries.ProductInventoryProjection> handle(
            ProductQueries.GetLowStockProductsQuery query) {

        log.debug("QUERY GetLowStockProducts threshold={}", query.threshold());
        return productRepository.findAll().stream()
            .filter(p -> p.getStockQuantity() <= query.threshold()
                && p.getStatus() == Product.ProductStatus.ACTIVE)
            .map(p -> new ProductQueries.ProductInventoryProjection(
                p.getId(), p.getName(), p.getSku(), p.getStockQuantity(),
                p.getPrice(), p.getCategoryId(), p.getStatus(), p.getUpdatedAt()))
            .toList();
    }

    // =========================================================================
    // Price range
    // =========================================================================

    @Cacheable(value = "product-list",
               key = "'price:' + #query.minPrice() + ':' + #query.maxPrice() + ':' + #query.categoryId()")
    public ProductQueries.ProductPage<ProductQueries.ProductCatalogProjection> handle(
            ProductQueries.GetProductsByPriceRangeQuery query) {

        log.debug("QUERY GetProductsByPriceRange min={} max={}", query.minPrice(), query.maxPrice());
        Pageable pageable = PageRequest.of(query.page(), query.size(), Sort.by("price"));
        Page<Product> page = productRepository
            .findByPriceRange(query.minPrice(), query.maxPrice(), query.categoryId(), pageable);
        return ProductQueries.ProductPage.from(
            page.map(ProductQueries.ProductCatalogProjection::from));
    }

    // =========================================================================
    // Fallbacks
    // =========================================================================

    @SuppressWarnings("unused")
    public ProductQueries.ProductDetailProjection getByIdFallback(
            ProductQueries.GetProductByIdQuery query, Throwable ex) {
        log.warn("CB fallback GetProductById id={} cause={}", query.productId(), ex.getMessage());
        throw new ProductNotFoundException("Product temporarily unavailable: " + query.productId());
    }

    @SuppressWarnings("unused")
    public ProductQueries.ProductPage<ProductQueries.ProductCatalogProjection> listByCategoryFallback(
            ProductQueries.GetProductsByCategoryQuery query, Throwable ex) {
        log.warn("CB fallback ListByCategory categoryId={}", query.categoryId());
        return new ProductQueries.ProductPage<>(List.of(), query.page(), query.size(), 0, 0, true, true);
    }

    @SuppressWarnings("unused")
    public List<ProductQueries.ProductCatalogProjection> searchFallback(
            ProductQueries.SearchProductsQuery query, Throwable ex) {
        log.warn("CB fallback Search keyword='{}'", query.keyword());
        return List.of();
    }

    // ── Private helpers ───────────────────────────────────────────────────────

    private String resolveCategoryName(Product product) {
        // In a full implementation, this would join with a Category lookup
        // Using a lightweight approach here to avoid N+1 queries
        return "Category-" + product.getCategoryId();
    }
}
