package com.ecommerce.product.cqrs.command.handler;

import com.ecommerce.product.cqrs.command.model.CommandResult;
import com.ecommerce.product.cqrs.command.model.ProductCommands;
import com.ecommerce.product.domain.dto.ProductDtos;
import com.ecommerce.product.domain.entity.Product;
import com.ecommerce.product.event.ProductEvent;
import com.ecommerce.product.repository.ProductRepository;
import com.ecommerce.product.service.*;
import io.github.resilience4j.circuitbreaker.annotation.CircuitBreaker;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.cache.annotation.CacheEvict;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.UUID;

/**
 * CQRS Command Handler for product mutations.
 *
 * <p>Responsibility: execute write commands against the Product domain.
 * This class is the "C" side of CQRS – it handles commands that change state.
 *
 * <p>Key design decisions:
 * <ul>
 *   <li>Each command method is a discrete unit of work with its own transaction.</li>
 *   <li>Commands validate business rules (no duplicate SKU, sufficient stock).</li>
 *   <li>After state change, events are published to Kafka for async read-model update.</li>
 *   <li>Returns {@link CommandResult} – never raw domain objects.</li>
 * </ul>
 *
 * <p>The {@link ProductService} (which implements {@link ProductReadService} +
 * {@link ProductWriteService}) still exists for backward compatibility.
 * The command handler adds the explicit CQRS layer on top.
 *
 * <p>Logging: SLF4J {@code @Slf4j} – no logback imports.
 */
@Slf4j
@Service
@RequiredArgsConstructor
@Transactional
public class ProductCommandHandler {

    private final ProductRepository               productRepository;
    private final KafkaTemplate<String, ProductEvent> kafkaTemplate;
    private final ProductMapper                   productMapper;
    private final PricingStrategy                 pricingStrategy;

    // =========================================================================
    // CREATE
    // =========================================================================

    /**
     * Handle {@link ProductCommands.CreateProductCommand}.
     *
     * @return {@link CommandResult.Success} with the new product ID,
     *         or {@link CommandResult.Failure} if SKU is duplicate.
     */
    @CircuitBreaker(name = "productRepository", fallbackMethod = "createFallback")
    public CommandResult handle(ProductCommands.CreateProductCommand cmd) {
        log.info("COMMAND CreateProduct sku={}", cmd.sku());

        if (productRepository.findBySku(cmd.sku()).isPresent()) {
            log.warn("CreateProduct rejected – duplicate SKU={}", cmd.sku());
            return CommandResult.failure("DUPLICATE_SKU",
                "A product with SKU '" + cmd.sku() + "' already exists");
        }

        ProductDtos.ProductRequest request = new ProductDtos.ProductRequest(
            cmd.name(), cmd.description(), cmd.sku(), cmd.price(), cmd.salePrice(),
            cmd.stockQuantity(), cmd.categoryId(), cmd.imageUrl(), cmd.vendorName());

        Product product = productMapper.toEntity(request);
        product.setPrice(pricingStrategy.calculatePrice(cmd.price(), cmd.categoryId()));
        Product saved = productRepository.save(product);

        publishEvent(ProductEvent.EventType.CREATED, saved);
        log.info("COMMAND CreateProduct SUCCESS id={}", saved.getId());
        return CommandResult.success(saved.getId(), "Product created successfully");
    }

    // =========================================================================
    // UPDATE
    // =========================================================================

    @CircuitBreaker(name = "productRepository", fallbackMethod = "updateFallback")
    @CacheEvict(value = {"products", "product-list"}, allEntries = true)
    public CommandResult handle(ProductCommands.UpdateProductCommand cmd) {
        log.info("COMMAND UpdateProduct id={}", cmd.productId());

        Product product = productRepository.findById(cmd.productId())
            .orElse(null);
        if (product == null) {
            return CommandResult.failure("NOT_FOUND",
                "Product not found: " + cmd.productId());
        }

        product.setName(cmd.name());
        product.setDescription(cmd.description());
        product.setPrice(pricingStrategy.calculatePrice(cmd.price(), product.getCategoryId()));
        product.setSalePrice(cmd.salePrice());
        if (cmd.imageUrl() != null) product.setImageUrl(cmd.imageUrl());
        if (cmd.vendorName() != null) product.setVendorName(cmd.vendorName());

        Product saved = productRepository.save(product);
        publishEvent(ProductEvent.EventType.UPDATED, saved);
        log.info("COMMAND UpdateProduct SUCCESS id={}", saved.getId());
        return CommandResult.success(saved.getId(), "Product updated");
    }

    // =========================================================================
    // DELETE
    // =========================================================================

