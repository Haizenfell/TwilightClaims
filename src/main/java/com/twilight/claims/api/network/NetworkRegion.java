package com.twilight.claims.api.network;

import java.util.Objects;
import java.util.UUID;

public record NetworkRegion(UUID id, String server, UUID world, String worldName, String wgId, UUID owner,
                            long number, long revision, RegionState state, String status) {
    public NetworkRegion {
        Objects.requireNonNull(id);
        Objects.requireNonNull(server);
        Objects.requireNonNull(world);
        Objects.requireNonNull(worldName);
        Objects.requireNonNull(wgId);
        Objects.requireNonNull(owner);
        Objects.requireNonNull(status);
        if (server.isBlank() || server.length() > 128 || worldName.length() > 255 || wgId.length() > 255)
            throw new IllegalArgumentException("Invalid region address");
    }
    public NetworkRegion withState(RegionState value) {
        return new NetworkRegion(id, server, world, worldName, wgId, owner, number, revision, value, status);
    }
    public NetworkRegion withOwner(UUID value) {
        return new NetworkRegion(id, server, world, worldName, wgId, value, number, revision, state, status);
    }
}
