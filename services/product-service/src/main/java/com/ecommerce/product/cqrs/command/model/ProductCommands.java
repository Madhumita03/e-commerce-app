package com.ecommerce.product.cqrs.command.model;

import jakarta.validation.constraints.*;

import java.math.BigDecimal;
import java.util.UUID;

/**
 * CQRS Command models – immutable intent objects that represent
 * "something the system should do" (mutations only).
 *
 * <p>Commands are distinct from DTOs:
 * <ul>
 *   <li>DTOs cross API boundaries (request/response shaped for HTTP)</li>
 *   <li>Commands cross the domain boundary (shaped for business logic)</li>
 * </ul>
 *
 * <p>Every command carries enough context to be executed independently
 * and is validated before being dispatched to a command handler.
 *
 * <p>Using Java 21 records for immutability – commands must never be mutated.
 */
public final class ProductCommands {

    private ProductCommands() {}

    /** Command: create a new product in the catalog. */
    public record CreateProductCommand(
        @NotBlank @Size(min = 2, max = 255) String name,
        String description,
        @NotBlank @Size(max = 100) String sku,
        @NotNull @DecimalMin("0.01") BigDecimal price,
        BigDecimal salePrice,
        @NotNull @Min(0) Integer stockQuantity,
        @NotNull Long categoryId,
        String imageUrl,
        String vendorName
    ) {}

    /** Command: update an existing product's mutable fields. */
    public record UpdateProductCommand(
        @NotNull UUID productId,
        @NotBlank @Size(min = 2, max = 255) String name,
        String description,
        @NotNull @DecimalMin("0.01") BigDecimal price,
        BigDecimal salePrice,
        String imageUrl,
        String vendorName
    ) {}

    /** Command: delete a product (soft-delete → DISCONTINUED status). */
    public record DeleteProductCommand(
        @NotNull UUID productId
    ) {}

    /**
     * Command: adjust stock quantity.
     * Positive delta = restock; negative delta = purchase/reserve.
     */
    public record UpdateStockCommand(
        @NotNull UUID productId,
        @NotNull int delta,

        /** Correlation ID for distributed tracing across services. */
        String correlationId
    ) {}

    /** Command: mark a product out of stock explicitly. */
    public record MarkOutOfStockCommand(
        @NotNull UUID productId,
        String reason
    ) {}

    /** Command: activate or deactivate a product. */
    public record ChangeProductStatusCommand(
        @NotNull UUID productId,
        @NotNull com.ecommerce.product.domain.entity.Product.ProductStatus newStatus,
        String reason
    ) {}
}
