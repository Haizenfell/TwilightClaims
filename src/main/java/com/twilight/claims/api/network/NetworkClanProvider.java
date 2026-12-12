package com.twilight.claims.api.network;

import com.twilight.claims.api.ClaimBounds;

import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletionStage;

public interface NetworkClanProvider {
    record Entry(UUID clan, UUID region, long revision, UUID owner, String ownerName, String name,
                 String server, UUID world, String worldName, ClaimBounds bounds, String status) {
        public Entry {
            Objects.requireNonNull(clan);
            Objects.requireNonNull(region);
            Objects.requireNonNull(owner);
            Objects.requireNonNull(ownerName);
            Objects.requireNonNull(name);
            Objects.requireNonNull(server);
            Objects.requireNonNull(world);
            Objects.requireNonNull(worldName);
            Objects.requireNonNull(bounds);
            Objects.requireNonNull(status);
        }
    }

    String serverId();

    CompletionStage<Optional<Entry>> findVisible(UUID actor);

    CompletionStage<String> requestDeletion(UUID operation, UUID actor, Entry expected);
}
