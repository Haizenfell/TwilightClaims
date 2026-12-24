package com.twilight.claims.network;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.twilight.claims.api.ClaimChangeType;
import com.twilight.claims.api.network.NetworkRegion;
import com.twilight.claims.api.network.RegionState;
import com.twilight.claims.config.ClaimRules;
import javax.sql.DataSource;
import java.io.IOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.*;
import java.util.*;
import java.util.concurrent.ThreadLocalRandom;

public final class ClaimStore {
    public record Change(UUID operation, String kind, UUID actor, long expectedRevision,
                         NetworkRegion desired, boolean enforcePoints) {}
    public record Job(UUID operation, String kind, UUID actor, NetworkRegion before, NetworkRegion after,
                      String status, long generation, String detail, boolean enforcePoints) {}
    public record Page(List<NetworkRegion> regions, long total, long version) {
        public Page { regions = List.copyOf(regions); }
    }
    public record Usage(long used, long version) {}
    public record QueueStats(long pending, long running, long overdueMillis, long expiredLeases) {}
    public record Node(String server, UUID dataset, UUID boot, long generation) {}
    record Hosted(NetworkRegion region, String defaults) {}
    record Observed(NetworkRegion region, String defaults) {}

    public static final class StoreException extends RuntimeException {
        private final String code;
        StoreException(String code) { super(code); this.code = code; }
        StoreException(String code, Throwable cause) { super(code, cause); this.code = code; }
        public String code() { return code; }
    }

    static final String CONFIG_CONFLICT = "CONFIG_CONFLICT";
    private static final int SCHEMA_VERSION = 5;
    private static final String NOW = "CURRENT_TIMESTAMP(3)";
    private static final String EXPIRY = "TIMESTAMPADD(SECOND,?," + NOW + ")";
    private final Gson json = new Gson();
    private final DataSource source;
    private final int timeout;
    private final ClaimRules rules;

    public ClaimStore(DataSource source, int queryTimeoutSeconds) {
        this(source, queryTimeoutSeconds, null);
    }

    ClaimStore(DataSource source, int queryTimeoutSeconds, ClaimRules rules) {
        this.source = Objects.requireNonNull(source);
        if (queryTimeoutSeconds < 1) throw new IllegalArgumentException("Invalid query timeout");
        timeout = queryTimeoutSeconds;
        this.rules = rules;
    }

    public void initialize() {
        try (Connection c = source.getConnection()) {
            String lock = "twclaims-schema-" + digest(scalar(c, "SELECT DATABASE()")).substring(0, 32);
            if (!"1".equals(scalar(c, "SELECT GET_LOCK(?,?)", lock, timeout))) throw error("SCHEMA_BUSY");
            try {
                boolean marker = "1".equals(scalar(c, "SELECT COUNT(*) FROM information_schema.tables WHERE table_schema=DATABASE() AND table_name='twclaims_schema'"));
                String version = marker ? scalar(c, "SELECT version FROM twclaims_schema WHERE id=1") : null;
                int previous = version == null ? 0 : Integer.parseInt(version);
                if (previous < 0 || previous > SCHEMA_VERSION) throw error("SCHEMA_VERSION");
                for (int step = previous + 1; step <= SCHEMA_VERSION; step++) {
                    applySchema(c, step);
                    if (step == 1) update(c, "INSERT INTO twclaims_schema(id,version) VALUES(1,?)", step);
                    else update(c, "UPDATE twclaims_schema SET version=? WHERE id=1 AND version=?", step, step - 1);
                }
            } finally {
                scalar(c, "SELECT RELEASE_LOCK(?)", lock);
            }
        } catch (SQLException e) {
            throw new StoreException("DATABASE_UNAVAILABLE", e);
        }
    }

    private void applySchema(Connection c, int version) throws SQLException {
        String path = "/db/network-v" + version + ".sql";
        try (var input = getClass().getResourceAsStream(path)) {
            if (input == null) throw error("SCHEMA_RESOURCE_MISSING");
            String ddl = new String(input.readAllBytes(), StandardCharsets.UTF_8);
            for (String statement : ddl.split(";")) if (!statement.isBlank()) update(c, statement);
        } catch (IOException e) {
            throw new StoreException("SCHEMA_UNAVAILABLE", e);
        }
    }

    public Node bind(String server, UUID dataset, UUID boot, int leaseSeconds) {
        if (server.isBlank() || server.length() > 128 || leaseSeconds < 1) throw error("INVALID_NODE");
        Objects.requireNonNull(dataset);
        Objects.requireNonNull(boot);
        return write(c -> {
            update(c, "INSERT INTO twclaims_nodes(server_id,dataset,boot,generation,lease_until) VALUES(?,?,?,0," + NOW + ") ON DUPLICATE KEY UPDATE server_id=server_id", server, dataset, boot);
            try (var p = query(c, "SELECT dataset,boot,generation,lease_until>" + NOW + ",enrolled FROM twclaims_nodes WHERE server_id=? FOR UPDATE", server); var r = p.executeQuery()) {
                if (!r.next()) throw error("NODE_DATASET_CONFLICT");
                if (!dataset.toString().equals(r.getString(1))) throw error("NODE_DATASET_CONFLICT");
                boolean sameBoot = boot.toString().equals(r.getString(2));
                boolean live = r.getBoolean(4);
                if (live && !sameBoot) throw error("NODE_ALREADY_RUNNING");
                long generation = live && sameBoot ? r.getLong(3) : Math.addExact(r.getLong(3), 1);
                if (!live && !r.getBoolean(5))
                    update(c, "UPDATE twclaims_nodes SET import_boot=NULL, inventory_complete=0 WHERE server_id=?", server);
                update(c, "UPDATE twclaims_nodes SET boot=?,generation=?,lease_until=" + EXPIRY + " WHERE server_id=?", boot, generation, leaseSeconds, server);
                return new Node(server, dataset, boot, generation);
            }
        });
    }

