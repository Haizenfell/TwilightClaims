package com.twilight.claims.config;

import com.sk89q.worldguard.WorldGuard;
import com.sk89q.worldguard.protection.flags.Flag;
import com.sk89q.worldguard.protection.flags.StateFlag;
import com.sk89q.worldguard.protection.flags.StringFlag;
import com.sk89q.worldguard.protection.regions.ProtectedRegion;
import com.twilight.claims.TwilightClaims;
import com.twilight.claims.api.ClaimChangeType;
import com.twilight.claims.api.network.RegionState;
import com.twilight.claims.network.RegionData;
import org.bukkit.configuration.ConfigurationSection;

import java.util.*;

public final class ClaimRules {
    public static final String FLAG_NAME = "twilightclaims-flag-defaults";
    private static StringFlag defaultsFlag;

    private final int priority;
    private final Map<StateFlag, StateFlag.State> values;
    private final Map<String, String> encoded;
    private final String profile;

    public record Applied(RegionState state, String defaults) {}

    public static void registerFlag() {
        var registry = WorldGuard.getInstance().getFlagRegistry();
        var existing = registry.get(FLAG_NAME);
        if (existing == null) {
            defaultsFlag = new StringFlag(FLAG_NAME);
            registry.register(defaultsFlag);
        } else if (existing instanceof StringFlag registered) {
            defaultsFlag = registered;
        } else throw new IllegalStateException("Incompatible WorldGuard flag " + FLAG_NAME);
    }

    private ClaimRules(int priority, Map<StateFlag, StateFlag.State> values) {
        this.priority = priority;
        this.values = Collections.unmodifiableMap(values);
        Map<String, String> flags = new TreeMap<>();
        values.forEach((flag, value) -> flags.put(flag.getName(), value == null ? null : RegionData.encode(flag, value)));
        this.encoded = Collections.unmodifiableMap(flags);
        StringBuilder signature = new StringBuilder("v1|");
        flags.forEach((name, value) -> signature.append(name).append('=').append(value).append('|'));
        this.profile = signature.toString();
    }

    static ClaimRules read(TwilightClaims plugin) {
        var config = plugin.getConfig();
        boolean save = false;
        if (!config.contains("claim.priority", true)) {
            config.set("claim.priority", config.getInt("claim.priority", 1));
            save = true;
        }
        if (!config.contains("claim.flags", true)) {
            var defaults = Objects.requireNonNull(config.getDefaults()).getConfigurationSection("claim.flags");
            config.createSection("claim.flags", Objects.requireNonNull(defaults).getValues(false));
            save = true;
        }
        if (!config.isInt("claim.priority") || config.getInt("claim.priority") == Integer.MAX_VALUE)
            throw new IllegalArgumentException("claim.priority must be an integer below " + Integer.MAX_VALUE);
        if (!(config.get("claim.flags") instanceof ConfigurationSection section))
            throw new IllegalArgumentException("claim.flags must be a mapping of WorldGuard flag names to values");
        var registry = WorldGuard.getInstance().getFlagRegistry();
        Map<StateFlag, StateFlag.State> flags = new HashMap<>();
        for (var entry : section.getValues(false).entrySet()) {
            String name = entry.getKey().trim().toLowerCase(Locale.ROOT).replace('_', '-');
            Flag<?> flag = registry.get(name);
            if (!(flag instanceof StateFlag state)) {
                plugin.getLogger().warning("Ignoring unknown or non-state WorldGuard flag claim.flags." + entry.getKey());
                continue;
            }
            String raw = entry.getValue().toString().trim();
            StateFlag.State value = state.unmarshal(raw);
            if (value == null && !raw.equalsIgnoreCase("NONE")) {
                plugin.getLogger().warning("Ignoring claim.flags." + entry.getKey() + " (expected ALLOW, DENY or NONE)");
                continue;
            }
            if (flags.containsKey(state))
                throw new IllegalArgumentException("Duplicate WorldGuard flag claim.flags." + name);
            flags.put(state, value);
        }
        if (save) plugin.saveConfig();
        return new ClaimRules(config.getInt("claim.priority"), flags);
    }

    public int priority() { return priority; }
    public String profile() { return profile; }

    public static String previous(ProtectedRegion region) {
        return region.getFlag(defaultsFlag);
    }

