package com.twilight.claims.network;

import com.sk89q.worldguard.WorldGuard;
import com.sk89q.worldguard.protection.flags.Flag;
import com.sk89q.worldguard.protection.flags.StringFlag;
import com.sk89q.worldguard.protection.regions.ProtectedRegion;
import com.twilight.claims.api.ClaimOperationException;

import java.util.UUID;

import static com.twilight.claims.api.ClaimOperationException.Reason.INVALID_STATE;

public final class NetworkMarkers {
    public static final String NAME = "twilightclaims-network-identity";
    private static StringFlag flag;

    private NetworkMarkers() {}

    public record Marker(UUID id, long revision, long number, UUID operation) {}

    public static void register() {
        var registry = WorldGuard.getInstance().getFlagRegistry();
        Flag<?> existing = registry.get(NAME);
        if (existing == null) {
            StringFlag candidate = new StringFlag(NAME);
            registry.register(candidate);
            flag = candidate;
        } else if (existing instanceof StringFlag registered) {
            flag = registered;
        } else {
            throw new IllegalStateException("Incompatible WorldGuard flag " + NAME);
        }
    }

    public static boolean tagged(ProtectedRegion region) {
        return region != null && flag != null && region.getFlag(flag) != null;
    }

    public static Marker read(ProtectedRegion region) {
        if (!tagged(region)) return null;
        String raw = region.getFlag(flag);
        try {
            String[] fields = raw.split(":", -1);
            if (fields.length != 4) throw new IllegalArgumentException();
            Marker marker = new Marker(UUID.fromString(fields[0]), Long.parseLong(fields[1]),
                    Long.parseLong(fields[2]), UUID.fromString(fields[3]));
            if (marker.revision() < 1 || marker.number() < 1) throw new IllegalArgumentException();
            return marker;
        } catch (IllegalArgumentException invalid) {
            throw new ClaimOperationException(INVALID_STATE, "Invalid network identity on " + region.getId(), invalid);
        }
    }

    public static void write(ProtectedRegion region, UUID id, long revision, long number, UUID operation) {
        region.setFlag(flag, id + ":" + revision + ":" + number + ":" + operation);
    }
}
