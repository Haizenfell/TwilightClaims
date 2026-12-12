package com.twilight.claims.api.linked.event;

import com.twilight.claims.api.linked.LinkedClaimDefinition;
import org.bukkit.event.Event;
import org.bukkit.event.HandlerList;
import java.util.UUID;

/** Emitted only after WorldGuard persisted the native change. */
public final class LinkedClaimChangedEvent extends Event {
    public enum Kind { CREATED,UPDATED,RESIZED,DELETED,TRUST_CHANGED }
    private static final HandlerList HANDLERS=new HandlerList();
    private final Kind kind;
    private final LinkedClaimDefinition previous,definition;
    private final UUID actorId;
    public LinkedClaimChangedEvent(Kind kind,LinkedClaimDefinition previous,LinkedClaimDefinition definition,UUID actorId){
        this.kind=kind;this.previous=previous;this.definition=definition;this.actorId=actorId;
    }
    public Kind getKind(){return kind;}
    public LinkedClaimDefinition getPreviousDefinition(){return previous;}
    public LinkedClaimDefinition getDefinition(){return definition;}
    public UUID getActorId(){return actorId;}
    @Override public HandlerList getHandlers(){return HANDLERS;}
    public static HandlerList getHandlerList(){return HANDLERS;}
}
