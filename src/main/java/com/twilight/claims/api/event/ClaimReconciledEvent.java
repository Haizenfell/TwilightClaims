package com.twilight.claims.api.event;

import com.twilight.claims.api.ClaimKey;
import org.bukkit.event.Event;
import org.bukkit.event.HandlerList;

import java.util.UUID;

public final class ClaimReconciledEvent extends Event {
    private static final HandlerList HANDLERS = new HandlerList();
    private final UUID claimId;
    private final UUID operationId;
    private final ClaimKey key;

    public ClaimReconciledEvent(UUID claimId, UUID operationId, ClaimKey key) {
        this.claimId = claimId;
        this.operationId = operationId;
        this.key = key;
    }

    public UUID claimId() { return claimId; }
    public UUID operationId() { return operationId; }
    public ClaimKey key() { return key; }
    @Override public HandlerList getHandlers() { return HANDLERS; }
    public static HandlerList getHandlerList() { return HANDLERS; }
}
