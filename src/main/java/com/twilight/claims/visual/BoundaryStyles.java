package com.twilight.claims.visual;

import com.sk89q.worldguard.WorldGuard;
import com.sk89q.worldguard.protection.flags.Flag;
import com.sk89q.worldguard.protection.flags.StringFlag;
import com.sk89q.worldguard.protection.flags.registry.FlagConflictException;
import com.sk89q.worldguard.protection.regions.ProtectedRegion;
import com.twilight.claims.api.BoundaryStyle;

import java.util.Objects;
import java.util.Optional;

public final class BoundaryStyles {
    public static final String FLAG_NAME = "twilightclaims-boundary-style";
    private static StringFlag styleFlag;

    private BoundaryStyles() {}

    public static void registerFlag() {
        var registry = WorldGuard.getInstance().getFlagRegistry();
        Flag<?> existing = registry.get(FLAG_NAME);
        if (existing != null) {
            styleFlag = requireStringFlag(existing);
            return;
        }
        StringFlag candidate = new StringFlag(FLAG_NAME);
        try {
            registry.register(candidate);
            styleFlag = candidate;
        } catch (FlagConflictException ex) {
            styleFlag = requireStringFlag(registry.get(FLAG_NAME));
        }
    }

    private static StringFlag requireStringFlag(Flag<?> existing) {
        if (existing instanceof StringFlag stringFlag) return stringFlag;
        throw new IllegalStateException("WorldGuard flag " + FLAG_NAME + " is registered with an incompatible type");
    }

    public static StringFlag flag() {
        if (styleFlag == null) throw new IllegalStateException("Boundary style flag has not been registered");
        return styleFlag;
    }

    public static String raw(ProtectedRegion region) {
        return Objects.requireNonNull(region, "region").getFlag(flag());
    }

    public static Optional<BoundaryStyle> get(ProtectedRegion region) {
        String value = raw(region);
        return value == null ? Optional.empty() : Optional.of(decode(value));
    }

    public static void set(ProtectedRegion region, BoundaryStyle style) {
        Objects.requireNonNull(region, "region").setFlag(flag(), encode(Objects.requireNonNull(style, "style")));
    }

    public static void reset(ProtectedRegion region) {
        Objects.requireNonNull(region, "region").setFlag(flag(), null);
    }

    public static String encode(BoundaryStyle style) {
        Objects.requireNonNull(style, "style");
        return String.join(";", style.corner(), style.edge(), style.selectedCorner(),
                style.errorCorner(), style.errorEdge());
    }

    public static BoundaryStyle decode(String value) {
        Objects.requireNonNull(value, "value");
        // The original material-only flag used commas; block states themselves can contain commas.
        String[] states = value.split(value.indexOf(';') >= 0 ? ";" : ",", -1);
        if (states.length != 5) throw new IllegalArgumentException("Boundary style must contain exactly five block states");
        return new BoundaryStyle(states[0], states[1], states[2], states[3], states[4]);
    }
}