    public boolean heartbeat(Node node, int leaseSeconds) {
        return write(c -> update(c, "UPDATE twclaims_nodes SET lease_until=" + EXPIRY + " WHERE server_id=? AND dataset=? AND boot=? AND generation=? AND lease_until>" + NOW,
                leaseSeconds, node.server(), node.dataset(), node.boot(), node.generation()) == 1);
    }

    public void unbind(Node node) {
        write(c -> update(c, "UPDATE twclaims_nodes SET lease_until=" + NOW + " WHERE server_id=? AND boot=? AND generation=?", node.server(), node.boot(), node.generation()));
    }

    private void requireNode(Connection c, Node node) throws SQLException {
        String enrolled = scalar(c, "SELECT enrolled FROM twclaims_nodes WHERE server_id=? AND dataset=? AND boot=? AND generation=? AND lease_until>" + NOW + " LOCK IN SHARE MODE",
                node.server(), node.dataset(), node.boot(), node.generation());
        if (enrolled == null) throw error("NODE_LEASE_LOST");
        if (!"1".equals(enrolled)) throw error("NODE_NOT_ENROLLED");
    }

    public boolean isEnrolled(String server) {
        return read(c -> "1".equals(scalar(c, "SELECT enrolled FROM twclaims_nodes WHERE server_id=?", server)));
    }

    public QueueStats queueStats(String server) {
        String sql = "SELECT p.total,r.total,p.overdue,r.expired FROM " +
                "(SELECT COUNT(*) total,COALESCE(GREATEST(0,TIMESTAMPDIFF(MICROSECOND,MIN(ready_at)," + NOW + ") DIV 1000),0) overdue FROM twclaims_jobs WHERE target_server=? AND status='PENDING') p CROSS JOIN " +
                "(SELECT COUNT(*) total,COUNT(CASE WHEN lease_until<=" + NOW + " THEN 1 END) expired FROM twclaims_jobs WHERE target_server=? AND status='RUNNING') r";
        return read(c -> {
            try (var p = query(c, sql, server, server); var r = p.executeQuery()) {
                r.next();
                return new QueueStats(r.getLong(1), r.getLong(2), r.getLong(3), r.getLong(4));
            }
        });
    }

    private boolean lockEnrollment(Connection c, Node node) throws SQLException {
        String enrolled = scalar(c, "SELECT enrolled FROM twclaims_nodes WHERE server_id=? AND dataset=? AND boot=? AND generation=? AND lease_until>" + NOW + " FOR UPDATE",
                node.server(), node.dataset(), node.boot(), node.generation());
        if (enrolled == null) throw error("NODE_LEASE_LOST");
        return "1".equals(enrolled);
    }

    private void requirePendingEnrollment(Connection c, Node node) throws SQLException {
        if (lockEnrollment(c, node)) throw error("NODE_ALREADY_ENROLLED");
    }

    public void beginImport(Node node) {
        write(c -> {
            requirePendingEnrollment(c, node);
            update(c, "DELETE FROM twclaims_inventory WHERE server_id=?", node.server());
            update(c, "DELETE FROM twclaims_worlds WHERE server_id=?", node.server());
            return update(c, "UPDATE twclaims_nodes SET inventory_complete=0,import_boot=? WHERE server_id=?", node.boot(), node.server());
        });
    }

    public void stageWorlds(Node node, Map<UUID,String> worlds) {
        write(c -> {
            requirePendingEnrollment(c, node);
            requireImport(c, node);
            for (var entry : worlds.entrySet()) {
                String name = entry.getValue();
                if (name == null || name.isBlank() || name.length() > 255) throw error("INVALID_WORLD");
                String existing = worldName(c, node.server(), entry.getKey());
                if (existing != null && !existing.equals(name)) throw error("WORLD_CONFLICT");
                if (existing == null) update(c, "INSERT INTO twclaims_worlds(server_id,world_id,world_name) VALUES(?,?,?)", node.server(), entry.getKey(), name);
            }
            return null;
        });
    }

    private String worldName(Connection c, String server, UUID world) throws SQLException {
        return scalar(c, "SELECT world_name FROM twclaims_worlds WHERE server_id=? AND world_id=?", server, world);
    }

    public Map<UUID,String> worlds(String server) {
        return read(c -> {
            Map<UUID,String> result = new HashMap<>();
            try (var p = query(c, "SELECT world_id,world_name FROM twclaims_worlds WHERE server_id=?", server); var r = p.executeQuery()) {
                while (r.next()) result.put(UUID.fromString(r.getString(1)), r.getString(2));
            }
            return Map.copyOf(result);
        });
    }

    private void requireImport(Connection c, Node node) throws SQLException {
        if (!node.boot().toString().equals(scalar(c, "SELECT import_boot FROM twclaims_nodes WHERE server_id=? AND inventory_complete=0", node.server()))) throw error("IMPORT_NOT_STARTED");
    }

