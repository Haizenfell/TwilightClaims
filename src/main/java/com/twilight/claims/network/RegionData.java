package com.twilight.claims.network;

import com.google.gson.*;
import com.sk89q.worldedit.math.BlockVector3;
import com.sk89q.worldguard.WorldGuard;
import com.sk89q.worldguard.protection.flags.Flag;
import com.sk89q.worldguard.protection.flags.SetFlag;
import com.sk89q.worldguard.protection.regions.ProtectedRegion;
import com.twilight.claims.api.*;
import com.twilight.claims.api.network.RegionState;
import com.twilight.claims.config.ClaimRules;
import com.twilight.claims.linked.LinkedRegions;
import com.twilight.claims.visual.BoundaryStyles;

import java.util.*;

import static com.twilight.claims.api.ClaimOperationException.Reason.INVALID_STATE;

public final class RegionData {
    private static final Gson JSON = new GsonBuilder().setObjectToNumberStrategy(ToNumberPolicy.LONG_OR_DOUBLE).create();

    private RegionData() {}

    static ClaimBounds bounds(ProtectedRegion region) {
        BlockVector3 a = region.getMinimumPoint();
        BlockVector3 b = region.getMaximumPoint();
        return new ClaimBounds(a.x(), a.y(), a.z(), b.x(), b.y(), b.z());
    }

    static RegionState read(ProtectedRegion region, UUID parent) {
        Map<String, String> flags = new TreeMap<>();
        for (var entry : region.getFlags().entrySet()) {
            if (!reserved(entry.getKey().getName())) flags.put(entry.getKey().getName(), encode(entry.getKey(), entry.getValue()));
        }
        var style = BoundaryStyles.get(region).map(s -> List.of(s.corner(), s.edge(), s.selectedCorner(),
                s.errorCorner(), s.errorEdge())).orElse(List.of());
        return new RegionState(bounds(region), region.getMembers().getUniqueIds(), flags, region.getPriority(), parent,
                style, region.getMembers().getPlayers(), region.getMembers().getGroups());
    }

    static void apply(ProtectedRegion region, RegionState state) {
        region.setPriority(state.priority());
        state.members().forEach(region.getMembers()::addPlayer);
        state.memberNames().forEach(region.getMembers()::addPlayer);
        state.memberGroups().forEach(region.getMembers()::addGroup);
        applyFlags(region, state.flags());
        List<String> style = state.style();
        if (!style.isEmpty()) BoundaryStyles.set(region, new BoundaryStyle(style.get(0), style.get(1),
                style.get(2), style.get(3), style.get(4)));
    }

    static void validateFlags(Map<String, String> flags) {
        applyFlags(null, flags);
    }

    private static void applyFlags(ProtectedRegion region, Map<String, String> flags) {
        for (var entry : flags.entrySet()) {
            Flag<?> f = flag(entry.getKey());
            if (f == null || reserved(entry.getKey())) throw invalid("Invalid or reserved region flag: " + entry.getKey());
            decode(region, f, entry.getValue());
        }
    }

    public static Flag<?> flag(String name) {
        var registry = WorldGuard.getInstance().getFlagRegistry();
        var direct = registry.get(name);
        if (direct != null || !name.endsWith("-group")) return direct;
        var base = registry.get(name.substring(0, name.length() - "-group".length()));
        return base == null ? null : base.getRegionGroupFlag();
    }

    public static boolean reserved(String flag) {
        if (flag.endsWith("-group")) flag = flag.substring(0, flag.length() - "-group".length());
        return BoundaryStyles.FLAG_NAME.equalsIgnoreCase(flag) || ClaimRules.FLAG_NAME.equalsIgnoreCase(flag)
                || LinkedRegions.FLAG_NAME.equalsIgnoreCase(flag)
                || NetworkMarkers.NAME.equalsIgnoreCase(flag);
    }

    @SuppressWarnings("unchecked")
    public static <T> String encode(Flag<T> flag, Object value) {
        Object raw = flag.marshal((T) value);
        if (raw == null) throw invalid("The region flag cannot be serialized: " + flag.getName());
        return canonical(flag, JSON.toJsonTree(raw)).toString();
    }

    private static JsonElement canonical(Flag<?> flag, JsonElement raw) {
        if (flag instanceof SetFlag<?> && raw.isJsonArray()) {
            var values = new ArrayList<JsonElement>(raw.getAsJsonArray().asList());
            values.sort(Comparator.comparing(JsonElement::toString));
            JsonArray sorted = new JsonArray();
            values.forEach(sorted::add);
            return sorted;
        }
        if (raw.isJsonObject()) {
            JsonObject sorted = new JsonObject();
            new TreeMap<>(raw.getAsJsonObject().asMap()).forEach((name, value) -> sorted.add(name, canonical(null, value)));
            return sorted;
        }
        return raw;
    }

    private static <T> void decode(ProtectedRegion region, Flag<T> flag, String encoded) {
        try {
            JsonElement raw = JsonParser.parseString(encoded);
            T decoded = flag.unmarshal(JSON.fromJson(raw, Object.class));
            if (decoded == null || !canonical(flag, raw).equals(JsonParser.parseString(encode(flag, decoded)))) {
                throw new IllegalArgumentException("Flag failed its serialization round trip");
            }
            if (region != null) region.setFlag(flag, decoded);
        } catch (RuntimeException badFlag) {
            throw new ClaimOperationException(INVALID_STATE, "Invalid value for region flag " + flag.getName(), badFlag);
        }
    }

    static boolean sameState(RegionState left, RegionState right) {
        if (left.equals(right)) return true;
        if (!left.bounds().equals(right.bounds()) || !left.members().equals(right.members())
                || !left.memberNames().equals(right.memberNames()) || !left.memberGroups().equals(right.memberGroups())
                || left.priority() != right.priority() || !Objects.equals(left.parent(), right.parent())
                || !left.style().equals(right.style()) || !left.flags().keySet().equals(right.flags().keySet())) return false;
        for (var entry : left.flags().entrySet()) {
            if (entry.getValue().equals(right.flags().get(entry.getKey()))) continue;
            Flag<?> flag = flag(entry.getKey());
            if (!canonical(flag, JsonParser.parseString(entry.getValue())).equals(
                    canonical(flag, JsonParser.parseString(right.flags().get(entry.getKey()))))) return false;
        }
        return true;
    }

    private static ClaimOperationException invalid(String message) {
        return new ClaimOperationException(INVALID_STATE, message);
    }
}
