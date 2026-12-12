package com.twilight.claims.command.claim;

import com.sk89q.worldedit.math.BlockVector3;
import com.sk89q.worldguard.protection.flags.Flag;
import com.sk89q.worldguard.protection.regions.ProtectedRegion;
import com.twilight.claims.api.ClaimOperationException;
import com.twilight.claims.api.ClaimChangeType;
import com.twilight.claims.api.ClaimKey;
import com.twilight.claims.api.network.NetworkClanProvider;
import com.twilight.claims.api.linked.LinkedClaimAction;
import com.twilight.claims.config.Messages;
import com.twilight.claims.linked.LinkedRegions;
import com.twilight.claims.TwilightClaims;
import com.twilight.claims.visual.RegionVisualizer;
import com.twilight.claims.wg.WGHook;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.event.HoverEvent;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerQuitEvent;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.LongSupplier;
import java.util.List;
import java.util.stream.Collectors;

public final class ClaimDeletionService implements Listener, AutoCloseable {
    private static final long LIFETIME_MILLIS = 30_000;
    private static final int MAX_ACTIONS_PER_PLAYER = 64;
    private final WGHook wg;
    private final Messages messages;
    private final RegionVisualizer visualizer;
    private final LongSupplier clock;
    private final Map<UUID, LinkedHashMap<String, Request>> requests = new HashMap<>();

    public ClaimDeletionService(WGHook wg, Messages messages, RegionVisualizer visualizer) {
        this(wg, messages, visualizer, () -> System.nanoTime() / 1_000_000L);
    }

    ClaimDeletionService(WGHook wg, Messages messages, RegionVisualizer visualizer, LongSupplier clock) {
        this.wg = wg;
        this.messages = messages;
        this.visualizer = visualizer;
        this.clock = clock;
    }

    public String createRequest(Player player, WGHook.ClaimRef ref) {
        var network = NetworkClaimUi.service();
        if (network != null && !LinkedRegions.isLinked(ref.region())) {
            var key = new ClaimKey(ref.world().getUID(), ref.region().getId());
            var entry = network.local(key).orElseThrow(() -> new ClaimOperationException(
                    ClaimOperationException.Reason.INVALID_STATE, "Network claim unavailable"));
            return createRequest(player, NetworkListEntry.of(entry));
        }
        return store(player, ref, Stage.LIST);
    }

    String createRequest(Player player, NetworkListEntry entry) {
        return store(player, Request.forNetwork(entry), Stage.LIST);
    }

    boolean mayRequest(Player player, ProtectedRegion region) {
        if (LinkedRegions.isLinked(region)) {
            return TwilightClaims.getInstance().getLinkedApi().mayUse(player.getUniqueId(), region, LinkedClaimAction.DELETE);
        }
        return player.hasPermission("twilight.claim.command.unclaim");
    }

    public void requestCurrent(Player player) {
        ProtectedRegion region = wg.getClaimAt(player, player.getLocation());
        if (region == null) {
            messages.send(player, "no_region", text -> text);
            return;
        }
        var network = NetworkClaimUi.service();
        if (network != null && !LinkedRegions.isLinked(region)) {
            var record = network.local(new ClaimKey(player.getWorld().getUID(), region.getId())).orElse(null);
            if (record == null) {
                messages.send(player, "network_unavailable", s -> s);
                return;
            }
            request(player, createRequest(player, NetworkListEntry.of(record)));
            return;
        }
        if (network != null && LinkedRegions.isLinked(region)) {
            NetworkClanProvider provider = Bukkit.getServicesManager().load(NetworkClanProvider.class);
            if (provider != null) {
                var definition = LinkedRegions.definition(region).orElse(null);
                if (definition == null || !provider.serverId().equals(network.serverId())) {
                    messages.send(player, "network_clan_unavailable", s -> s);
                    return;
                }
                NetworkClaimUi.reply(player, messages, provider.findVisible(player.getUniqueId()), visible -> {
                    var entry = visible.filter(row -> row.region().equals(definition.instanceId())).orElse(null);
                    if (entry == null) messages.send(player, "not_owner", s -> s);
                    else request(player, createRequest(player, NetworkListEntry.of(entry)));
                });
                return;
            }
        }
        request(player, createRequest(player, new WGHook.ClaimRef(player.getWorld(), region)));
    }