    @CircuitBreaker(name = "productRepository", fallbackMethod = "deleteFallback")
    @CacheEvict(value = {"products", "product-list"}, allEntries = true)
    public CommandResult handle(ProductCommands.DeleteProductCommand cmd) {
        log.info("COMMAND DeleteProduct id={}", cmd.productId());

        Product product = productRepository.findById(cmd.productId()).orElse(null);
        if (product == null) {
            return CommandResult.failure("NOT_FOUND", "Product not found: " + cmd.productId());
        }

        productRepository.delete(product);
        publishEvent(ProductEvent.EventType.DELETED, product);
        log.info("COMMAND DeleteProduct SUCCESS id={}", cmd.productId());
        return CommandResult.success(cmd.productId(), "Product deleted");
    }

    // =========================================================================
    // STOCK UPDATE
    // =========================================================================

    @CircuitBreaker(name = "productRepository", fallbackMethod = "stockFallback")
    @CacheEvict(value = "products", key = "#cmd.productId()")
    public CommandResult handle(ProductCommands.UpdateStockCommand cmd) {
        log.info("COMMAND UpdateStock id={} delta={} correlationId={}",
            cmd.productId(), cmd.delta(), cmd.correlationId());

        int updated = productRepository.updateStock(cmd.productId(), cmd.delta());
        if (updated == 0) {
            return CommandResult.failure("INSUFFICIENT_STOCK",
                "Insufficient stock for product " + cmd.productId() +
                " (delta=" + cmd.delta() + ")");
        }

        Product product = productRepository.findById(cmd.productId()).orElseThrow();
        if (product.getStockQuantity() == 0) {
            publishEvent(ProductEvent.EventType.OUT_OF_STOCK, product);
        } else if (cmd.delta() > 0) {
            publishEvent(ProductEvent.EventType.RESTOCKED, product);
        }

        return CommandResult.success(cmd.productId(),
            "Stock updated. New quantity: " + product.getStockQuantity());
    }

    // =========================================================================
    // STATUS CHANGE
    // =========================================================================

    public CommandResult handle(ProductCommands.ChangeProductStatusCommand cmd) {
        log.info("COMMAND ChangeStatus id={} newStatus={}", cmd.productId(), cmd.newStatus());

        Product product = productRepository.findById(cmd.productId()).orElse(null);
        if (product == null) {
            return CommandResult.failure("NOT_FOUND", "Product not found: " + cmd.productId());
        }

        product.setStatus(cmd.newStatus());
        productRepository.save(product);
        log.info("COMMAND ChangeStatus SUCCESS id={}", cmd.productId());
        return CommandResult.success(cmd.productId(), "Status changed to " + cmd.newStatus());
    }

    // =========================================================================
    // Private helpers
    // =========================================================================

    private void publishEvent(ProductEvent.EventType type, Product product) {
        var event = ProductEvent.builder()
            .eventType(type).productId(product.getId())
            .sku(product.getSku()).categoryId(product.getCategoryId())
            .build();
        kafkaTemplate.send("product-events", product.getCategoryId().toString(), event);
        log.debug("Published {} event product id={}", type, product.getId());
    }

    // ── Fallbacks ─────────────────────────────────────────────────────────────

    @SuppressWarnings("unused")
    public CommandResult createFallback(ProductCommands.CreateProductCommand cmd, Throwable ex) {
        log.error("CB fallback: CreateProduct failed sku={} cause={}", cmd.sku(), ex.getMessage());
        return CommandResult.failure("SERVICE_UNAVAILABLE",
            "Product service temporarily unavailable – please retry");
    }

    @SuppressWarnings("unused")
    public CommandResult updateFallback(ProductCommands.UpdateProductCommand cmd, Throwable ex) {
        log.error("CB fallback: UpdateProduct failed id={}", cmd.productId());
        return CommandResult.failure("SERVICE_UNAVAILABLE", "Update temporarily unavailable");
    }

    @SuppressWarnings("unused")
    public CommandResult deleteFallback(ProductCommands.DeleteProductCommand cmd, Throwable ex) {
        log.error("CB fallback: DeleteProduct failed id={}", cmd.productId());
        return CommandResult.failure("SERVICE_UNAVAILABLE", "Delete temporarily unavailable");
    }

    @SuppressWarnings("unused")
    public CommandResult stockFallback(ProductCommands.UpdateStockCommand cmd, Throwable ex) {
        log.error("CB fallback: UpdateStock failed id={}", cmd.productId());
        return CommandResult.failure("SERVICE_UNAVAILABLE", "Stock update temporarily unavailable");
    }
}