    private boolean current(String previous) {
        return profile.equals(previous) || previous != null && previous.startsWith(profile + "!");
    }

    private boolean followsDefault(String previous, String name, String current, boolean overridden, StringBuilder next) {
        String prefix = "|" + name + "=";
        boolean following = previous == null || !previous.contains(prefix) ? current == null
                : previous.contains(prefix + current + "|") && !previous.contains("!" + name + "|");
        if (following && !overridden) return true;
        if (Objects.equals(encoded.get(name), current)) next.append('!').append(name).append('|');
        return false;
    }

    public boolean conflicts(Flag<?> flag, Object value) {
        if (flag instanceof StateFlag state) return values.containsKey(state) && values.get(state) != value;
        return value != null && values.keySet().stream().anyMatch(state -> state.getRegionGroupFlag() == flag);
    }

    public boolean conflicts(ClaimChangeType kind, RegionState before, RegionState desired) {
        if (kind == ClaimChangeType.SET_PRIORITY) return desired.priority() != priority;
        if (kind != ClaimChangeType.SET_FLAG) return false;
        for (var entry : encoded.entrySet()) {
            String name = entry.getKey();
            String value = desired.flags().get(name);
            if (!Objects.equals(before.flags().get(name), value) && !Objects.equals(entry.getValue(), value)) return true;
            String group = name + "-group";
            if (desired.flags().containsKey(group) && !Objects.equals(before.flags().get(group), desired.flags().get(group))) return true;
        }
        return false;
    }

    public boolean matches(ProtectedRegion region) {
        return region.getPriority() == priority && current(previous(region));
    }

    public boolean apply(ProtectedRegion region) {
        if (matches(region)) return false;
        region.setPriority(priority);
        String previous = previous(region);
        if (!current(previous)) {
            StringBuilder next = new StringBuilder(profile);
            values.forEach((flag, value) -> {
                boolean grouped = flag.getRegionGroupFlag() != null && region.getFlag(flag.getRegionGroupFlag()) != null;
                var current = region.getFlag(flag);
                String raw = current == null ? null : RegionData.encode(flag, current);
                if (followsDefault(previous, flag.getName(), raw, grouped, next)) region.setFlag(flag, value);
            });
            region.setFlag(defaultsFlag, next.toString());
        }
        return true;
    }

    public void reset(ProtectedRegion region) {
        region.setFlag(defaultsFlag, null);
        apply(region);
    }

    public RegionState forOperation(ClaimChangeType kind, RegionState state) {
        if (kind != ClaimChangeType.CREATE && kind != ClaimChangeType.CLEAR_FLAGS)
            return state.priority() == priority ? state : state.withPriority(priority);
        return merge(state, null, null).state();
    }

    public boolean hasDefaults(RegionState state) {
        for (var entry : encoded.entrySet()) {
            String name = entry.getKey();
            if (!Objects.equals(entry.getValue(), state.flags().get(name)) || state.flags().containsKey(name + "-group"))
                return false;
        }
        return true;
    }

    public Applied existing(RegionState state, String previous, RegionState stored) {
        return merge(state, previous, stored.flags());
    }

    private Applied merge(RegionState state, String previous, Map<String, String> stored) {
        Map<String, String> flags = state.flags();
        String defaults = previous;
        if (!current(previous)) {
            StringBuilder next = new StringBuilder(profile);
            Map<String, String> merged = new HashMap<>(flags);
            encoded.forEach((name, value) -> {
                String group = name + "-group";
                if (stored != null) {
                    boolean overridden = merged.containsKey(group) || !Objects.equals(stored.get(name), merged.get(name))
                            || !Objects.equals(stored.get(group), merged.get(group));
                    if (!followsDefault(previous, name, merged.get(name), overridden, next)) return;
                }
                merged.remove(group);
                if (value == null) merged.remove(name);
                else merged.put(name, value);
            });
            defaults = next.toString();
            if (!merged.equals(flags)) flags = merged;
        }
        if (state.priority() != priority || state.flags() != flags)
            state = new RegionState(state.bounds(), state.members(), flags, priority, state.parent(), state.style(),
                    state.memberNames(), state.memberGroups());
        return new Applied(state, defaults);
    }
}