    public void stageImports(Node node, List<NetworkRegion> regions, boolean complete) {
        write(c -> {
            requirePendingEnrollment(c, node);
            requireImport(c, node);
            for (NetworkRegion region : regions) {
                if (!region.server().equals(node.server()) || region.wgId().isBlank() || region.state() == null) throw error("IMPORT_CONFLICT");
                if (!region.worldName().equals(worldName(c, node.server(), region.world()))) throw error("UNKNOWN_WORLD");
                String prior = scalar(c, "SELECT snapshot FROM twclaims_inventory WHERE claim_id=?", region.id());
                if (prior != null) {
                    if (!decode(prior).equals(region)) throw error("IMPORT_CONFLICT");
                    continue;
                }
                update(c, "INSERT INTO twclaims_inventory(claim_id,server_id,world_id,wg_id,owner_id,preferred,snapshot) VALUES(?,?,?,?,?,?,?)",
                        region.id(), region.server(), region.world(), region.wgId(), region.owner(), region.number(), encode(region));
            }
            if (complete) {
                if (scalar(c, "SELECT 1 FROM twclaims_worlds WHERE server_id=? LIMIT 1", node.server()) == null) throw error("EMPTY_WORLD_MANIFEST");
                update(c, "UPDATE twclaims_nodes SET inventory_complete=1 WHERE server_id=?", node.server());
            }
            return null;
        });
    }

    public long enroll(Node node) {
        return write(c -> {
            if (lockEnrollment(c, node)) return 0L;
            String importBoot = scalar(c, "SELECT import_boot FROM twclaims_nodes WHERE server_id=? AND inventory_complete=1", node.server());
            if (!node.boot().toString().equals(importBoot)) throw error("INVENTORY_INCOMPLETE");
            long count = Long.parseLong(scalar(c, "SELECT COUNT(*) FROM twclaims_inventory WHERE server_id=?", node.server()));
            while (true) {
                List<UUID> owners = new ArrayList<>();
                try (var p = query(c, "SELECT DISTINCT owner_id FROM twclaims_inventory WHERE server_id=? ORDER BY owner_id LIMIT 128",
                        node.server()); var r = p.executeQuery()) {
                    while (r.next()) owners.add(UUID.fromString(r.getString(1)));
                }
                for (UUID owner : owners) {
                    lockOwners(c, Set.of(owner));
                    importOwnerClaims(c, node.server(), owner, true);
                    importOwnerClaims(c, node.server(), owner, false);
                    bump(c, Set.of(owner));
                }
                if (owners.size() < 128) break;
            }
            update(c, "UPDATE twclaims_nodes SET enrolled=1 WHERE server_id=?", node.server());
            return count;
        });
    }

    private void importOwnerClaims(Connection c, String server, UUID owner, boolean keepPreferred) throws SQLException {
        String page = "SELECT snapshot FROM twclaims_inventory WHERE server_id=? AND owner_id=? " +
                "AND (world_id>? OR (world_id=? AND wg_id>?)) " + (keepPreferred ? "AND preferred>0 " : "") +
                "ORDER BY world_id,wg_id LIMIT 128";
        String lastWorld = "", lastRegion = "";
        long next = 1;
        while (true) {
            List<NetworkRegion> batch = new ArrayList<>();
            try (var p = query(c, page, server, owner, lastWorld, lastWorld, lastRegion); var r = p.executeQuery()) {
                while (r.next()) batch.add(decode(r.getString(1)));
            }
            for (NetworkRegion row : batch) {
                lastWorld = row.world().toString();
                lastRegion = row.wgId();
                long number;
                if (keepPreferred) {
                    number = row.number();
                    if (hasSlot(c, owner, number)) continue;
                } else {
                    number = nextNumber(c, owner, next);
                    next = number == Long.MAX_VALUE ? number : number + 1;
                }
                NetworkRegion region = region(row, owner, number, 1, row.wgId(), row.state(), "ACTIVE");
                insertClaim(c, region, null);
                insertSlot(c, region, region.state().bounds().area());
                update(c, "DELETE FROM twclaims_inventory WHERE claim_id=? AND server_id=?", row.id(), server);
            }
            if (batch.size() < 128) break;
        }
    }

    public Optional<NetworkRegion> find(UUID id) { return read(c -> Optional.ofNullable(getClaim(c, id, false))); }
    public Optional<NetworkRegion> find(String server, UUID world, String wgId) {
        return read(c -> Optional.ofNullable(decode(scalar(c, "SELECT snapshot FROM twclaims_claims WHERE server_id=? AND world_id=? AND wg_id=?", server, world, wgId))));
    }

    public List<NetworkRegion> hosted(String server, UUID world, UUID after, int limit) {
        return hostedPage(server, world, after, limit).stream().map(Hosted::region).toList();
    }

    List<Hosted> hostedPage(String server, UUID world, UUID after, int limit) {
        if (limit < 1 || limit > 1000) throw error("INVALID_PAGE");
        return read(c -> {
            List<Hosted> result = new ArrayList<>();
            try (var p = query(c, "SELECT snapshot,flag_defaults FROM twclaims_claims WHERE server_id=? AND world_id=? AND claim_id>? ORDER BY claim_id LIMIT ?", server, world, after == null ? "" : after.toString(), limit); var r = p.executeQuery()) {
                while (r.next()) result.add(new Hosted(decode(r.getString(1)), r.getString(2)));
            }
            return List.copyOf(result);
        });
    }

