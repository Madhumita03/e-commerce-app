package com.ecommerce.product.cqrs.command.model;

import java.util.UUID;

/**
 * Lightweight result returned from every command handler.
 *
 * <p>CQRS principle: commands return minimal acknowledgement data (IDs, status),
 * NOT full read-model projections. If the caller needs the full updated state,
 * they issue a Query after the command completes.
 */
public sealed interface CommandResult {

    /**
     * Success result – carries the entity ID so the caller can query it.
     */
    record Success(UUID entityId, String message) implements CommandResult {}

    /**
     * Failure result – carries a reason for logging/observability.
     * Business exceptions are preferred over letting runtime exceptions propagate.
     */
    record Failure(String errorCode, String message) implements CommandResult {}

    // ── Factory methods ──────────────────────────────────────────────────────

    static CommandResult success(UUID entityId) {
        return new Success(entityId, "Command executed successfully");
    }

    static CommandResult success(UUID entityId, String message) {
        return new Success(entityId, message);
    }

    static CommandResult failure(String errorCode, String message) {
        return new Failure(errorCode, message);
    }

    // ── Convenience ───────────────────────────────────────────────────────────

    default boolean isSuccess() { return this instanceof Success; }
    default boolean isFailure() { return this instanceof Failure; }

    default UUID entityId() {
        return switch (this) {
            case Success s -> s.entityId();
            case Failure f -> null;
        };
    }
}
