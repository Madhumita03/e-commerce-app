package com.ecommerce.product.cqrs.query.model;

import com.ecommerce.product.domain.entity.Product;
import io.swagger.v3.oas.annotations.media.Schema;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;

/**
 * CQRS Query models – read-model projections optimised for specific query use-cases.
 *
 * <p>Why separate from command DTOs?
 * <ul>
 *   <li>Queries can be denormalized for performance (e.g., include computed fields)</li>
 *   <li>Queries evolve independently from commands (different versioning cadence)</li>
 *   <li>Different clients need different projections (catalog page vs admin panel)</li>
 * </ul>
 *
 * <p>These projections are served from:
 * <ul>
 *   <li>L1 Caffeine cache (hot products)</li>
 *   <li>L2 Redis cache (warm products)</li>
 *   <li>PostgreSQL replica (cold / cache-miss)</li>
 * </ul>
 */
public final class ProductQueries {

    private ProductQueries() {}

    // ── Query objects (what is being asked) ───────────────────────────────────

    /** Query: get a single product's full details. */
    public record GetProductByIdQuery(UUID productId) {}

    /** Query: get a paginated list of products in a category. */
    public record GetProductsByCategoryQuery(
        Long categoryId,
        int page,
        int size,
        String sortBy,
        String sortDir
    ) {}

    /** Query: search products by name keyword. */
    public record SearchProductsQuery(
        String keyword,
        int page,
        int size
    ) {}

    /** Query: get products below a given stock threshold (for replenishment). */
    public record GetLowStockProductsQuery(int threshold) {}

    /** Query: get products by price range + optional category filter. */
    public record GetProductsByPriceRangeQuery(
        BigDecimal minPrice,
        BigDecimal maxPrice,
        Long categoryId,
        int page,
        int size
    ) {}

    // ── Read-model projections (query results) ────────────────────────────────

    /**
     * Full product detail projection – used on product detail pages.
     * Includes extra computed fields not present in the write model.
     */
    @Schema(description = "Full product detail with computed display fields")
    public record ProductDetailProjection(
        UUID id,
        String name,
        String description,
        String sku,
        BigDecimal price,
        BigDecimal salePrice,

        /** Computed: discount percentage if sale price exists. */
        Integer discountPercent,

        /** Computed: whether the product is on sale. */
        boolean onSale,

        Integer stockQuantity,

        /** Computed: availability status display text. */
        String availabilityStatus,

        Long categoryId,
        String categoryName,
        String imageUrl,
        String vendorName,
        Product.ProductStatus status,
        LocalDateTime createdAt,
        LocalDateTime updatedAt
    ) {
        /** Factory method to build from a domain entity. */
        public static ProductDetailProjection from(
                com.ecommerce.product.domain.entity.Product p,
                String categoryName) {

            boolean onSale = p.getSalePrice() != null &&
                p.getSalePrice().compareTo(p.getPrice()) < 0;
            Integer discountPct = null;
            if (onSale) {
                discountPct = p.getPrice().subtract(p.getSalePrice())
                    .multiply(BigDecimal.valueOf(100))
                    .divide(p.getPrice(), 0, java.math.RoundingMode.HALF_UP)
                    .intValue();
            }

            String availability = switch (p.getStatus()) {
                case ACTIVE ->
                    p.getStockQuantity() > 10 ? "In Stock" :
                    p.getStockQuantity() > 0  ? "Low Stock (" + p.getStockQuantity() + " left)" :
                    "Out of Stock";
                case OUT_OF_STOCK  -> "Out of Stock";
                case DISCONTINUED  -> "Discontinued";
                case INACTIVE      -> "Unavailable";
            };

            return new ProductDetailProjection(
                p.getId(), p.getName(), p.getDescription(), p.getSku(),
                p.getPrice(), p.getSalePrice(), discountPct, onSale,
                p.getStockQuantity(), availability,
                p.getCategoryId(), categoryName,
                p.getImageUrl(), p.getVendorName(), p.getStatus(),
                p.getCreatedAt(), p.getUpdatedAt());
        }
    }

    /**
     * Compact catalog listing projection – used on catalog/search result pages.
     * Minimal data – fast to serialize and transmit.
     */
    @Schema(description = "Compact product card for catalog listings")
    public record ProductCatalogProjection(
        UUID id,
        String name,
        String sku,
        BigDecimal displayPrice,   // sale price if available, else regular price
        BigDecimal originalPrice,  // always regular price
        boolean onSale,
        String imageUrl,
        boolean inStock,
        Product.ProductStatus status
    ) {
        public static ProductCatalogProjection from(com.ecommerce.product.domain.entity.Product p) {
            boolean hasSale = p.getSalePrice() != null &&
                p.getSalePrice().compareTo(p.getPrice()) < 0;
            return new ProductCatalogProjection(
                p.getId(), p.getName(), p.getSku(),
                hasSale ? p.getSalePrice() : p.getPrice(),
                p.getPrice(), hasSale, p.getImageUrl(),
                p.getStockQuantity() > 0, p.getStatus());
        }
    }

    /**
     * Admin inventory projection – includes stock and operational fields.
     * Only served to users with ADMIN/INVENTORY role.
     */
    @Schema(description = "Admin inventory view with operational data")
    public record ProductInventoryProjection(
        UUID id,
        String name,
        String sku,
        Integer stockQuantity,
        BigDecimal price,
        Long categoryId,
        Product.ProductStatus status,
        LocalDateTime updatedAt
    ) {}

    /**
     * Paginated query result wrapper.
     */
    public record ProductPage<T>(
        List<T> content,
        int page,
        int size,
        long totalElements,
        int totalPages,
        boolean first,
        boolean last
    ) {
        public static <T> ProductPage<T> from(org.springframework.data.domain.Page<T> page) {
            return new ProductPage<>(
                page.getContent(), page.getNumber(), page.getSize(),
                page.getTotalElements(), page.getTotalPages(),
                page.isFirst(), page.isLast());
        }
    }
}