    List<NetworkRegion> applyRules(Node node, List<Hosted> verified, Map<UUID, Observed> observed) {
        if (rules == null) return List.of();
        Map<Hosted, ClaimRules.Applied> changes = new LinkedHashMap<>();
        Set<UUID> owners = new TreeSet<>(Comparator.comparing(UUID::toString));
        for (Hosted hosted : verified) {
            NetworkRegion row = hosted.region();
            if (!node.server().equals(row.server()) || !"ACTIVE".equals(row.status())) continue;
            Observed live = observed.get(row.id());
            if (live == null) continue;
            String previous = hosted.defaults() == null ? live.defaults() : hosted.defaults();
            var applied = rules.existing(live.region().state(), previous, row.state());
            if (applied.state().equals(row.state()) && applied.defaults().equals(hosted.defaults())) continue;
            changes.put(hosted, applied);
            owners.add(row.owner());
        }
        if (changes.isEmpty()) return List.of();
        return write(c -> {
            requireNode(c, node);
            lockOwners(c, owners);
            List<NetworkRegion> changed = new ArrayList<>();
            Set<UUID> changedOwners = new HashSet<>();
            for (var entry : changes.entrySet()) {
                Hosted hosted = entry.getKey();
                NetworkRegion row = hosted.region();
                if (!row.equals(getClaim(c, row.id(), true))) continue;
                var applied = entry.getValue();
                if (!applied.defaults().equals(hosted.defaults())) saveDefaults(c, row.id(), applied.defaults());
                if (applied.state().equals(row.state())) continue;
                NetworkRegion updated = region(row, row.owner(), row.number(), Math.addExact(row.revision(), 1),
                        row.wgId(), applied.state(), "ACTIVE");
                saveClaim(c, updated, null);
                changed.add(updated);
                changedOwners.add(updated.owner());
            }
            bump(c, changedOwners);
            return List.copyOf(changed);
        });
    }

    private void saveDefaults(Connection c, UUID claim, String defaults) throws SQLException {
        update(c, "UPDATE twclaims_claims SET flag_defaults=? WHERE claim_id=?", defaults, claim);
    }

    public Page list(UUID owner, int offset, int limit) {
        if (offset < 0 || limit < 1 || limit > 100) throw error("INVALID_PAGE");
        return consistentRead(c -> {
            long version = version(c, owner);
            long total = Long.parseLong(scalar(c, "SELECT COUNT(*) FROM twclaims_slots WHERE owner_id=?", owner));
            List<NetworkRegion> result = new ArrayList<>();
            try (var p = query(c, "SELECT c.snapshot,s.display_number FROM twclaims_slots s JOIN twclaims_claims c ON c.claim_id=s.claim_id WHERE s.owner_id=? ORDER BY s.display_number LIMIT ? OFFSET ?", owner, limit, offset); var r = p.executeQuery()) {
                while (r.next()) {
                    NetworkRegion item = decode(r.getString(1));
                    result.add(region(item, owner, r.getLong(2), item.revision(), item.wgId(), item.state(), item.status()));
                }
            }
            return new Page(result, total, version);
        });
    }

    public Usage usage(UUID owner) {
        return consistentRead(c -> new Usage(used(c, owner).min(BigDecimal.valueOf(Long.MAX_VALUE)).longValueExact(), version(c, owner)));
    }

    public Map<UUID,Usage> usages(Collection<UUID> owners) {
        if (owners.size() > 256) throw error("INVALID_PAGE");
        if (owners.isEmpty()) return Map.of();
        var ids = Set.copyOf(owners);
        String placeholders = String.join(",", Collections.nCopies(ids.size(), "?"));
        return read(c -> {
            Map<UUID,Usage> result = new HashMap<>();
            ids.forEach(id -> result.put(id, new Usage(0, 0)));
            String sql = "SELECT o.owner_id,o.version,COALESCE(SUM(s.held_area),0) FROM twclaims_owners o LEFT JOIN twclaims_slots s ON s.owner_id=o.owner_id WHERE o.owner_id IN (" + placeholders + ") GROUP BY o.owner_id,o.version";
            try (var p = query(c, sql, ids.toArray()); var r = p.executeQuery()) {
                while (r.next()) result.put(UUID.fromString(r.getString(1)), new Usage(r.getBigDecimal(3).min(BigDecimal.valueOf(Long.MAX_VALUE)).longValueExact(), r.getLong(2)));
            }
            return Map.copyOf(result);
        });
    }

    public Optional<Job> operation(UUID id) { return read(c -> Optional.ofNullable(getJob(c, id, false))); }

    public Job submit(Node origin, Change change, long totalPoints) {
        Objects.requireNonNull(change.operation());
        NetworkRegion desired = Objects.requireNonNull(change.desired());
        ClaimChangeType kind = ClaimChangeType.valueOf(change.kind());
        String fingerprint = digest(canonical(json.toJsonTree(change), "").toString());
        return write(c -> {
            requireNode(c, origin);
            update(c, "INSERT INTO twclaims_jobs(operation_id,fingerprint,target_server,claim_id,kind,actor,enforce_points,status,ready_at) VALUES(?,?,?,?,?,?,?,'NEW'," + NOW + ") ON DUPLICATE KEY UPDATE operation_id=operation_id",
                    change.operation(), fingerprint, desired.server(), desired.id(), kind.name(), change.actor(), change.enforcePoints());
            try (var p = query(c, "SELECT fingerprint,status FROM twclaims_jobs WHERE operation_id=? FOR UPDATE", change.operation()); var r = p.executeQuery()) {
                if (!r.next() || !fingerprint.equals(r.getString(1))) throw error("PAYLOAD_CONFLICT");
                if (!"NEW".equals(r.getString(2))) return getJob(c, change.operation(), false);
            }
            Savepoint receipt = c.setSavepoint();
            try {
                return reserve(c, change, desired, kind, totalPoints, origin.server().equals(desired.server()));
            } catch (StoreException declined) {
                if (!Set.of("UNKNOWN_NODE", "UNKNOWN_WORLD", "INSTANCE_CONFLICT", "NOT_FOUND", "STALE_REVISION",
                        "INVALID_OWNER", "INVALID_STATE", "INVALID_INPUT", "NOT_ENOUGH_POINTS").contains(declined.code())) throw declined;
                c.rollback(receipt);
                update(c, "UPDATE twclaims_jobs SET status='REJECTED',detail=? WHERE operation_id=?", declined.code(), change.operation());
                return getJob(c, change.operation(), false);
            }
        });
    }

