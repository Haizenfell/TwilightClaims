package com.twilight.claims.network;

import com.sk89q.worldedit.math.BlockVector3;
import com.sk89q.worldguard.protection.managers.RegionManager;
import com.sk89q.worldguard.protection.managers.RemovalStrategy;
import com.sk89q.worldguard.protection.regions.ProtectedCuboidRegion;
import com.sk89q.worldguard.protection.regions.ProtectedRegion;
import com.twilight.claims.TwilightClaims;
import com.twilight.claims.api.*;
import com.twilight.claims.api.event.*;
import com.twilight.claims.api.network.*;
import com.twilight.claims.config.ClaimsConfig;
import com.twilight.claims.config.ClaimRules;
import com.twilight.claims.linked.LinkedRegions;
import com.twilight.claims.manager.ClaimManager;
import com.twilight.claims.manager.ClaimOperations;
import com.twilight.claims.visual.RegionVisualizer;
import com.twilight.claims.wg.ClaimIdentity;
import com.twilight.claims.wg.WGHook;
import org.bukkit.Bukkit;
import org.bukkit.World;
import org.bukkit.event.*;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerChangedWorldEvent;
import org.bukkit.event.player.PlayerTeleportEvent;
import org.bukkit.event.world.WorldUnloadEvent;
import org.bukkit.scheduler.BukkitTask;

import java.nio.charset.StandardCharsets;
import java.util.*;

import static com.twilight.claims.api.ClaimOperationException.Reason.*;

public final class RegionProjector implements Listener, AutoCloseable {
    private final WGHook wg;
    private final ClaimOperations geometry;
    private final RegionVisualizer visualizer;
    private final Map<UUID, Map<UUID, String>> addresses = new HashMap<>();
    private final Map<UUID, Stage> active = new HashMap<>();
    private final Set<UUID> enrolled = new HashSet<>();
    private final Set<UUID> cold = new HashSet<>();
    private final Map<UUID, ProjectionGuard> coldGuards = new HashMap<>();
    private final BukkitTask protectionTask;

    public RegionProjector(TwilightClaims plugin, WGHook wg, ClaimsConfig config, ClaimManager points, RegionVisualizer visualizer) {
        this.wg = wg;
        this.geometry = new ClaimOperations(wg, config, points);
        this.visualizer = visualizer;
        this.protectionTask = Bukkit.getScheduler().runTaskTimer(plugin, this::maintainGuards, 1L, 1L);
    }

    public static void registerFlag() { NetworkMarkers.register(); }

    public static UUID id(ProtectedRegion region) {
        var marker = NetworkMarkers.read(region);
        return marker == null ? null : marker.id();
    }

    public void ready(World world, boolean ready) {
        requireMain();
        RegionManager manager = wg.getManager(world);
        enrolled.add(world.getUID());
        if (ready) {
            if (manager == null) {
                cold.add(world.getUID());
                protectCold(world, null);
                throw failure(WORLD_UNAVAILABLE, "WorldGuard is unavailable in " + world.getName());
            }
            ProjectionGuard guard = coldGuards.remove(world.getUID());
            if (guard != null) guard.remove(manager);
            cold.remove(world.getUID());
        } else {
            cold.add(world.getUID());
            protectCold(world, manager);
        }
    }

    private void protectCold(World world, RegionManager manager) {
        if (manager == null) {
            world.getPlayers().forEach(player -> player.kick(net.kyori.adventure.text.Component.text("World protection is unavailable.")));
            return;
        }
        ProjectionGuard guard = coldGuards.get(world.getUID());
        if (guard == null) {
            ClaimBounds wholeWorld = new ClaimBounds(-30_000_000, world.getMinHeight(), -30_000_000,
                    30_000_000, world.getMaxHeight() - 1, 30_000_000);
            guard = ProjectionGuard.install(manager, "__twclaims_loading__", wholeWorld, true);
            for (ProtectedRegion other : manager.getApplicableRegions(BlockVector3.at(0, world.getMinHeight(), 0)).getRegions()) {
                if (other != guard && ProjectionGuard.cold(other)) manager.removeRegion(other.getId(), RemovalStrategy.UNSET_PARENT_IN_CHILDREN);
            }
        } else guard = guard.restore(manager);
        coldGuards.put(world.getUID(), guard);
    }

