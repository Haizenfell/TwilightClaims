package com.twilight.claims.api.network;

import com.twilight.claims.api.ClaimPoints;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletionStage;

public interface NetworkClaimsApi {
    String serverId();
    CompletionStage<NetworkPage> list(UUID owner, int offset, int limit);
    CompletionStage<Optional<NetworkRegion>> find(UUID id);
    CompletionStage<NetworkResult> submit(NetworkChange change);
    CompletionStage<Optional<NetworkResult>> operation(UUID id);
    CompletionStage<ClaimPoints> points(UUID owner);
    Optional<ClaimPoints> cachedPoints(UUID owner);
}
