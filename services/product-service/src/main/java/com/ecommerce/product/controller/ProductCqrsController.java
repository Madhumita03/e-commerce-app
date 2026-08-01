package com.ecommerce.product.controller;

import com.ecommerce.product.cqrs.command.handler.ProductCommandHandler;
import com.ecommerce.product.cqrs.command.model.CommandResult;
import com.ecommerce.product.cqrs.command.model.ProductCommands;
import com.ecommerce.product.cqrs.query.handler.ProductQueryHandler;
import com.ecommerce.product.cqrs.query.model.ProductQueries;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.UUID;

/**
 * CQRS-oriented product controller.
 *
 * <p>All write endpoints dispatch {@link ProductCommands} to {@link ProductCommandHandler}.
 * All read endpoints dispatch {@link ProductQueries} to {@link ProductQueryHandler}.
 *
 * <p>URL prefix {@code /v2/products} (separate from original {@code /products})
 * so both controllers coexist without breaking existing clients.
 *
 * <p>Logging: SLF4J {@code @Slf4j} – no logback imports.
 */
@Slf4j
@RestController
@RequestMapping("/v2/products")
@RequiredArgsConstructor
@Tag(name = "Products (CQRS)", description = "Product API with explicit Command/Query separation")
public class ProductCqrsController {

    private final ProductCommandHandler commandHandler;
    private final ProductQueryHandler   queryHandler;

    // =========================================================================
    // QUERY side – all read endpoints
    // =========================================================================

    @GetMapping("/{id}")
    @Operation(summary = "Get full product detail (Query side)",
               description = "Returns denormalised ProductDetailProjection with computed fields. " +
                             "Cached L1+L2. Routes to PostgreSQL replica.")
    public ResponseEntity<ProductQueries.ProductDetailProjection> getById(@PathVariable UUID id) {
        return ResponseEntity.ok(queryHandler.handle(
            new ProductQueries.GetProductByIdQuery(id)));
    }

    @GetMapping
    @Operation(summary = "Catalog listing by category (Query side)",
               description = "Returns compact ProductCatalogProjection. Paginated + sortable.")
    public ResponseEntity<ProductQueries.ProductPage<ProductQueries.ProductCatalogProjection>>
            listByCategory(@RequestParam Long categoryId,
                           @RequestParam(defaultValue = "0") int page,
                           @RequestParam(defaultValue = "20") int size,
                           @RequestParam(defaultValue = "name") String sortBy,
                           @RequestParam(defaultValue = "asc") String sortDir) {
        return ResponseEntity.ok(queryHandler.handle(
            new ProductQueries.GetProductsByCategoryQuery(categoryId, page, size, sortBy, sortDir)));
    }

