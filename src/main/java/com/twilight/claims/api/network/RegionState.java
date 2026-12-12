package com.twilight.claims.api.network;

import com.twilight.claims.api.ClaimBounds;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

public record RegionState(ClaimBounds bounds, Set<UUID> members, Map<String, String> flags,
                          int priority, UUID parent, List<String> style,
                          Set<String> memberNames, Set<String> memberGroups) {
    public RegionState {
        Objects.requireNonNull(bounds);
        members = Set.copyOf(members);
        flags = Map.copyOf(flags);
        style = List.copyOf(style);
        memberNames = Set.copyOf(memberNames);
        memberGroups = Set.copyOf(memberGroups);
        if (!style.isEmpty() && style.size() != 5) throw new IllegalArgumentException("Expected five boundary block states");
    }

    public RegionState(ClaimBounds bounds, Set<UUID> members, Map<String, String> flags,
                       int priority, UUID parent, List<String> style) {
        this(bounds, members, flags, priority, parent, style, Set.of(), Set.of());
    }

    public RegionState withBounds(ClaimBounds value) {
        return new RegionState(value, members, flags, priority, parent, style, memberNames, memberGroups);
    }
    public RegionState withMembers(Set<UUID> value) {
        return new RegionState(bounds, value, flags, priority, parent, style, memberNames, memberGroups);
    }
    public RegionState withFlags(Map<String, String> value) {
        return new RegionState(bounds, members, value, priority, parent, style, memberNames, memberGroups);
    }
    public RegionState withPriority(int value) {
        return new RegionState(bounds, members, flags, value, parent, style, memberNames, memberGroups);
    }
    public RegionState withParent(UUID value) {
        return new RegionState(bounds, members, flags, priority, value, style, memberNames, memberGroups);
    }
    public RegionState withStyle(List<String> value) {
        return new RegionState(bounds, members, flags, priority, parent, value, memberNames, memberGroups);
    }
}