    private Job reserve(Connection c, Change change, NetworkRegion desired, ClaimChangeType kind, long totalPoints, boolean local) throws SQLException {
        if (!"1".equals(scalar(c, "SELECT enrolled FROM twclaims_nodes WHERE server_id=?", desired.server()))) throw error("UNKNOWN_NODE");
        NetworkRegion hint = getClaim(c, desired.id(), false);
        Set<UUID> owners = owners(hint, desired);
        lockOwners(c, owners);
        NetworkRegion before = getClaim(c, desired.id(), true);
        if (!owners.containsAll(owners(before, desired))) throw error("STALE_REVISION");
        if (kind == ClaimChangeType.CREATE) {
            if (before != null || change.expectedRevision() != 0 || desired.state() == null || !desired.wgId().isEmpty()) throw error("INSTANCE_CONFLICT");
            if (!desired.worldName().equals(worldName(c, desired.server(), desired.world()))) throw error("UNKNOWN_WORLD");
        } else {
            if (before == null || "DELETED".equals(before.status())) throw error("NOT_FOUND");
            if (!"ACTIVE".equals(before.status())) throw error("CLAIM_BUSY");
            if (before.revision() != change.expectedRevision()) throw error("STALE_REVISION");
            validateUpdate(kind, before, desired);
        }
        UUID originalOwner = before == null ? desired.owner() : before.owner();
        if (change.actor() != null && !change.actor().equals(originalOwner)) throw error("INVALID_OWNER");
        boolean transferring = before != null && !before.owner().equals(desired.owner());
        NetworkRegion after = null;
        if (kind != ClaimChangeType.DELETE) {
            RegionState state = desired.state();
            if (local && rules != null) {
                if (rules.conflicts(kind, before == null ? null : before.state(), state)) throw error("INVALID_INPUT");
                state = rules.forOperation(kind, state);
            }
            long oldCharge = before == null || transferring ? 0 : before.state().bounds().area();
            long area = state.bounds().area();
            long increase = Math.max(0, area - oldCharge);
            if (change.enforcePoints() && increase > 0) {
                if (totalPoints < 0) throw error("POINTS_UNAVAILABLE");
                if (used(c, desired.owner()).add(BigDecimal.valueOf(increase)).compareTo(BigDecimal.valueOf(totalPoints)) > 0) throw error("NOT_ENOUGH_POINTS");
            }
            long number;
            if (before == null) number = nextNumber(c, desired.owner());
            else if (transferring && hasSlot(c, desired.owner(), before.number())) number = nextNumber(c, desired.owner());
            else number = before.number();
            String wgId = before == null ? newWgId(number) : before.wgId();
            long revision = before == null ? 1 : Math.addExact(before.revision(), 1);
            if (transferring && state.members().contains(desired.owner())) {
                Set<UUID> members = new HashSet<>(state.members());
                members.remove(desired.owner());
                state = state.withMembers(members);
            }
            after = region(desired, desired.owner(), number, revision, wgId, state, "ACTIVE");
            if (before == null || transferring) insertSlot(c, after, area);
            else update(c, "UPDATE twclaims_slots SET held_area=? WHERE claim_id=? AND owner_id=?", Math.max(oldCharge, area), before.id(), before.owner());
        }
        NetworkRegion shown = before == null ? after : before;
        String status = before == null ? "CREATE_PENDING" : after == null ? "DELETE_PENDING" : "CHANGE_PENDING";
        NetworkRegion pending = region(shown, shown.owner(), shown.number(), shown.revision(), shown.wgId(), shown.state(), status);
        if (before == null) {
            try {
                insertClaim(c, pending, change.operation());
            } catch (SQLException collision) {
                if (collision.getErrorCode() != 1062) throw collision;
                if (getClaim(c, desired.id(), true) != null) throw error("INSTANCE_CONFLICT");
                throw new SQLTransactionRollbackException("Physical address collision", "40001", collision);
            }
        }
        else saveClaim(c, pending, change.operation());
        update(c, "UPDATE twclaims_jobs SET before_json=?,after_json=?,status='PENDING' WHERE operation_id=?", encode(before), encode(after), change.operation());
        bump(c, owners);
        return getJob(c, change.operation(), false);
    }

    private static void validateUpdate(ClaimChangeType kind, NetworkRegion before, NetworkRegion desired) {
        if (!before.server().equals(desired.server()) || !before.world().equals(desired.world()) || !before.worldName().equals(desired.worldName()) || !before.wgId().equals(desired.wgId())) throw error("INSTANCE_CONFLICT");
        if (kind != ClaimChangeType.TRANSFER_OWNER && !before.owner().equals(desired.owner())) throw error("INVALID_OWNER");
        if (kind == ClaimChangeType.DELETE) return;
        RegionState old = before.state();
        RegionState next = desired.state();
        if (next == null) throw error("INVALID_STATE");
        RegionState allowed = switch (kind) {
            case RESIZE -> old.withBounds(next.bounds());
            case SET_PARENT -> old.withParent(next.parent());
            case SET_PRIORITY -> old.withPriority(next.priority());
            case SET_BOUNDARY_STYLE, RESET_BOUNDARY_STYLE -> {
                if ((kind == ClaimChangeType.RESET_BOUNDARY_STYLE) != next.style().isEmpty()) throw error("INVALID_STATE");
                yield old.withStyle(next.style());
            }
            case ADD_MEMBER, REMOVE_MEMBER -> {
                boolean add = kind == ClaimChangeType.ADD_MEMBER;
                Set<UUID> larger = add ? next.members() : old.members();
                Set<UUID> smaller = add ? old.members() : next.members();
                if (!larger.containsAll(smaller) || larger.size() - smaller.size() > 1) throw error("INVALID_STATE");
                yield old.withMembers(next.members());
            }
            case CLEAR_MEMBERS -> {
                if (!next.members().isEmpty() || !next.memberNames().isEmpty() || !next.memberGroups().isEmpty()) throw error("INVALID_STATE");
                yield new RegionState(old.bounds(), Set.of(), old.flags(), old.priority(), old.parent(), old.style(), Set.of(), Set.of());
            }
            case SET_FLAG, CLEAR_FLAGS -> {
                if (kind == ClaimChangeType.CLEAR_FLAGS && !next.flags().isEmpty()) throw error("INVALID_STATE");
                if (kind == ClaimChangeType.SET_FLAG) {
                    Set<String> keys = new HashSet<>(old.flags().keySet());
                    keys.addAll(next.flags().keySet());
                    long changes = keys.stream().filter(k -> !Objects.equals(old.flags().get(k), next.flags().get(k))).limit(2).count();
                    if (changes > 1) throw error("INVALID_STATE");
                }
                yield old.withFlags(next.flags());
            }
            case TRANSFER_OWNER -> {
                Set<UUID> permitted = new HashSet<>(old.members());
                permitted.remove(desired.owner());
                if (!next.members().equals(old.members()) && !next.members().equals(permitted)) throw error("INVALID_STATE");
                yield old.withMembers(next.members());
            }
            default -> throw error("INVALID_STATE");
        };
        if (!allowed.equals(next)) throw error("INVALID_STATE");
    }

