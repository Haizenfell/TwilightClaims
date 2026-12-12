package com.twilight.claims.api.network;

import java.util.UUID;

public record NetworkResult(UUID operation, String status, String detail, NetworkRegion region) {}
