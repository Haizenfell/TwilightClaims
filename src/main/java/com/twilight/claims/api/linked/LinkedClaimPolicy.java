package com.twilight.claims.api.linked;
import java.util.UUID;
/** A non-blocking server-thread check against the controller's current cached clan data. */
@FunctionalInterface
public interface LinkedClaimPolicy {
    boolean allow(UUID actor,LinkedClaimDefinition definition,LinkedClaimAction action);
}