    private void maintainGuards() {
        for (Iterator<UUID> it = cold.iterator(); it.hasNext();) {
            UUID worldId = it.next();
            World world = Bukkit.getWorld(worldId);
            if (world != null) protectCold(world, wg.getManager(world));
            else {
                it.remove();
                enrolled.remove(worldId);
                coldGuards.remove(worldId);
            }
        }
        for (Stage stage : active.values()) {
            RegionManager manager = wg.getManager(stage.world);
            if (manager != null) stage.guards.replaceAll(guard -> guard.restore(manager));
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onTeleport(PlayerTeleportEvent event) {
        if (event.getTo() != null && cold.contains(event.getTo().getWorld().getUID())) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void onJoin(PlayerJoinEvent event) {
        if (cold.contains(event.getPlayer().getWorld().getUID()))
            event.getPlayer().kick(net.kyori.adventure.text.Component.text("World protection is loading. Please reconnect shortly."));
    }

    @EventHandler
    public void onChangedWorld(PlayerChangedWorldEvent event) {
        if (cold.contains(event.getPlayer().getWorld().getUID()))
            event.getPlayer().kick(net.kyori.adventure.text.Component.text("World protection is loading. Please reconnect shortly."));
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void afterUnload(WorldUnloadEvent event) {
        UUID world = event.getWorld().getUID();
        for (Iterator<Stage> it = active.values().iterator(); it.hasNext();) {
            Stage stage = it.next();
            if (!stage.address.world().equals(world)) continue;
            stage.detached = true;
            it.remove();
            cold.add(world);
        }
        if (enrolled.contains(world)) cold.add(world);
        coldGuards.remove(world);
        addresses.remove(world);
    }

    public Inventory inventoryCursor(String server, World world) {
        return inventoryCursor(server, world, false);
    }

    Inventory inventoryCursor(String server, World world, boolean newServer) {
        requireMain();
        RegionManager manager = manager(world);
        return new Inventory(server, world, manager, manager.getRegions().keySet().iterator(), newServer);
    }

    public final class Inventory {
        private final String server;
        private final World world;
        private final RegionManager manager;
        private final Iterator<String> keys;
        private final boolean newServer;
        private final Map<UUID, String> seen = new HashMap<>();

        private Inventory(String server, World world, RegionManager manager, Iterator<String> keys, boolean newServer) {
            this.server = server;
            this.world = world;
            this.manager = manager;
            this.keys = keys;
            this.newServer = newServer;
        }

        public boolean done() {
            requireMain();
            return !keys.hasNext();
        }

        public List<NetworkRegion> next(int maxKeys) {
            requireMain();
            if (maxKeys < 1) throw new IllegalArgumentException("Inventory page size must be positive");
            if (manager(world) != manager) throw failure(WORLD_UNAVAILABLE, "The world changed during inventory");
            List<NetworkRegion> result = new ArrayList<>();
            for (int i = 0; i < maxKeys && keys.hasNext(); i++) {
                ProtectedRegion region = manager.getRegion(keys.next());
                if (region == null || region.getOwners().size() == 0) continue;
                if (newServer && NetworkMarkers.tagged(region))
                    throw failure(INVALID_STATE, "Network-tagged region on a new server: " + world.getName() + "/" + region.getId());
                if (!personal(region)) continue;
                if (!(region instanceof ProtectedCuboidRegion) || region.isTransient())
                    throw failure(INVALID_STATE, "Unsupported existing region type: " + region.getId());
                UUID owner = soleOwner(region);
                var marker = NetworkMarkers.read(region);
                UUID claim = sourceId(server, world.getUID(), region);
                if (seen.putIfAbsent(claim, region.getId()) != null)
                    throw failure(INVALID_STATE, "Duplicate region UUID " + claim);
                RegionState state = read(server, world, region);
                NetworkRegion row = new NetworkRegion(claim, server, world.getUID(), world.getName(), region.getId(), owner,
                        marker == null ? ClaimIdentity.numberOf(region.getId()).orElse(0) : marker.number(),
                        marker == null ? 1 : marker.revision(), state, "ACTIVE");
                result.add(row);
                remember(row);
            }
            return List.copyOf(result);
        }
    }

    public List<NetworkRegion> inventory(String server, World world) {
        Inventory cursor = inventoryCursor(server, world);
        List<NetworkRegion> rows = new ArrayList<>();
        while (!cursor.done()) rows.addAll(cursor.next(64));
        rows.sort(Comparator.comparing(NetworkRegion::wgId));
        return List.copyOf(rows);
    }

    public Stage stage(UUID operation, ClaimChangeType type, NetworkRegion before, NetworkRegion after) {
        return stage(operation, type, before, after, true);
    }

    public Stage stage(UUID operation, ClaimChangeType type, NetworkRegion before, NetworkRegion after, boolean enforcePoints) {
        requireMain();
        Objects.requireNonNull(operation);
        Objects.requireNonNull(type);
        NetworkRegion address = before != null ? before : Objects.requireNonNull(after);
        if (before != null && after != null && (!before.id().equals(after.id()) || !before.world().equals(after.world())
                || !before.wgId().equals(after.wgId()) || !before.server().equals(after.server())))
            throw failure(INVALID_STATE, "The operation changed its physical address");
        World world = Bukkit.getWorld(address.world());
        RegionManager manager = manager(world);
        Stage prior = active.get(operation);
        ProtectedRegion actual = manager.getRegion(address.wgId());
        if (after != null) after = withLiveFlags(actual, after, world);
        boolean replay = after == null ? actual == null : matches(actual, after, operation, world);
        if (prior != null && prior.manager == manager && replay && Objects.equals(prior.after, after)) return prior;
        if (!replay) {
            if (before != null && active.containsKey(recoveryId(before)))
                throw failure(SAVE_FAILED, "The previous revision is still being restored");
            if (before == null && actual != null)
                throw failure(prior == null ? CONFLICT : INVALID_STATE, "The region identifier is occupied");
            if (before != null) {
                NetworkRegion live = withLiveFlags(actual, before, world);
                if (live != before) {
                    if (after == null || type == ClaimChangeType.CLEAR_FLAGS)
                        throw failure(CONFLICT, "The region flags changed after the request");
                    after = mergeLiveChanges(before, live, after, type == ClaimChangeType.SET_FLAG);
                    before = live;
                }
            }
            if (before != null && !matches(actual, before, null, world))
                throw failure(INVALID_STATE, "WorldGuard differs from the expected revision of " + address.wgId());
        }
        if (prior != null) prior.retire(manager);
        return apply(world, manager, actual, operation, type, before, after, replay, prior != null, enforcePoints);
    }

    ClaimStore.Observed observe(NetworkRegion row) {
        requireMain();
        World world = Bukkit.getWorld(row.world());
        ProtectedRegion actual = manager(world).getRegion(row.wgId());
        String defaults = actual != null && !NetworkMarkers.tagged(actual) ? ClaimRules.previous(actual) : null;
        return new ClaimStore.Observed(withLiveFlags(actual, row, world), defaults);
    }

    NetworkRegion preserveLaterEdits(NetworkRegion updated, NetworkRegion observed) {
        requireMain();
        NetworkRegion current = observe(observed).region();
        return current == observed ? updated : mergeLiveChanges(observed, current, updated, false);
    }

    private static NetworkRegion mergeLiveChanges(NetworkRegion original, NetworkRegion live, NetworkRegion target, boolean checkConflicts) {
        var old = original.state().flags();
        var current = live.state().flags();
        var flags = new HashMap<>(target.state().flags());
        Set<String> names = new HashSet<>(old.keySet());
        names.addAll(current.keySet());
        for (String name : names) {
            if (Objects.equals(old.get(name), current.get(name))) continue;
            if (checkConflicts && !Objects.equals(old.get(name), flags.get(name)) && !Objects.equals(current.get(name), flags.get(name)))
                throw failure(CONFLICT, "WorldGuard flag changed after the request: " + name);
            if (current.containsKey(name)) flags.put(name, current.get(name));
            else flags.remove(name);
        }
        return target.withState(target.state().withFlags(flags));
    }

    boolean needsBeforeRepair(NetworkRegion row) {
        requireMain();
        if (!"CHANGE_PENDING".equals(row.status()) && !"DELETE_PENDING".equals(row.status())) return false;
        var world = Bukkit.getWorld(row.world());
        var actual = manager(world).getRegion(row.wgId());
        if (!personal(actual)) return false;
        var marker = NetworkMarkers.read(actual);
        if (marker == null) return row.revision() == 1;
        if (!marker.id().equals(row.id()) || marker.revision() > row.revision()) return false;
        return marker.revision() < row.revision() || active.containsKey(recoveryId(row)) || !rawMatch(actual, row, world);
    }

    private static UUID recoveryId(NetworkRegion row) {
        return UUID.nameUUIDFromBytes(("restore:" + row.id() + ":" + row.revision()).getBytes(StandardCharsets.UTF_8));
    }

    public Stage reconcile(NetworkRegion row) {
        requireMain();
        World world = Bukkit.getWorld(row.world());
        RegionManager manager = manager(world);
        ProtectedRegion actual = manager.getRegion(row.wgId());
        boolean deleted = "DELETED".equals(row.status());
        NetworkRegion after = deleted ? null : row;
        UUID recovery = recoveryId(row);
        Stage prior = active.get(recovery);
        if (deleted && actual == null || !deleted && matches(actual, row, null, world)) {
            if (prior != null) {
                if (prior.manager == manager) return prior;
                prior.retire(manager);
                return apply(world, manager, actual, recovery, null, deleted ? row : null, after, true, true, false);
            }
            remember(row);
            return new Stage(world, manager, row, recovery, null, null, after, List.of(), false, true, false);
        }
        if (actual != null) {
            var marker = NetworkMarkers.read(actual);
            if (marker == null) {
                if (deleted || !sourceId(row.server(), row.world(), actual).equals(row.id())
                        || !rawMatch(actual, row, world) || row.revision() != 1)
                    throw failure(INVALID_STATE, "An unmarked region occupies " + row.wgId());
            } else if (!marker.id().equals(row.id()) || marker.revision() > row.revision()
                    || !deleted && marker.revision() == row.revision() && !rawMatch(actual, row, world)
                    && !onlyPriorityDiffers(actual, row, world, marker)) {
                throw failure(INVALID_STATE, "WorldGuard has a conflicting region or revision at " + row.wgId());
            }
        }
        if (prior != null) prior.retire(manager);
        return apply(world, manager, actual, recovery, null, deleted ? row : null, after, false, true, false);
    }

    private Stage apply(World world, RegionManager manager, ProtectedRegion actual, UUID operation, ClaimChangeType type,
                        NetworkRegion before, NetworkRegion after, boolean replay, boolean recovery, boolean enforcePoints) {
        NetworkRegion address = before == null ? after : before;
        ProtectedCuboidRegion next = null;
        Claim previousSnapshot = actual == null ? null : snapshot(world, actual);
        if (!replay) {
            if (after == null) checkChildren(manager, actual);
            else {
                next = proposed(world, manager, after, operation, recovery);
                validateGeometry(world, actual, next, before, after, type, recovery);
            }
            if (!recovery) {
                ClaimPreChangeEvent pre = new ClaimPreChangeEvent(type, previousSnapshot,
                        changes(operation, type, world, before, after, next, enforcePoints));
                Bukkit.getPluginManager().callEvent(pre);
                if (pre.isCancelled()) throw failure(CANCELLED, "The claim change was cancelled");
                if (manager(world) != manager || manager.getRegion(address.wgId()) != actual
                        || before != null && !matches(actual, before, null, world))
                    throw failure(INVALID_STATE, "The claim changed during the pre-change event");
                if (after == null) checkChildren(manager, actual);
                else {
                    next = proposed(world, manager, after, operation, false);
                    validateGeometry(world, actual, next, before, after, type, false);
                }
            }
        }
        List<ProjectionGuard> guards = new ArrayList<>();
        String prefix = "__twclaims_hold_" + operation.toString().replace("-", "");
        ClaimBounds oldBounds = actual == null ? null : RegionData.bounds(actual);
        if (before != null && before.state() != null) oldBounds = before.state().bounds();
        try {
            if (oldBounds != null) guards.add(ProjectionGuard.install(manager, prefix + "_old", oldBounds, false));
            if (after != null && !after.state().bounds().equals(oldBounds))
                guards.add(ProjectionGuard.install(manager, prefix + "_new", after.state().bounds(), false));
        } catch (RuntimeException denied) {
            guards.forEach(guard -> guard.remove(manager));
            throw denied;
        }
        Stage stage = new Stage(world, manager, address, operation, type, previousSnapshot, after,
                guards, true, recovery || replay, true);
        active.put(operation, stage);
        try {
            if (!replay) {
                if (next == null) manager.removeRegion(address.wgId(), RemovalStrategy.UNSET_PARENT_IN_CHILDREN);
                else manager.addRegion(next);
            }
            remember(address);
            return stage;
        } catch (RuntimeException uncertain) {
            if (manager.getRegion(address.wgId()) == actual
                    && (recovery || before == null || matches(actual, before, null, world))) {
                guards.forEach(guard -> guard.remove(manager));
                active.remove(operation, stage);
            }
            throw new ClaimOperationException(SAVE_FAILED, "Uncertain projection for " + operation, uncertain);
        }
    }

    private void validateGeometry(World world, ProtectedRegion actual, ProtectedCuboidRegion next,
                                  NetworkRegion before, NetworkRegion after, ClaimChangeType type, boolean recovery) {
        if (!recovery && (before == null || type == ClaimChangeType.RESIZE)) {
            geometry.validateWorldBounds(world, after.state().bounds());
        }
        if (actual == null || type == ClaimChangeType.RESIZE || type == ClaimChangeType.SET_PARENT
                || actual != null && !RegionData.bounds(actual).equals(after.state().bounds())) {
            var bounds = after.state().bounds();
            var conflict = wg.checkProximity(world, min(bounds), max(bounds), next);
            if (conflict != null) throw failure(CONFLICT, "Overlap with " + conflict.getOther().getId());
        }
    }

    private ProtectedCuboidRegion proposed(World world, RegionManager manager, NetworkRegion after,
                                            UUID operation, boolean recovery) {
        if (!ClaimIdentity.isClaimId(after.wgId())) throw failure(INVALID_INPUT, "Invalid personal WorldGuard identifier");
        ClaimBounds bounds = after.state().bounds();
        ProtectedCuboidRegion region = new ProtectedCuboidRegion(after.wgId(), min(bounds), max(bounds));
        region.getOwners().addPlayer(after.owner());
        try {
            RegionData.apply(region, after.state());
        } catch (RuntimeException badInput) {
            throw new ClaimOperationException(recovery ? INVALID_STATE : INVALID_INPUT, "Invalid flags or boundary style", badInput);
        }
        UUID parentId = after.state().parent();
        if (parentId != null) {
            if (parentId.equals(after.id())) throw failure(INVALID_INPUT, "A claim cannot be its own parent");
            ProtectedRegion parent = findParent(world, manager, after.server(), parentId);
            if (!(parent instanceof ProtectedCuboidRegion) || !personal(parent))
                throw failure(recovery ? WORLD_UNAVAILABLE : INVALID_INPUT, "Parent is absent from this world: " + parentId);
            if (!parent.contains(min(bounds)) || !parent.contains(max(bounds)))
                throw failure(INVALID_BOUNDS, "Parent must contain its child");
            Set<String> ancestors = new HashSet<>();
            for (ProtectedRegion ancestor = parent; ancestor != null; ancestor = ancestor.getParent()) {
                if (!ancestors.add(ancestor.getId()) || ancestor.getId().equalsIgnoreCase(after.wgId()))
                    throw failure(INVALID_INPUT, "Circular claim inheritance");
            }
            try { region.setParent(parent); }
            catch (ProtectedRegion.CircularInheritanceException cycle) { throw failure(INVALID_INPUT, "Circular claim inheritance"); }
        }
        if (!RegionData.sameState(read(after.server(), world, region), after.state()))
            throw failure(recovery ? INVALID_STATE : INVALID_INPUT, "Use canonical block states and serializable region flags");
        NetworkMarkers.write(region, after.id(), after.revision(), after.number(), operation);
        return region;
    }

    private ProtectedRegion findParent(World world, RegionManager manager, String server, UUID id) {
        Map<UUID, String> cache = addresses.computeIfAbsent(world.getUID(), key -> new HashMap<>());
        String known = cache.get(id);
        ProtectedRegion found = known == null ? null : manager.getRegion(known);
        if (found != null && id.equals(sourceId(server, world.getUID(), found))) return found;
        for (ProtectedRegion candidate : manager.getRegions().values()) {
            if (personal(candidate) && id.equals(sourceId(server, world.getUID(), candidate))) {
                cache.put(id, candidate.getId());
                return candidate;
            }
        }
        return null;
    }

    private static void checkChildren(RegionManager manager, ProtectedRegion actual) {
        if (actual != null && manager.getRegions().values().stream().map(ProtectedRegion::getParent)
                .anyMatch(parent -> parent != null && parent.getId().equalsIgnoreCase(actual.getId())))
            throw failure(HAS_CHILDREN, "The claim still has child regions");
    }

    private static boolean matches(ProtectedRegion actual, NetworkRegion row, UUID operation, World world) {
        if (actual == null || row == null || !personal(actual)) return false;
        var marker = NetworkMarkers.read(actual);
        return marker != null && marker.id().equals(row.id()) && marker.revision() == row.revision()
                && marker.number() == row.number() && (operation == null || operation.equals(marker.operation()))
                && rawMatch(actual, row, world);
    }

    private static NetworkRegion withLiveFlags(ProtectedRegion actual, NetworkRegion row, World world) {
        if (!(actual instanceof ProtectedCuboidRegion) || actual.isTransient() || !personal(actual)) return row;
        var marker = NetworkMarkers.read(actual);
        if (marker == null || !marker.id().equals(row.id()) || marker.revision() != row.revision()
                || marker.number() != row.number() || !soleOwner(actual).equals(row.owner())) return row;
        RegionState live = read(row.server(), world, actual);
        if (live.flags().equals(row.state().flags())) return row;
        if (!live.withFlags(row.state().flags()).withPriority(row.state().priority()).equals(row.state()))
            throw failure(INVALID_STATE, "WorldGuard changed more than flags at " + row.wgId());
        RegionData.validateFlags(live.flags());
        return row.withState(row.state().withFlags(live.flags()));
    }

    private static boolean onlyPriorityDiffers(ProtectedRegion actual, NetworkRegion row, World world, NetworkMarkers.Marker marker) {
        return marker.number() == row.number() && actual instanceof ProtectedCuboidRegion && !LinkedRegions.isLinked(actual)
                && soleOwner(actual).equals(row.owner())
                && RegionData.sameState(read(row.server(), world, actual).withPriority(row.state().priority()), row.state());
    }

    private static boolean rawMatch(ProtectedRegion actual, NetworkRegion row, World world) {
        return actual instanceof ProtectedCuboidRegion && !LinkedRegions.isLinked(actual)
                && soleOwner(actual).equals(row.owner())
                && RegionData.sameState(read(row.server(), world, actual), row.state());
    }

    private static RegionState read(String server, World world, ProtectedRegion region) {
        ProtectedRegion parent = region.getParent();
        if (parent != null && !personal(parent))
            throw failure(INVALID_STATE, "Personal region " + region.getId() + " has an external parent");
        return RegionData.read(region, parent == null ? null : sourceId(server, world.getUID(), parent));
    }

    private static UUID soleOwner(ProtectedRegion region) {
        var owners = region.getOwners();
        if (owners.getUniqueIds().size() != 1 || !owners.getPlayers().isEmpty() || !owners.getGroups().isEmpty())
            throw failure(INVALID_STATE, "Expected one UUID owner on " + region.getId());
        return owners.getUniqueIds().iterator().next();
    }

    private static UUID sourceId(String server, UUID world, ProtectedRegion region) {
        var marker = NetworkMarkers.read(region);
        return marker == null ? UUID.nameUUIDFromBytes((server + "\0" + world + "\0" + region.getId()).getBytes(StandardCharsets.UTF_8))
                : marker.id();
    }

    private static boolean personal(ProtectedRegion region) {
        return region != null && region.getOwners().size() > 0 && !LinkedRegions.isLinked(region)
                && (ClaimIdentity.isClaimId(region.getId()) || NetworkMarkers.tagged(region));
    }

    private void remember(NetworkRegion row) {
        addresses.computeIfAbsent(row.world(), id -> new HashMap<>()).put(row.id(), row.wgId());
    }

    private Claim snapshot(World world, ProtectedRegion region) {
        ProtectedRegion parent = region.getParent();
        return new Claim(new ClaimKey(world.getUID(), region.getId()), wg.getDisplayName(region),
                RegionData.bounds(region), region.getOwners().getUniqueIds(), region.getMembers().getUniqueIds(),
                region.getPriority(), parent == null ? null : new ClaimKey(world.getUID(), parent.getId()),
                visualizer.getBoundaryStyle(region));
    }

    private static Map<String, Object> changes(UUID operation, ClaimChangeType type, World world,
                                                NetworkRegion before, NetworkRegion after, ProtectedRegion next, boolean enforcePoints) {
        Map<String, Object> changes = new HashMap<>();
        changes.put("operationId", operation);
        changes.put("worldId", world.getUID());
        if (after == null) return changes;
        if (type == ClaimChangeType.CREATE || type == ClaimChangeType.RESIZE || type == ClaimChangeType.TRANSFER_OWNER)
            changes.put("enforcePointLimit", enforcePoints);
        changes.put("owner", after.owner());
        changes.put("bounds", after.state().bounds());
        changes.put("state", after.state());
        if (next.getParent() != null) changes.put("parent", new ClaimKey(world.getUID(), next.getParent().getId()));
        if (type == ClaimChangeType.SET_PRIORITY) changes.put("priority", after.state().priority());
        if (type == ClaimChangeType.ADD_MEMBER || type == ClaimChangeType.REMOVE_MEMBER) {
            Set<UUID> delta = new HashSet<>(type == ClaimChangeType.ADD_MEMBER ? after.state().members() : before.state().members());
            delta.removeAll(type == ClaimChangeType.ADD_MEMBER ? before.state().members() : after.state().members());
            if (delta.size() == 1) changes.put("member", delta.iterator().next());
        }
        if (type == ClaimChangeType.SET_FLAG) {
            Set<String> names = new HashSet<>(before.state().flags().keySet());
            names.addAll(after.state().flags().keySet());
            for (String name : names) {
                if (!Objects.equals(before.state().flags().get(name), after.state().flags().get(name))) {
                    changes.put("flag", name);
                    var flag = RegionData.flag(name);
                    Object value = next.getFlag(flag);
                    if (value != null) changes.put("value", value);
                    break;
                }
            }
        }
        com.twilight.claims.visual.BoundaryStyles.get(next).ifPresent(style -> changes.put("boundaryStyle", style));
        return changes;
    }

    public static void flushBatch(List<Stage> stages) {
        if (stages.isEmpty()) return;
        RegionManager manager = stages.getFirst().manager;
        boolean needsFlush = false;
        for (Stage stage : stages) {
            if (stage.manager != manager) throw new IllegalArgumentException("A WorldGuard save batch must use one manager");
            if (stage.detached) throw failure(WORLD_UNAVAILABLE, "The WorldGuard save belongs to an unloaded world");
            needsFlush |= stage.needsFlush;
        }
        if (!needsFlush) return;
        if (Bukkit.isPrimaryThread()) throw new IllegalStateException("Network WorldGuard saves require a worker");
        try {
            manager.save();
            stages.forEach(stage -> stage.flushed = true);
        } catch (Exception failure) {
            throw new ClaimOperationException(SAVE_FAILED, "WorldGuard flush failed", failure);
        }
    }

    public final class Stage {
        private final World world;
        private final RegionManager manager;
        private final NetworkRegion address;
        private final UUID operation;
        private final ClaimChangeType type;
        private final Claim before;
        private final NetworkRegion after;
        private final List<ProjectionGuard> guards;
        private final boolean needsFlush;
        private final boolean recovery;
        private final boolean notify;
        private volatile boolean flushed;
        private volatile boolean detached;
        private boolean complete;

        private Stage(World world, RegionManager manager, NetworkRegion address, UUID operation, ClaimChangeType type,
                      Claim before, NetworkRegion after, List<ProjectionGuard> guards,
                      boolean needsFlush, boolean recovery, boolean notify) {
            this.world = world;
            this.manager = manager;
            this.address = address;
            this.operation = operation;
            this.type = type;
            this.before = before;
            this.after = after;
            this.guards = guards;
            this.needsFlush = needsFlush;
            this.recovery = recovery;
            this.notify = notify;
        }

        public boolean needsFlush() { return needsFlush; }

        public void flush() {
            flushBatch(List.of(this));
        }

        public void verify() {
            verify(false);
        }

        Map<String, String> confirmedFlags() {
            verify();
            return after == null ? null : after.state().flags();
        }

        private void verify(boolean allowLaterFlags) {
            requireMain();
            if (detached) throw failure(WORLD_UNAVAILABLE, "World unloaded before the operation could be confirmed");
            if (needsFlush && !flushed) throw failure(SAVE_FAILED, "WorldGuard has not confirmed the write");
            if (Bukkit.getWorld(address.world()) != world || wg.getManager(world) != manager)
                throw failure(WORLD_UNAVAILABLE, "World changed before the operation could be confirmed");
            ProtectedRegion actual = manager.getRegion(address.wgId());
            UUID expectedOperation = needsFlush && !recovery ? operation : null;
            if (after == null ? actual == null : matches(actual, after, expectedOperation, world)) return;
            if (allowLaterFlags && after != null && matches(actual, withLiveFlags(actual, after, world), expectedOperation, world)) return;
            throw failure(INVALID_STATE, "Projection changed before the operation could be confirmed");
        }

        public void committed() {
            requireMain();
            if (complete) return;
            verify(true);
            guards.forEach(guard -> guard.remove(manager));
            active.remove(operation, this);
            complete = true;
            if (!notify) return;
            ClaimKey key = new ClaimKey(address.world(), address.wgId());
            ProtectedRegion current = manager.getRegion(address.wgId());
            if (current == null) {
                visualizer.clearRegion(world, key.regionId());
                var cache = addresses.get(address.world());
                if (cache != null) cache.remove(address.id());
            } else visualizer.refreshRegion(world, current);
            if (recovery) Bukkit.getPluginManager().callEvent(new ClaimReconciledEvent(address.id(), operation, key));
            else Bukkit.getPluginManager().callEvent(new ClaimChangeEvent(type, before, current == null ? null : snapshot(world, current)));
        }

        private void retire(RegionManager currentManager) {
            guards.forEach(guard -> guard.remove(currentManager));
            active.remove(operation, this);
        }
    }

    private RegionManager manager(World world) {
        if (world == null || Bukkit.getWorld(world.getUID()) != world) throw failure(WORLD_UNAVAILABLE, "World is unavailable");
        RegionManager manager = wg.getManager(world);
        if (manager == null) throw failure(WORLD_UNAVAILABLE, "WorldGuard is unavailable in " + world.getName());
        return manager;
    }

    private static BlockVector3 min(ClaimBounds b) { return BlockVector3.at(b.minX(), b.minY(), b.minZ()); }
    private static BlockVector3 max(ClaimBounds b) { return BlockVector3.at(b.maxX(), b.maxY(), b.maxZ()); }
    private static void requireMain() {
        if (!Bukkit.isPrimaryThread()) throw new IllegalStateException("Network projections require the server thread");
    }
    private static ClaimOperationException failure(ClaimOperationException.Reason reason, String message) {
        return new ClaimOperationException(reason, message);
    }

    @Override public void close() {
        requireMain();
        protectionTask.cancel();
        HandlerList.unregisterAll(this);
        for (Stage stage : List.copyOf(active.values())) {
            World world = Bukkit.getWorld(stage.address.world());
            if (world != null) {
                ready(world, false);
                RegionManager current = wg.getManager(world);
                if (current != null) stage.retire(current);
            }
            stage.guards.forEach(guard -> guard.remove(stage.manager));
        }
        active.clear();
        addresses.clear();
    }
}