    public void request(Player player, String token) {
        Request request = consume(player, token, Stage.LIST);
        if (request == null) {
            expired(player);
            return;
        }
        Messages.Placeholder placeholders;
        String prompt;
        if (request.network() != null) {
            NetworkListEntry entry = request.network();
            if (!validateNetwork(player, entry)) return;
            placeholders = entry.text(player.getName(), messages);
            prompt = entry.clan() == null ? "network_delete_confirm" : "network_delete_clan_confirm";
        } else {
            WGHook.ClaimRef ref = validate(player, request);
            if (ref == null) return;
            placeholders = ClaimPresentation.placeholders(player, ref, wg, messages);
            prompt = LinkedRegions.isLinked(ref.region()) ? "claim_delete_clan_confirm" : "claim_delete_confirm";
        }
        var pending = requests.get(player.getUniqueId());
        if (pending != null) pending.values().removeIf(value -> value.stage() == Stage.CONFIRM);
        String confirmation = store(player, request, Stage.CONFIRM);
        messages.sendList(player, prompt, placeholders);
        Component confirm = messages.component("claim_delete_confirm_button", placeholders)
                .clickEvent(ClickEvent.runCommand("/claim confirm " + confirmation))
                .hoverEvent(HoverEvent.showText(messages.component("claim_delete_confirm_hover", placeholders)));
        Component cancel = messages.component("claim_delete_cancel_button", placeholders)
                .clickEvent(ClickEvent.runCommand("/claim cancel " + confirmation));
        player.sendMessage(confirm.append(Component.space()).append(cancel));
    }

    private void deleteLinked(Player player, WGHook.ClaimRef ref) {
        var definition = LinkedRegions.definition(ref.region()).orElse(null);
        if (definition == null) {
            messages.send(player, "claim_delete_changed", text -> text);
            return;
        }
        var linkedApi = TwilightClaims.getInstance().getLinkedApi();
        try {
            linkedApi.delete(ref.world().getUID(), definition.instanceId(), player);
            linkedApi.notifyDeleted(player, definition);
        } catch (ClaimOperationException failure) {
            linkedApi.notifyFailure(player, failure);
        }
    }

    public void confirm(Player player, String token) {
        Request request = consume(player, token, Stage.CONFIRM);
        if (request != null && request.network() != null) {
            confirmNetwork(player, request.network());
            return;
        }
        WGHook.ClaimRef ref = validate(player, request);
        if (ref == null) return;
        if (LinkedRegions.isLinked(ref.region())) {
            deleteLinked(player, ref);
            return;
        }
        var placeholders = ClaimPresentation.placeholders(player, ref, wg, messages);
        if (!wg.removeClaim(player, ref.world().getUID(), ref.region().getId())) return;
        visualizer.clear(player);
        messages.send(player, "region_delete", placeholders);
    }

    private boolean validateNetwork(Player player, NetworkListEntry entry) {
        if (NetworkClaimUi.service() == null || !entry.active()) {
            messages.send(player, "claim_delete_changed", s -> s);
            return false;
        }
        if (entry.personal() != null && (!entry.personal().owner().equals(player.getUniqueId()) ||
                !player.hasPermission("twilight.claim.command.unclaim"))) {
            messages.send(player, "no_permission", s -> s);
            return false;
        }
        return true;
    }

    private void confirmNetwork(Player player, NetworkListEntry entry) {
        if (!validateNetwork(player, entry)) return;
        if (entry.personal() != null) {
            NetworkClaimUi.submit(player, messages, ClaimChangeType.DELETE, entry.personal(), 0, ignored ->
                    messages.send(player, "region_delete", entry.text(player.getName(), messages)));
            return;
        }
        NetworkClanProvider provider = Bukkit.getServicesManager().load(NetworkClanProvider.class);
        if (provider == null || !provider.serverId().equals(NetworkClaimUi.service().serverId())) {
            messages.send(player, "network_clan_unavailable", s -> s);
            return;
        }
        UUID operation = UUID.randomUUID();
        NetworkClaimUi.reply(player, messages, provider.requestDeletion(operation, player.getUniqueId(), entry.clan()), status -> {
            if ("PENDING".equals(status) || "DATABASE_COMMIT_UNKNOWN".equals(status)) return;
            String key = switch (status) {
                case "STALE_VERSION", "CLAIM_NOT_SET" -> "claim_delete_changed";
                case "NO_PERMISSION", "NOT_MEMBER" -> "no_permission";
                default -> "network_clan_unavailable";
            };
            messages.send(player, key, s -> s.replace("%server%", messages.getServerName(entry.server())));
        });
    }

    public void cancel(Player player, String token) {
        Request request = consume(player, token, Stage.CONFIRM);
        if (request == null) {
            expired(player);
            return;
        }
        messages.send(player, "claim_delete_cancelled", text -> text);
    }