    public List<Job> take(Node node, int limit, int leaseSeconds) {
        if (limit < 1 || limit > 256 || leaseSeconds < 1) throw error("INVALID_LEASE");
        return write(c -> {
            requireNode(c, node);
            List<UUID> candidates = new ArrayList<>(limit);
            collectDue(c, node.server(), "RUNNING", "lease_until", limit, candidates);
            if (candidates.size() < limit) collectDue(c, node.server(), "PENDING", "ready_at", limit - candidates.size(), candidates);
            List<Job> leased = new ArrayList<>(candidates.size());
            for (UUID id : candidates) {
                int claims = update(c, "UPDATE twclaims_jobs SET status='RUNNING',boot=?,lease_until=" + EXPIRY + ",generation=generation+1 WHERE operation_id=? AND ((status='PENDING' AND ready_at<=" + NOW + ") OR (status='RUNNING' AND lease_until<=" + NOW + "))",
                        node.boot(), leaseSeconds, id);
                if (claims == 1) leased.add(normalizeFirstLease(c, getJob(c, id, false)));
            }
            return List.copyOf(leased);
        });
    }

    private Job normalizeFirstLease(Connection c, Job job) throws SQLException {
        NetworkRegion after = job.after();
        if (rules == null || job.generation() != 1 || after == null) return job;
        RegionState before = job.before() == null ? null : job.before().state();
        String detail = job.detail();
        if (rules.conflicts(ClaimChangeType.valueOf(job.kind()), before, after.state())) {
            detail = CONFIG_CONFLICT;
            update(c, "UPDATE twclaims_jobs SET detail=? WHERE operation_id=?", detail, job.operation());
        } else {
            RegionState state = rules.forOperation(ClaimChangeType.valueOf(job.kind()), after.state());
            if (state == after.state()) return job;
            after = after.withState(state);
            update(c, "UPDATE twclaims_jobs SET after_json=? WHERE operation_id=?", encode(after), job.operation());
        }
        return new Job(job.operation(), job.kind(), job.actor(), job.before(), after, job.status(),
                job.generation(), detail, job.enforcePoints());
    }

    private void collectDue(Connection c, String server, String status, String column, int limit, List<UUID> candidates) throws SQLException {
        String sql = "SELECT operation_id FROM twclaims_jobs WHERE target_server=? AND status=? AND " + column + "<=" + NOW + " ORDER BY " + column + ",operation_id LIMIT ?";
        try (var p = query(c, sql, server, status, limit); var r = p.executeQuery()) {
            while (r.next()) candidates.add(UUID.fromString(r.getString(1)));
        }
    }

    public boolean renew(Node node, Job job, int leaseSeconds) {
        return write(c -> {
            requireNode(c, node);
            return update(c, "UPDATE twclaims_jobs SET lease_until=" + EXPIRY + " WHERE target_server=? AND operation_id=? AND boot=? AND generation=? AND status='RUNNING' AND lease_until>" + NOW,
                    leaseSeconds, node.server(), job.operation(), node.boot(), job.generation()) == 1;
        });
    }

    public void defer(Node node, Job job, String detail, int retrySeconds) {
        write(c -> {
            requireNode(c, node);
            String reason = CONFIG_CONFLICT.equals(job.detail()) ? CONFIG_CONFLICT : detail(detail);
            if (update(c, "UPDATE twclaims_jobs SET status='PENDING',detail=?,boot=NULL,lease_until=NULL,ready_at=" + EXPIRY + " WHERE target_server=? AND operation_id=? AND boot=? AND generation=? AND status='RUNNING' AND lease_until>" + NOW,
                    reason, Math.max(1, retrySeconds), node.server(), job.operation(), node.boot(), job.generation()) != 1) throw error("JOB_LEASE_LOST");
            return null;
        });
    }

    public Job finish(Node node, Job job, boolean applied, String detail) {
        return finish(node, job, applied, detail, null);
    }

