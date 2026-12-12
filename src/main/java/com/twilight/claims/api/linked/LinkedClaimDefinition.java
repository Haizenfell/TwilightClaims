package com.twilight.claims.api.linked;

import com.twilight.claims.api.BoundaryStyle;
import com.twilight.claims.api.ClaimBounds;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/** Cached clan data for an ordinary local WorldGuard region using an external area budget. */
public record LinkedClaimDefinition(UUID clanId,UUID instanceId,UUID worldId,String displayName,
                                    UUID owner,Set<UUID> coOwners,Set<UUID> members,
                                    long areaBudget,BoundaryStyle style,ClaimBounds bounds) {
    public LinkedClaimDefinition {
        Objects.requireNonNull(clanId);Objects.requireNonNull(instanceId);Objects.requireNonNull(worldId);
        Objects.requireNonNull(displayName);Objects.requireNonNull(owner);Objects.requireNonNull(style);Objects.requireNonNull(bounds);
        coOwners=Set.copyOf(coOwners);members=Set.copyOf(members);
        if(displayName.isBlank()||displayName.length()>64||areaBudget<1||members.size()>50
                ||!members.contains(owner)||!members.containsAll(coOwners))
            throw new IllegalArgumentException("Invalid linked claim definition");
    }
    public String regionId(){return "clan_"+instanceId.toString().replace("-","");}
    public LinkedClaimDefinition withBounds(ClaimBounds next){return new LinkedClaimDefinition(clanId,instanceId,worldId,displayName,owner,coOwners,members,areaBudget,style,next);}
}
