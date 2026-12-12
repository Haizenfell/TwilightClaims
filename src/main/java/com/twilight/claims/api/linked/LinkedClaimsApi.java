package com.twilight.claims.api.linked;

import com.twilight.claims.api.Claim;
import com.twilight.claims.api.ClaimKey;
import com.twilight.claims.api.ClaimBounds;
import com.twilight.claims.api.ClaimOperationException;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;
import java.util.Optional;
import java.util.UUID;

/** All methods run on the server thread. An unavailable world throws WORLD_UNAVAILABLE, never NOT_FOUND. */
public interface LinkedClaimsApi {
    ClaimBounds initialBounds(Player actor,Integer radius);
    Claim create(LinkedClaimDefinition definition);
    Claim update(LinkedClaimDefinition definition);
    void delete(UUID worldId,UUID instanceId);
    Optional<LinkedClaimDefinition> find(UUID worldId,UUID instanceId);
    Optional<LinkedClaimDefinition> find(ClaimKey key);
    AutoCloseable registerPolicy(Plugin owner,LinkedClaimPolicy policy);
    void notifyCreated(Player actor,UUID worldId,UUID instanceId);
    void notifyDeleted(Player actor,LinkedClaimDefinition definition);
    void show(Player actor,UUID worldId,UUID instanceId);
    void notifyFailure(Player actor,ClaimOperationException failure);
}