    Job finish(Node node, Job job, boolean applied, String detail, Map<String, String> confirmedFlags) {
        return write(c -> {
            requireNode(c, node);
            Job stored = getJob(c, job.operation(), true);
            if (stored == null) throw error("NOT_FOUND");
            if (stored.status().equals("APPLIED") || stored.status().equals("REJECTED")) return stored;
            String leased = scalar(c, "SELECT 1 FROM twclaims_jobs WHERE operation_id=? AND target_server=? AND generation=? AND boot=? AND lease_until>" + NOW + " AND status='RUNNING'",
                    job.operation(), node.server(), job.generation(), node.boot());
            if (leased == null) throw error("JOB_LEASE_LOST");
            NetworkRegion before = stored.before();
            NetworkRegion after = stored.after();
            NetworkRegion ref = before == null ? after : before;
            Set<UUID> owners = owners(before, after);
            lockOwners(c, owners);
            if (!job.operation().toString().equals(scalar(c, "SELECT operation_id FROM twclaims_claims WHERE claim_id=? FOR UPDATE", ref.id()))) throw error("INSTANCE_CONFLICT");
            if (applied) {
                if (before != null && (after == null || !before.owner().equals(after.owner()))) removeSlot(c, before);
                if (after == null) saveClaim(c, tombstone(before), null);
                else {
                    if (confirmedFlags != null && !confirmedFlags.equals(after.state().flags())) {
                        after = after.withState(after.state().withFlags(confirmedFlags));
                        update(c, "UPDATE twclaims_jobs SET after_json=? WHERE operation_id=?", encode(after), stored.operation());
                    }
                    update(c, "UPDATE twclaims_slots SET held_area=? WHERE owner_id=? AND claim_id=?", after.state().bounds().area(), after.owner(), after.id());
                    saveClaim(c, after, null);
                    if (rules != null && (before == null || "CLEAR_FLAGS".equals(stored.kind())) && rules.hasDefaults(stored.after().state()))
                        saveDefaults(c, after.id(), rules.profile());
                }
            } else {
                if (after != null && (before == null || !before.owner().equals(after.owner()))) removeSlot(c, after);
                if (before == null) saveClaim(c, tombstone(after), null);
                else {
                    update(c, "UPDATE twclaims_slots SET held_area=? WHERE owner_id=? AND claim_id=?", before.state().bounds().area(), before.owner(), before.id());
                    saveClaim(c, before, null);
                }
            }
            bump(c, owners);
            update(c, "UPDATE twclaims_jobs SET status=?,detail=?,boot=NULL,lease_until=NULL WHERE operation_id=?", applied ? "APPLIED" : "REJECTED", detail(detail), job.operation());
            return getJob(c, job.operation(), false);
        });
    }

    private static String detail(String value) { return value == null ? "" : value.substring(0, Math.min(512, value.length())); }

    private NetworkRegion getClaim(Connection c, UUID id, boolean lock) throws SQLException {
        return decode(scalar(c, "SELECT snapshot FROM twclaims_claims WHERE claim_id=?" + (lock ? " FOR UPDATE" : ""), id));
    }

    private Job getJob(Connection c, UUID id, boolean lock) throws SQLException {
        try (var p = query(c, "SELECT kind,actor,before_json,after_json,status,generation,detail,enforce_points FROM twclaims_jobs WHERE operation_id=?" + (lock ? " FOR UPDATE" : ""), id); var r = p.executeQuery()) {
            if (!r.next()) return null;
            String actor = r.getString(2);
            return new Job(id, r.getString(1), actor == null ? null : UUID.fromString(actor), decode(r.getString(3)), decode(r.getString(4)),
                    r.getString(5), r.getLong(6), r.getString(7), r.getBoolean(8));
        }
    }

    private static NetworkRegion region(NetworkRegion identity, UUID owner, long number, long revision, String wgId, RegionState state, String status) {
        return new NetworkRegion(identity.id(), identity.server(), identity.world(), identity.worldName(), wgId, owner, number, revision, state, status);
    }

    private static NetworkRegion tombstone(NetworkRegion previous) {
        return region(previous, previous.owner(), previous.number(), Math.addExact(previous.revision(), 1), previous.wgId(), null, "DELETED");
    }

    private static Set<UUID> owners(NetworkRegion before, NetworkRegion after) {
        Set<UUID> result = new TreeSet<>(Comparator.comparing(UUID::toString));
        if (before != null) result.add(before.owner());
        if (after != null) result.add(after.owner());
        return result;
    }

    private void lockOwners(Connection c, Set<UUID> owners) throws SQLException {
        for (UUID id : owners) {
            update(c, "INSERT INTO twclaims_owners(owner_id) VALUES(?) ON DUPLICATE KEY UPDATE owner_id=owner_id", id);
            if (scalar(c, "SELECT owner_id FROM twclaims_owners WHERE owner_id=? FOR UPDATE", id) == null) throw error("OWNER_LOCK_FAILED");
        }
    }

    private void bump(Connection c, Set<UUID> owners) throws SQLException {
        for (UUID id : owners) update(c, "UPDATE twclaims_owners SET version=version+1 WHERE owner_id=?", id);
    }

    private long version(Connection c, UUID owner) throws SQLException {
        String value = scalar(c, "SELECT version FROM twclaims_owners WHERE owner_id=?", owner);
        return value == null ? 0 : Long.parseLong(value);
    }

    private BigDecimal used(Connection c, UUID owner) throws SQLException {
        return new BigDecimal(scalar(c, "SELECT COALESCE(SUM(held_area),0) FROM twclaims_slots WHERE owner_id=?", owner));
    }

    private boolean hasSlot(Connection c, UUID owner, long number) throws SQLException {
        return scalar(c, "SELECT 1 FROM twclaims_slots WHERE owner_id=? AND display_number=?", owner, number) != null;
    }

    private long nextNumber(Connection c, UUID owner) throws SQLException {
        return nextNumber(c, owner, 1);
    }

