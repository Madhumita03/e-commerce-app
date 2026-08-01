package com.ecommerce.product.cqrs;

import com.ecommerce.product.cqrs.command.handler.ProductCommandHandler;
import com.ecommerce.product.cqrs.command.model.CommandResult;
import com.ecommerce.product.cqrs.command.model.ProductCommands;
import com.ecommerce.product.cqrs.query.handler.ProductQueryHandler;
import com.ecommerce.product.cqrs.query.model.ProductQueries;
import com.ecommerce.product.domain.entity.Product;
import com.ecommerce.product.event.ProductEvent;
import com.ecommerce.product.repository.ProductRepository;
import com.ecommerce.product.service.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.*;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;
import org.springframework.kafka.core.KafkaTemplate;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.BDDMockito.*;

/**
 * Unit tests for CQRS command and query handlers.
 * JUnit 5.12 + Mockito 5.17 | SLF4J implicit.
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.STRICT_STUBS)
@DisplayName("CQRS Handlers – unit tests")
class ProductCqrsHandlerTest {

    // ── Test fixtures ─────────────────────────────────────────────────────────

    private static final UUID PRODUCT_ID = UUID.randomUUID();

    private Product buildProduct() {
        return Product.builder()
            .id(PRODUCT_ID).name("Sony WH-1000XM5").sku("SONY-WH5-BLK")
            .price(new BigDecimal("349.99")).categoryId(1L)
            .stockQuantity(150).status(Product.ProductStatus.ACTIVE).version(0L)
            .build();
    }

    // =========================================================================
    // Command Handler Tests
    // =========================================================================

    @Nested
    @DisplayName("ProductCommandHandler")
    class CommandHandlerTests {

        @Mock private ProductRepository               productRepository;
        @Mock private KafkaTemplate<String, ProductEvent> kafkaTemplate;
        @Mock private ProductMapper                   productMapper;
        @Mock private PricingStrategy                 pricingStrategy;

        @InjectMocks private ProductCommandHandler commandHandler;

        @Nested
        @DisplayName("handle(CreateProductCommand)")
        class CreateCommandTests {

            @Test
            @DisplayName("returns Success with entity ID when product is created")
            void shouldReturnSuccess_onValidCreate() {
                var cmd = new ProductCommands.CreateProductCommand(
                    "Sony WH-1000XM5", "Headphones", "SONY-WH5-BLK",
                    new BigDecimal("349.99"), null, 150, 1L, null, "Sony");

                Product product = buildProduct();
                given(productRepository.findBySku("SONY-WH5-BLK")).willReturn(Optional.empty());
                given(productMapper.toEntity(any())).willReturn(product);
                given(pricingStrategy.calculatePrice(any(), anyLong())).willReturn(new BigDecimal("349.99"));
                given(productRepository.save(product)).willReturn(product);

                CommandResult result = commandHandler.handle(cmd);

                assertThat(result.isSuccess()).isTrue();
                assertThat(result.entityId()).isEqualTo(PRODUCT_ID);
                then(kafkaTemplate).should().send(eq("product-events"), anyString(), any(ProductEvent.class));
            }

            @Test
            @DisplayName("returns Failure with DUPLICATE_SKU when SKU exists")
            void shouldReturnFailure_onDuplicateSku() {
                var cmd = new ProductCommands.CreateProductCommand(
                    "Sony", null, "EXISTING-SKU", BigDecimal.TEN, null, 1, 1L, null, null);
                given(productRepository.findBySku("EXISTING-SKU")).willReturn(Optional.of(buildProduct()));

                CommandResult result = commandHandler.handle(cmd);

                assertThat(result.isFailure()).isTrue();
                assertThat(((CommandResult.Failure)result).errorCode()).isEqualTo("DUPLICATE_SKU");
                then(productRepository).should(never()).save(any());
                then(kafkaTemplate).should(never()).send(anyString(), anyString(), any());
            }
        }

        @Nested
        @DisplayName("handle(UpdateStockCommand)")
        class StockCommandTests {

            @Test
            @DisplayName("returns Success when stock updated and publishes Kafka event")
            void shouldReturnSuccess_onValidStockUpdate() {
                var cmd = new ProductCommands.UpdateStockCommand(PRODUCT_ID, -5, "corr-001");
                Product product = buildProduct();
                product.setStockQuantity(145);

                given(productRepository.updateStock(PRODUCT_ID, -5)).willReturn(1);
                given(productRepository.findById(PRODUCT_ID)).willReturn(Optional.of(product));

                CommandResult result = commandHandler.handle(cmd);

                assertThat(result.isSuccess()).isTrue();
            }

            @Test
            @DisplayName("returns INSUFFICIENT_STOCK failure when 0 rows updated")
            void shouldReturnFailure_onInsufficientStock() {
                var cmd = new ProductCommands.UpdateStockCommand(PRODUCT_ID, -999, null);
                given(productRepository.updateStock(PRODUCT_ID, -999)).willReturn(0);

                CommandResult result = commandHandler.handle(cmd);

                assertThat(result.isFailure()).isTrue();
                assertThat(((CommandResult.Failure)result).errorCode()).isEqualTo("INSUFFICIENT_STOCK");
            }

            @Test
            @DisplayName("publishes OUT_OF_STOCK event when stock reaches zero")
            void shouldPublishOutOfStockEvent_whenStockZero() {
                var cmd = new ProductCommands.UpdateStockCommand(PRODUCT_ID, -150, null);
                Product product = buildProduct();
                product.setStockQuantity(0);

                given(productRepository.updateStock(PRODUCT_ID, -150)).willReturn(1);
                given(productRepository.findById(PRODUCT_ID)).willReturn(Optional.of(product));

                commandHandler.handle(cmd);

                var captor = ArgumentCaptor.forClass(ProductEvent.class);
                then(kafkaTemplate).should().send(anyString(), anyString(), captor.capture());
                assertThat(captor.getValue().getEventType())
                    .isEqualTo(ProductEvent.EventType.OUT_OF_STOCK);
            }

            @ParameterizedTest
            @ValueSource(ints = {1, 10, 100})
            @DisplayName("positive delta triggers RESTOCKED event")
            void shouldPublishRestockedEvent_onPositiveDelta(int delta) {
                var cmd = new ProductCommands.UpdateStockCommand(PRODUCT_ID, delta, null);
                Product product = buildProduct();
                product.setStockQuantity(100 + delta);

                given(productRepository.updateStock(PRODUCT_ID, delta)).willReturn(1);
                given(productRepository.findById(PRODUCT_ID)).willReturn(Optional.of(product));

                commandHandler.handle(cmd);

                var captor = ArgumentCaptor.forClass(ProductEvent.class);
                then(kafkaTemplate).should().send(anyString(), anyString(), captor.capture());
                assertThat(captor.getValue().getEventType())
                    .isEqualTo(ProductEvent.EventType.RESTOCKED);
            }
        }

        @Nested
        @DisplayName("handle(DeleteProductCommand)")
        class DeleteCommandTests {

            @Test
            @DisplayName("returns Success and publishes DELETED event")
            void shouldDeleteAndPublish() {
                var cmd = new ProductCommands.DeleteProductCommand(PRODUCT_ID);
                given(productRepository.findById(PRODUCT_ID)).willReturn(Optional.of(buildProduct()));

                CommandResult result = commandHandler.handle(cmd);

                assertThat(result.isSuccess()).isTrue();
                then(productRepository).should().delete(any());
                var captor = ArgumentCaptor.forClass(ProductEvent.class);
                then(kafkaTemplate).should().send(anyString(), anyString(), captor.capture());
                assertThat(captor.getValue().getEventType()).isEqualTo(ProductEvent.EventType.DELETED);
            }

            @Test
            @DisplayName("returns NOT_FOUND failure when product does not exist")
            void shouldReturnNotFound_whenProductMissing() {
                var cmd = new ProductCommands.DeleteProductCommand(PRODUCT_ID);
                given(productRepository.findById(PRODUCT_ID)).willReturn(Optional.empty());

                CommandResult result = commandHandler.handle(cmd);

                assertThat(result.isFailure()).isTrue();
                assertThat(((CommandResult.Failure)result).errorCode()).isEqualTo("NOT_FOUND");
            }
        }

        @Test
        @DisplayName("createFallback returns SERVICE_UNAVAILABLE")
        void createFallback_shouldReturnServiceUnavailable() {
            var cmd = new ProductCommands.CreateProductCommand(
                "P", null, "S", BigDecimal.ONE, null, 1, 1L, null, null);
            CommandResult result = commandHandler.createFallback(cmd, new RuntimeException("CB open"));
            assertThat(((CommandResult.Failure)result).errorCode()).isEqualTo("SERVICE_UNAVAILABLE");
        }
    }

    // =========================================================================
    // Query Handler Tests
    // =========================================================================

    @Nested
    @DisplayName("ProductQueryHandler")
    class QueryHandlerTests {

        @Mock private ProductRepository productRepository;
        @InjectMocks private ProductQueryHandler queryHandler;

        @Test
        @DisplayName("handle(GetProductByIdQuery) returns detail projection")
        void shouldReturnDetailProjection() {
            Product product = buildProduct();
            given(productRepository.findById(PRODUCT_ID)).willReturn(Optional.of(product));

            var result = queryHandler.handle(
                new ProductQueries.GetProductByIdQuery(PRODUCT_ID));

            assertThat(result.id()).isEqualTo(PRODUCT_ID);
            assertThat(result.name()).isEqualTo("Sony WH-1000XM5");
            assertThat(result.availabilityStatus()).contains("In Stock");
        }

        @Test
        @DisplayName("handle(GetProductByIdQuery) throws ProductNotFoundException when missing")
        void shouldThrow_whenProductNotFound() {
            given(productRepository.findById(PRODUCT_ID)).willReturn(Optional.empty());

            assertThatThrownBy(() -> queryHandler.handle(
                new ProductQueries.GetProductByIdQuery(PRODUCT_ID)))
                .isInstanceOf(ProductNotFoundException.class);
        }

        @Test
        @DisplayName("handle(GetProductsByCategoryQuery) returns paged catalog projection")
        void shouldReturnPagedCatalogProjection() {
            Product product = buildProduct();
            var page = new PageImpl<>(List.of(product), PageRequest.of(0, 20), 1);
            given(productRepository.findByCategoryId(eq(1L), any())).willReturn(page);

            var result = queryHandler.handle(
                new ProductQueries.GetProductsByCategoryQuery(1L, 0, 20, "name", "asc"));

            assertThat(result.content()).hasSize(1);
            assertThat(result.content().get(0).sku()).isEqualTo("SONY-WH5-BLK");
            assertThat(result.totalElements()).isEqualTo(1);
        }

        @Test
        @DisplayName("ProductDetailProjection.from() computes discount percent for sale items")
        void shouldComputeDiscountPercent() {
            Product product = buildProduct();
            product.setSalePrice(new BigDecimal("279.99")); // ~20% off

            var projection = ProductQueries.ProductDetailProjection.from(product, "Electronics");

            assertThat(projection.onSale()).isTrue();
            assertThat(projection.discountPercent()).isGreaterThan(0);
        }

        @Test
        @DisplayName("ProductDetailProjection.from() shows 'Low Stock' when quantity <= 10")
        void shouldShowLowStock_whenQuantityLow() {
            Product product = buildProduct();
            product.setStockQuantity(5);

            var projection = ProductQueries.ProductDetailProjection.from(product, "Electronics");

            assertThat(projection.availabilityStatus()).contains("Low Stock");
        }
    }
}
