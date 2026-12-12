package com.twilight.claims.command.claim;

import com.twilight.claims.TwilightClaims;
import com.twilight.claims.api.ClaimBounds;
import com.twilight.claims.api.ClaimChangeType;
import com.twilight.claims.api.ClaimKey;
import com.twilight.claims.api.network.*;
import com.twilight.claims.config.Messages;
import com.twilight.claims.network.NetworkClaimsService;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;

import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.function.Consumer;

public final class NetworkClaimUi {
    private NetworkClaimUi() {}

    public static NetworkClaimsService service() {
        TwilightClaims plugin = TwilightClaims.getInstance();
        return plugin == null ? null : plugin.getNetwork();
    }

    public static <T> void reply(Player player, Messages msg, CompletionStage<T> stage, Consumer<T> success) {
        TwilightClaims plugin = TwilightClaims.getInstance();
        UUID viewer = player.getUniqueId();
        stage.whenComplete((value, error) -> {
            Runnable deliver = () -> {
                if (!plugin.isEnabled() || Bukkit.getPlayer(viewer) != player) return;
                if (error != null) {
                    msg.send(player, "network_unavailable", s -> s);
                } else {
                    success.accept(value);
                }
            };
            if (Bukkit.isPrimaryThread()) deliver.run();
            else if (plugin.isEnabled()) {
                try {
                    Bukkit.getScheduler().runTask(plugin, deliver);
                } catch (org.bukkit.plugin.IllegalPluginAccessException stopped) {
                    if (plugin.isEnabled()) throw stopped;
                }
            }
        });
    }

    static void create(Player player, Messages msg, int radius, Consumer<NetworkRegion> success,
                       Consumer<NetworkRegion> conflict) {
        var network = service();
        var at = player.getLocation();
        ClaimBounds bounds;
        try {
            bounds = ClaimBounds.fullHeight(player.getWorld(), Math.subtractExact(at.getBlockX(), radius),
                    Math.subtractExact(at.getBlockZ(), radius), Math.addExact(at.getBlockX(), radius), Math.addExact(at.getBlockZ(), radius));
        } catch (ArithmeticException | IllegalArgumentException invalid) {
            msg.send(player, "region_invalid_size", s -> s);
            return;
        }
        RegionState state = new RegionState(bounds, Set.of(), Map.of(), 0, null, List.of());
        NetworkRegion desired = new NetworkRegion(UUID.randomUUID(), network.serverId(), player.getWorld().getUID(),
                player.getWorld().getName(), "", player.getUniqueId(), 0L, 0L, state, "NEW");
        submit(player, msg, ClaimChangeType.CREATE, desired, bounds.area(), success, conflict);
    }

    public static void resize(Player player, Messages msg, ClaimKey key, ClaimBounds bounds, Consumer<NetworkRegion> success) {
        var current = ownLocal(player, msg, key);
        if (current == null) return;
        var desired = current.withState(current.state().withBounds(bounds));
        submit(player, msg, ClaimChangeType.RESIZE, desired, Math.max(0L, bounds.area() - current.state().bounds().area()), success);
    }

    public static void trust(Player player, Messages msg, ClaimKey key, UUID target, boolean add, Consumer<NetworkRegion> success) {
        var current = ownLocal(player, msg, key);
        if (current == null) return;
        var members = new HashSet<>(current.state().members());
        if (add) members.add(target);
        else members.remove(target);
        submit(player, msg, add ? ClaimChangeType.ADD_MEMBER : ClaimChangeType.REMOVE_MEMBER,
                current.withState(current.state().withMembers(members)), 0, success);
    }

    private static NetworkRegion ownLocal(Player player, Messages msg, ClaimKey key) {
        NetworkRegion current = service().local(key).orElse(null);
        if (current == null) msg.send(player, "network_unavailable", s -> s);
        else if (!current.owner().equals(player.getUniqueId())) {
            msg.send(player, "not_owner", s -> s);
            return null;
        }
        return current;
    }

    static void submit(Player player, Messages msg, ClaimChangeType type, NetworkRegion desired, long need, Consumer<NetworkRegion> success) {
        submit(player, msg, type, desired, need, success, null);
    }

    private static void submit(Player player, Messages msg, ClaimChangeType type, NetworkRegion desired, long need,
                               Consumer<NetworkRegion> success, Consumer<NetworkRegion> conflict) {
        var network = service();
        UUID operation = UUID.randomUUID();
        NetworkChange request = new NetworkChange(operation, type, player.getUniqueId(), desired.revision(), desired, true);
        var outcome = network.submit(request).thenCompose(result -> {
            if (isPending(result.status()) && network.serverId().equals(desired.server())) {
                return network.await(operation).exceptionally(error -> new NetworkResult(operation, "UNKNOWN", "", desired));
            }
            return CompletableFuture.completedFuture(result);
        });
        reply(player, msg, outcome, result -> {
            if (isPending(result.status()) || "UNKNOWN".equals(result.status())) return;
            if ("APPLIED".equals(result.status())) {
                success.accept(result.region() == null ? desired : result.region());
            } else {
                String code = "REJECTED".equals(result.status()) ? result.detail() : result.status();
                if ("CONFLICT".equals(code) && conflict != null) {
                    conflict.accept(desired);
                    return;
                }
                String message = switch (code == null ? "" : code) {
                    case "NOT_ENOUGH_POINTS" -> "not_enough_points";
                    case "INVALID_BOUNDS" -> "region_invalid_size";
                    case "INVALID_OWNER", "DENIED" -> "not_owner";
                    case "STALE", "STALE_REVISION", "STALE_VERSION", "NOT_FOUND" -> "claim_delete_changed";
                    case "HAS_CHILDREN" -> "region_has_children";
                    case "CONFLICT" -> "network_region_conflict";
                    case "CANCELLED" -> "claim_action_cancelled";
                    case "SAVE_FAILED" -> "region_save_failed";
                    default -> "network_unavailable";
                };
                String free = network.cachedPoints(player.getUniqueId()).map(p -> Long.toString(p.free())).orElse("?");
                msg.send(player, message, s -> s.replace("%need%", Long.toString(need)).replace("%free%", free));
            }
        });
    }

    private static boolean isPending(String status) {
        return "PENDING".equals(status) || "RUNNING".equals(status);
    }
}