    private long nextNumber(Connection c, UUID owner, long start) throws SQLException {
        if (!hasSlot(c, owner, start)) return start;
        String sql = "SELECT s.display_number FROM twclaims_slots s WHERE s.owner_id=? AND s.display_number>=? AND NOT EXISTS " +
                "(SELECT 1 FROM twclaims_slots n WHERE n.owner_id=s.owner_id AND n.display_number=CAST(s.display_number AS DECIMAL(20))+1) ORDER BY s.display_number LIMIT 1";
        return Math.addExact(Long.parseLong(scalar(c, sql, owner, start)), 1);
    }

    private static String newWgId(long number) {
        return ThreadLocalRandom.current().nextLong(1_000_000_000_000_000L, 10_000_000_000_000_000L) + "_claim_" + number;
    }

    private void insertSlot(Connection c, NetworkRegion region, long area) throws SQLException {
        update(c, "INSERT INTO twclaims_slots(owner_id,display_number,claim_id,held_area) VALUES(?,?,?,?)", region.owner(), region.number(), region.id(), area);
    }

    private void removeSlot(Connection c, NetworkRegion region) throws SQLException {
        update(c, "DELETE FROM twclaims_slots WHERE owner_id=? AND claim_id=?", region.owner(), region.id());
    }

    private void insertClaim(Connection c, NetworkRegion region, UUID operation) throws SQLException {
        update(c, "INSERT INTO twclaims_claims(claim_id,server_id,world_id,wg_id,owner_id,display_number,revision,status,operation_id,snapshot) VALUES(?,?,?,?,?,?,?,?,?,?)",
                region.id(), region.server(), region.world(), region.wgId(), region.owner(), region.number(), region.revision(), region.status(), operation, encode(region));
    }

    private void saveClaim(Connection c, NetworkRegion region, UUID operation) throws SQLException {
        if (update(c, "UPDATE twclaims_claims SET owner_id=?,display_number=?,revision=?,status=?,operation_id=?,snapshot=? WHERE claim_id=?",
                region.owner(), region.number(), region.revision(), region.status(), operation, encode(region), region.id()) != 1) throw error("INSTANCE_CONFLICT");
    }

    private String encode(NetworkRegion value) { return value == null ? null : json.toJson(value); }
    private NetworkRegion decode(String value) { return value == null ? null : json.fromJson(value, NetworkRegion.class); }

    private static JsonElement canonical(JsonElement value, String key) {
        if (value.isJsonObject()) {
            var sorted = new JsonObject();
            value.getAsJsonObject().entrySet().stream().sorted(Map.Entry.comparingByKey())
                    .forEach(entry -> sorted.add(entry.getKey(), canonical(entry.getValue(), entry.getKey())));
            return sorted;
        }
        if (value.isJsonArray() && Set.of("members", "memberNames", "memberGroups").contains(key)) {
            var sorted = new JsonArray();
            value.getAsJsonArray().asList().stream().map(JsonElement::getAsString).sorted().forEach(sorted::add);
            return sorted;
        }
        return value;
    }

    private static String digest(String input) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(input.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private static StoreException error(String code) { return new StoreException(code); }
    private interface Work<T> { T run(Connection connection) throws SQLException; }

    private <T> T read(Work<T> work) {
        try (Connection c = source.getConnection()) { return work.run(c); }
        catch (SQLException e) { throw new StoreException("DATABASE_UNAVAILABLE", e); }
    }

    private <T> T consistentRead(Work<T> work) { return transaction(work, Connection.TRANSACTION_REPEATABLE_READ, true); }
    private <T> T write(Work<T> work) { return transaction(work, Connection.TRANSACTION_READ_COMMITTED, false); }

    private <T> T transaction(Work<T> work, int isolation, boolean readOnly) {
        for (int attempt = 0; ; attempt++) {
            try (Connection c = source.getConnection()) {
                c.setReadOnly(readOnly);
                c.setTransactionIsolation(isolation);
                c.setAutoCommit(false);
                T result;
                try {
                    result = work.run(c);
                } catch (SQLException | RuntimeException failure) {
                    try { c.rollback(); } catch (SQLException rollback) { failure.addSuppressed(rollback); }
                    throw failure;
                }
                try { c.commit(); }
                catch (SQLException commit) { throw new StoreException(readOnly ? "DATABASE_UNAVAILABLE" : "COMMIT_UNKNOWN", commit); }
                return result;
            } catch (SQLException e) {
                if (attempt < 2 && (e.getErrorCode() == 1213 || e.getErrorCode() == 1205 || "40001".equals(e.getSQLState()))) {
                    try { Thread.sleep(ThreadLocalRandom.current().nextLong(5, 30) * (1L + attempt)); }
                    catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); throw new StoreException("INTERRUPTED", interrupted); }
                    continue;
                }
                throw new StoreException(e.getErrorCode() == 1062 ? "INSTANCE_CONFLICT" : "DATABASE_UNAVAILABLE", e);
            }
        }
    }

    private PreparedStatement query(Connection c, String sql, Object... values) throws SQLException {
        PreparedStatement p = c.prepareStatement(sql);
        try {
            p.setQueryTimeout(timeout);
            for (int i = 0; i < values.length; i++) {
                Object value = values[i];
                p.setObject(i + 1, value instanceof UUID ? value.toString() : value);
            }
            return p;
        } catch (SQLException e) {
            p.close();
            throw e;
        }
    }

    private int update(Connection c, String sql, Object... values) throws SQLException {
        try (var p = query(c, sql, values)) { return p.executeUpdate(); }
    }

    private String scalar(Connection c, String sql, Object... values) throws SQLException {
        try (var p = query(c, sql, values); var r = p.executeQuery()) { return r.next() ? r.getString(1) : null; }
    }
}
