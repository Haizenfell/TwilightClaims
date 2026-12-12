package com.twilight.claims.api.network;

import java.util.List;

public record NetworkPage(List<NetworkRegion> regions, long total, long version) {
    public NetworkPage { regions = List.copyOf(regions); }
}
