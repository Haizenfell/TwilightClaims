package com.twilight.claims.api.network;

import com.twilight.claims.api.ClaimChangeType;
import java.util.Objects;
import java.util.UUID;

public record NetworkChange(UUID operation, ClaimChangeType type, UUID actor, long expectedRevision,
                            NetworkRegion desired, boolean enforcePoints) {
    public NetworkChange {
        Objects.requireNonNull(operation);
        Objects.requireNonNull(type);
        Objects.requireNonNull(desired);
        if (expectedRevision < 0) throw new IllegalArgumentException("Invalid revision");
    }
}