    private String store(Player player, WGHook.ClaimRef ref, Stage stage) {
        return store(player, new Request(ref.world().getUID(), ref.region().getId(), ref.region(),
                Snapshot.of(ref.region()), null, 0, stage), stage);
    }

    private String store(Player player, Request request, Stage stage) {
        long now = clock.getAsLong();
        var pending = requests.computeIfAbsent(player.getUniqueId(), ignored -> new LinkedHashMap<>());
        pending.values().removeIf(value -> now >= value.expiresAt());
        while (pending.size() >= MAX_ACTIONS_PER_PLAYER) pending.remove(pending.keySet().iterator().next());
        String token = UUID.randomUUID().toString();
        pending.put(token, new Request(request.worldId(), request.regionId(), request.region(),
                request.snapshot(), request.network(), now + LIFETIME_MILLIS, stage));
        return token;
    }

    private Request consume(Player player, String token, Stage stage) {
        var pending = requests.get(player.getUniqueId());
        if (pending == null) return null;
        long now = clock.getAsLong();
        pending.values().removeIf(value -> now >= value.expiresAt());
        Request request = pending.get(token);
        if (request != null && request.stage() == stage) pending.remove(token);
        if (pending.isEmpty()) requests.remove(player.getUniqueId());
        return request != null && request.stage() == stage ? request : null;
    }

    private WGHook.ClaimRef validate(Player player, Request request) {
        if (request == null) {
            expired(player);
            return null;
        }
        var world = Bukkit.getWorld(request.worldId());
        if (world == null) {
            messages.send(player, "claim_world_unavailable", text -> text);
            return null;
        }
        ProtectedRegion current = wg.getClaim(request.worldId(), request.regionId());
        if (current == null || current != request.region() || !Snapshot.of(current).equals(request.snapshot())) {
            messages.send(player, "claim_delete_changed", text -> text);
            return null;
        }
        if (!wg.isOwner(player, current)) {
            messages.send(player, "not_owner", text -> text);
            return null;
        }
        if (!mayRequest(player, current)) {
            messages.send(player, "no_permission", text -> text);
            return null;
        }
        return new WGHook.ClaimRef(world, current);
    }

    private void expired(Player player) {
        messages.send(player, "claim_action_expired", text -> text);
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent event) {
        clear(event.getPlayer());
    }

    public void clear(Player player) {
        requests.remove(player.getUniqueId());
    }

    @Override
    public void close() {
        requests.clear();
    }

    private enum Stage { LIST, CONFIRM }
    private record Request(UUID worldId, String regionId, ProtectedRegion region,
                           Snapshot snapshot, NetworkListEntry network, long expiresAt, Stage stage) {
        static Request forNetwork(NetworkListEntry entry) {
            return new Request(null, null, null, null, entry, 0, Stage.LIST);
        }
    }

    private record Snapshot(BlockVector3 min, BlockVector3 max,
                            Set<UUID> owners, Set<String> ownerNames, Set<String> ownerGroups,
                            Set<UUID> members, Set<String> memberNames, Set<String> memberGroups,
                            int priority, ProtectedRegion parent, Map<Flag<?>, Object> flags) {
        static Snapshot of(ProtectedRegion region) {
            return new Snapshot(region.getMinimumPoint(), region.getMaximumPoint(),
                    Set.copyOf(region.getOwners().getUniqueIds()), Set.copyOf(region.getOwners().getPlayers()),
                    Set.copyOf(region.getOwners().getGroups()), Set.copyOf(region.getMembers().getUniqueIds()),
                    Set.copyOf(region.getMembers().getPlayers()), Set.copyOf(region.getMembers().getGroups()),
                    region.getPriority(), region.getParent(), snapshotFlags(region.getFlags()));
        }

        private static Map<Flag<?>, Object> snapshotFlags(Map<Flag<?>, Object> flags) {
            Map<Flag<?>, Object> result = new HashMap<>();
            flags.forEach((flag, value) -> result.put(flag, freeze(value)));
            return Map.copyOf(result);
        }

        private static Object freeze(Object value) {
            if (value instanceof Set<?> set) return set.stream().map(Snapshot::freeze).collect(Collectors.toUnmodifiableSet());
            if (value instanceof List<?> list) return list.stream().map(Snapshot::freeze).toList();
            if (value instanceof Map<?, ?> map) {
                Map<Object, Object> copy = new HashMap<>();
                map.forEach((key, entry) -> copy.put(freeze(key), freeze(entry)));
                return Map.copyOf(copy);
            }
            return value;
        }
    }
}