    @GetMapping("/search")
    @Operation(summary = "Search products by keyword (Query side)")
    public ResponseEntity<List<ProductQueries.ProductCatalogProjection>> search(
            @RequestParam String q,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "10") int size) {
        return ResponseEntity.ok(queryHandler.handle(
            new ProductQueries.SearchProductsQuery(q, page, size)));
    }

    @GetMapping("/price-range")
    @Operation(summary = "Products in price range (Query side)")
    public ResponseEntity<ProductQueries.ProductPage<ProductQueries.ProductCatalogProjection>>
            byPriceRange(@RequestParam java.math.BigDecimal min,
                         @RequestParam java.math.BigDecimal max,
                         @RequestParam(required = false) Long categoryId,
                         @RequestParam(defaultValue = "0") int page,
                         @RequestParam(defaultValue = "20") int size) {
        return ResponseEntity.ok(queryHandler.handle(
            new ProductQueries.GetProductsByPriceRangeQuery(min, max, categoryId, page, size)));
    }

    @GetMapping("/admin/low-stock")
    @PreAuthorize("hasAnyRole('ADMIN','INVENTORY')")
    @SecurityRequirement(name = "bearerAuth")
    @Operation(summary = "Low stock products (ADMIN/INVENTORY)",
               description = "Returns products with stock at or below the threshold. Always fresh (no cache).")
    public ResponseEntity<List<ProductQueries.ProductInventoryProjection>> lowStock(
            @RequestParam(defaultValue = "10") int threshold) {
        return ResponseEntity.ok(queryHandler.handle(
            new ProductQueries.GetLowStockProductsQuery(threshold)));
    }

    // =========================================================================
    // COMMAND side – all write endpoints
    // =========================================================================

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    @PreAuthorize("hasRole('ADMIN')")
    @SecurityRequirement(name = "bearerAuth")
    @Operation(summary = "Create product – dispatches CreateProductCommand",
               description = "Returns 201 with entity ID on success. Body contains CommandResult.")
    public ResponseEntity<CommandResult> create(
            @Valid @RequestBody ProductCommands.CreateProductCommand cmd) {
        log.info("Dispatching CreateProductCommand sku={}", cmd.sku());
        CommandResult result = commandHandler.handle(cmd);
        if (result.isFailure()) {
            return ResponseEntity.status(HttpStatus.CONFLICT).body(result);
        }
        return ResponseEntity.status(HttpStatus.CREATED).body(result);
    }

    @PutMapping("/{id}")
    @PreAuthorize("hasRole('ADMIN')")
    @SecurityRequirement(name = "bearerAuth")
    @Operation(summary = "Update product – dispatches UpdateProductCommand")
    public ResponseEntity<CommandResult> update(@PathVariable UUID id,
            @Valid @RequestBody UpdateProductRequest request) {
        var cmd = new ProductCommands.UpdateProductCommand(
            id, request.name(), request.description(), request.price(),
            request.salePrice(), request.imageUrl(), request.vendorName());
        CommandResult result = commandHandler.handle(cmd);
        return result.isSuccess()
            ? ResponseEntity.ok(result)
            : ResponseEntity.status(HttpStatus.NOT_FOUND).body(result);
    }

    @DeleteMapping("/{id}")
    @PreAuthorize("hasRole('ADMIN')")
    @SecurityRequirement(name = "bearerAuth")
    @Operation(summary = "Delete product – dispatches DeleteProductCommand")
    public ResponseEntity<CommandResult> delete(@PathVariable UUID id) {
        CommandResult result = commandHandler.handle(
            new ProductCommands.DeleteProductCommand(id));
        return result.isSuccess()
            ? ResponseEntity.ok(result)
            : ResponseEntity.status(HttpStatus.NOT_FOUND).body(result);
    }

    @PatchMapping("/{id}/stock")
    @PreAuthorize("hasAnyRole('ADMIN','INVENTORY')")
    @SecurityRequirement(name = "bearerAuth")
    @Operation(summary = "Update stock – dispatches UpdateStockCommand",
               description = "delta > 0 = restock, delta < 0 = purchase/reserve")
    public ResponseEntity<CommandResult> updateStock(@PathVariable UUID id,
                                                      @RequestBody StockRequest request) {
        CommandResult result = commandHandler.handle(
            new ProductCommands.UpdateStockCommand(id, request.delta(),
                request.correlationId()));
        if (result.isFailure()) {
            // INSUFFICIENT_STOCK → 422, SERVICE_UNAVAILABLE → 503
            String code = ((CommandResult.Failure)result).errorCode();
            int status = "INSUFFICIENT_STOCK".equals(code) ? 422 : 503;
            return ResponseEntity.status(status).body(result);
        }
        return ResponseEntity.ok(result);
    }

    @PatchMapping("/{id}/status")
    @PreAuthorize("hasRole('ADMIN')")
    @SecurityRequirement(name = "bearerAuth")
    @Operation(summary = "Change product status – dispatches ChangeProductStatusCommand")
    public ResponseEntity<CommandResult> changeStatus(@PathVariable UUID id,
                                                       @RequestBody StatusRequest request) {
        CommandResult result = commandHandler.handle(
            new ProductCommands.ChangeProductStatusCommand(id, request.status(), request.reason()));
        return ResponseEntity.ok(result);
    }

    // ── Request records ───────────────────────────────────────────────────────

    record UpdateProductRequest(
        @jakarta.validation.constraints.NotBlank String name,
        String description,
        @jakarta.validation.constraints.NotNull java.math.BigDecimal price,
        java.math.BigDecimal salePrice,
        String imageUrl,
        String vendorName
    ) {}

    record StockRequest(int delta, String correlationId) {}

    record StatusRequest(
        com.ecommerce.product.domain.entity.Product.ProductStatus status,
        String reason
    ) {}
}
