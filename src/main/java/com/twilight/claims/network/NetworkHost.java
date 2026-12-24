package com.twilight.claims.network;

import com.twilight.claims.api.ClaimChangeType;
import com.twilight.claims.api.ClaimKey;
import com.twilight.claims.api.ClaimOperationException;
import com.twilight.claims.api.network.NetworkRegion;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import org.bukkit.Bukkit;
import org.bukkit.World;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;

final class NetworkHost implements AutoCloseable {
    private record InventoryScope(Map<UUID,String> manifest, List<UUID> loaded, long generation) {}
    private static final class Pass {
        final UUID world;
        final String name;
        UUID cursor;
        boolean scanned, pending, failed, verified, checkingInventory;
        RegionProjector.Inventory inventory;
        long next;
        Pass(World world) { this.world=world.getUID(); name=world.getName(); }
    }
    private final NetworkClaimsService api;
    private final NetworkSettings config;
    private final Map<UUID,Pass> worlds = new ConcurrentHashMap<>();
    private final Set<UUID> readyWorlds = ConcurrentHashMap.newKeySet();
    private final ScheduledExecutorService control = Executors.newSingleThreadScheduledExecutor(r -> NetworkClaimsService.thread(r,"heartbeat"));
    private final ScheduledExecutorService budgetWorker = Executors.newSingleThreadScheduledExecutor(r -> NetworkClaimsService.thread(r,"budgets"));
    private final ExecutorService delivery = Executors.newSingleThreadExecutor(r -> NetworkClaimsService.thread(r,"delivery"));
    private final AtomicBoolean busy=new AtomicBoolean(), adminBusy=new AtomicBoolean();
    private final UUID boot=UUID.randomUUID();
    private volatile DatasetLock dataset;
    private volatile HikariDataSource pool;
    private volatile ClaimStore store;
    volatile BudgetRelay relay;
    private volatile ClaimStore.Node node;
    private volatile ClaimStore.Job working;
    private volatile boolean activated, identityOK;
    private volatile long heartbeat;
    private long nextConnect;
    private volatile long nextInspection;
    private long worldGeneration;
    private volatile String lastError="";
    private final Map<UUID,RegionProjector.Stage> unresolved = new LinkedHashMap<>();
    private final Timings reservations = new Timings();
    private final Timings writes = new Timings();
    private final Timings confirmations = new Timings();
    private volatile boolean morePages;

    NetworkHost(NetworkClaimsService api) { this.api=api; config=api.settings; }

    void loaded(World world) {
        worldGeneration++;
        if (!config.worlds().contains(world.getName())) return;
        worlds.put(world.getUID(),new Pass(world));
        readyWorlds.remove(world.getUID());
        api.projector.ready(world,false);
    }
    void unloaded(World world) {
        worldGeneration++;
        worlds.remove(world.getUID());
        readyWorlds.remove(world.getUID());
        api.catalog.keySet().removeIf(key -> key.worldId().equals(world.getUID()));
    }
    void start() {
        control.scheduleWithFixedDelay(this::pulse,0,config.pollMillis(),TimeUnit.MILLISECONDS);
        budgetWorker.scheduleWithFixedDelay(() -> {
            if (activated && live()) {
                try { refreshBudgets(store); } catch (Exception e) { if (!api.closed) problem(e); }
            }
        },0,1,TimeUnit.SECONDS);
    }
    private boolean live() {
        return !api.closed && node!=null && identityOK && System.nanoTime()-heartbeat < TimeUnit.SECONDS.toNanos(config.leaseSeconds())*2/3;
    }
    boolean ready() { return live() && activated; }
    ClaimStore available() {
        if (!live() || !activated) throw new IllegalStateException("NETWORK_NOT_READY");
        return store;
    }
    ClaimStore.Job reserve(ClaimStore.Change change, long total) {
        long start = System.nanoTime();
        try {
            return available().submit(node, change, total);
        } finally {
            reservations.record(start);
        }
    }
    private void connect() throws Exception {
        if (dataset==null) dataset=new DatasetLock(api.plugin.getDataFolder().toPath(),config.server());
        if (pool==null) {
            HikariConfig hc=new HikariConfig();
            hc.setJdbcUrl(config.url()); hc.setUsername(config.user()); hc.setPassword(config.password());
            hc.setDriverClassName(org.mariadb.jdbc.Driver.class.getName());
            hc.setPoolName("TwilightClaims-"+config.server()); hc.setMaximumPoolSize(config.poolSize());
            hc.setMinimumIdle(0); hc.setConnectionTimeout(config.acquireTimeout());
            hc.setValidationTimeout(Math.max(250,Math.min(1000,config.acquireTimeout())));
            hc.setInitializationFailTimeout(-1);
            pool=new HikariDataSource(hc);
        }
        ClaimStore candidate=new ClaimStore(pool,config.queryTimeout(),api.rules);
        candidate.initialize();
        ClaimStore.Node owner=candidate.bind(config.server(),dataset.dataset,boot,config.leaseSeconds());
        store=candidate;
        if (relay==null) relay=new BudgetRelay(api,pool);
        activated=false;
        node=owner; heartbeat=System.nanoTime(); identityOK=true;
    }
    private void pulse() {
        if (api.closed) return;
        try {
            long now=System.nanoTime();
            if (node==null || !identityOK) {
                if (now<nextConnect) return;
                nextConnect=now+TimeUnit.SECONDS.toNanos(3);
                connect();
            }
            if (now-heartbeat>=TimeUnit.SECONDS.toNanos(config.leaseSeconds())/3) {
                boolean owner=store.heartbeat(node,config.leaseSeconds());
                if (!owner) { identityOK=false; throw new IllegalStateException("NODE_LEASE_LOST"); }
                heartbeat=System.nanoTime();
                var current=working;
                if (current!=null) store.renew(node,current,config.leaseSeconds());
            }
            if (!activated && !adminBusy.get() && now>=nextInspection) {
                inspect(false).whenComplete((report, failure) -> {
                    if (failure!=null && !api.closed) problem(failure);
                });
            }
            if (activated) wake();
        } catch (Throwable failure) { problem(failure); }
    }

    void wake() {
        if (!live() || !activated || !busy.compareAndSet(false,true)) return;
        try {
            delivery.execute(() -> {
                try { cycle(); } catch (Throwable failure) { if (!api.closed) problem(failure); }
                finally {
                    busy.set(false);
                    if (morePages && live()) {
                        morePages=false;
                        wake();
                    }
                }
            });
        } catch (RejectedExecutionException ignored) { busy.set(false); }
    }
    private void cycle() {
        if (!live()) return;
        var data=store;
        finishNotifications(data);
        for (Pass p : worlds.values()) {
            if (System.nanoTime()>=p.next && live()) {
                if (!p.verified && !p.name.equals(data.worlds(config.server()).get(p.world))) {
                    p.next=System.nanoTime()+TimeUnit.SECONDS.toNanos(5);
                    problem(new IllegalStateException("World identity does not match manifest: "+p.name));
                    continue;
                }
                p.verified=true;
                if (p.checkingInventory) checkInventory(p,data);
                else refreshWorld(p,data);
            }
        }
        for (int count=0; count<config.batchSize() && live(); count++) {
            var jobs=data.take(node,1,config.leaseSeconds());
            if (jobs.isEmpty()) break;
            runJob(data,jobs.getFirst());
        }
    }
    private void refreshBudgets(ClaimStore data) {
        var ids=api.onlineBudgets();
        try {
            if (ids.isEmpty()) relay.respond(List.of(),node);
            for (int i=0;i<ids.size();i+=256) {
                var group=ids.subList(i,Math.min(i+256,ids.size()));
                api.updateUsage(data.usages(group));
                relay.respond(group,node);
            }
        } catch (java.sql.SQLException e) { throw new IllegalStateException("BUDGET_RELAY_UNAVAILABLE",e); }
    }
    private void reconcilePage(Pass p,List<NetworkRegion> rows,Map<UUID,ClaimStore.Observed> observations,boolean updated) {
        List<RegionProjector.Stage> changed=main(() -> {
            List<RegionProjector.Stage> result=new ArrayList<>();
            if (worlds.get(p.world)!=p || !live()) throw new IllegalStateException("World or lease changed");
            for (NetworkRegion row:rows) {
                api.publish(row);
                boolean pending=!"ACTIVE".equals(row.status()) && !"DELETED".equals(row.status());
                if (pending) p.pending=true;
                try {
                    if (pending && !api.projector.needsBeforeRepair(row)) continue;
                    NetworkRegion target=row;
                    if (updated) {
                        target=api.projector.preserveLaterEdits(row,observations.get(row.id()).region());
                        if (target!=row) p.pending=true;
                    } else if (!"DELETED".equals(row.status())) {
                        var observed=api.projector.observe(row);
                        observations.put(row.id(),observed);
                        target=observed.region();
                    }
                    var stage=api.projector.reconcile(target);
                    if (stage.needsFlush()) result.add(stage);
                    else stage.committed();
                } catch (RuntimeException failure) { p.failed=true; problem(failure); }
            }
            return result;
        });
        if (!changed.isEmpty()) try {
            RegionProjector.flushBatch(changed);
            main(() -> {
                for (var stage : changed) try {
                    stage.committed();
                } catch (RuntimeException failure) { p.failed=true; problem(failure); }
                return null;
            });
        } catch (RuntimeException failure) { p.failed=true; problem(failure); }
    }

    private void refreshWorld(Pass p,ClaimStore data) {
        int pageSize=Math.min(config.batchSize(),100);
        var rows=data.hostedPage(config.server(),p.world,p.cursor,pageSize);
        if (!rows.isEmpty()) {
            Map<UUID,ClaimStore.Observed> observations=new HashMap<>();
            reconcilePage(p,rows.stream().map(ClaimStore.Hosted::region).toList(),observations,false);
            if (!p.failed && live() && worlds.get(p.world)==p) {
                var updated=data.applyRules(node,rows,observations);
                if (!updated.isEmpty()) reconcilePage(p,updated,observations,true);
            }
        }
        if (rows.size()==pageSize) {
            p.cursor=rows.getLast().region().id();
            morePages=true;
            return;
        }
        p.cursor=null;
        p.scanned=true;
        if (p.failed && readyWorlds.remove(p.world)) main(() -> {
            World world=Bukkit.getWorld(p.world);
            if (world!=null) api.projector.ready(world,false);
            return null;
        });
        p.checkingInventory=!p.failed && !p.pending;
        p.next=p.checkingInventory ? 0 : System.nanoTime()+TimeUnit.SECONDS.toNanos(1);
        morePages |= p.checkingInventory;
        p.failed=false; p.pending=false;
    }
    private void checkInventory(Pass p, ClaimStore data) {
        try {
            List<NetworkRegion> batch=main(() -> {
                if (worlds.get(p.world)!=p) throw new IllegalStateException("World changed");
                if (p.inventory==null) p.inventory=api.projector.inventoryCursor(config.server(),Bukkit.getWorld(p.world));
                return p.inventory.next(Math.min(100,config.batchSize()));
            });
            for (var row:batch) {
                var known=api.catalog.get(new ClaimKey(row.world(),row.wgId()));
                if (known!=null && known.id().equals(row.id())) continue;
                var persisted=data.find(config.server(),p.world,row.wgId());
                if (persisted.isEmpty() || !persisted.get().id().equals(row.id()) || "DELETED".equals(persisted.get().status()))
                    throw new IllegalStateException("Unregistered personal region in "+p.name+": "+row.wgId());
            }
            if (!main(p.inventory::done)) { morePages=true; return; }
            main(() -> {
                World world=Bukkit.getWorld(p.world);
                if (world!=null && worlds.get(p.world)==p && !readyWorlds.contains(p.world)) {
                    api.projector.ready(world,true);
                    readyWorlds.add(p.world);
                }
                return null;
            });
            p.next=System.nanoTime()+TimeUnit.SECONDS.toNanos(config.reconcileSeconds());
        } catch (RuntimeException failure) {
            if (readyWorlds.remove(p.world)) main(() -> {
                World world=Bukkit.getWorld(p.world);
                if (world!=null) api.projector.ready(world,false);
                return null;
            });
            p.next=System.nanoTime()+TimeUnit.SECONDS.toNanos(5);
            problem(failure);
        }
        p.inventory=null;
        p.checkingInventory=false;
    }

    private void runJob(ClaimStore data,ClaimStore.Job job) {
        working=job;
        long start = System.nanoTime();
        NetworkRegion row=job.after()==null?job.before():job.after();
        try {
            Pass p=worlds.get(row.world());
            if (ClaimStore.CONFIG_CONFLICT.equals(job.detail())) {
                data.finish(node,job,false,"INVALID_INPUT");
                if (p!=null) p.next=0;
                return;
            }
            if (p==null || !p.scanned || !live()) {
                data.defer(node,job,"WORLD_UNAVAILABLE",2);
                return;
            }
            RegionProjector.Stage stage;
            try {
                stage=main(() -> {
                    if (worlds.get(row.world())!=p || !live()) throw new IllegalStateException("HOST_UNAVAILABLE");
                    return api.projector.stage(job.operation(),ClaimChangeType.valueOf(job.kind()),job.before(),job.after(),job.enforcePoints());
                });
            } catch (RuntimeException error) {
                Throwable cause=NetworkClaimsService.root(error);
                if (cause instanceof ClaimOperationException rejection && switch(rejection.getReason()) {
                    case WORLD_UNAVAILABLE,SAVE_FAILED,INVALID_STATE -> false;
                    default -> true;
                }) {
                    data.finish(node,job,false,rejection.getReason().name());
                    p.next=0;
                    return;
                }
                throw error;
            }
            long flushing = System.nanoTime();
            try { stage.flush(); } finally { writes.record(flushing); }
            var confirmedFlags=main(stage::confirmedFlags);
            if (!live()) throw new IllegalStateException("NODE_LEASE_LOST");
            unresolved.put(job.operation(),stage);
            var receipt = data.finish(node,job,true,"",confirmedFlags);
            if (!"APPLIED".equals(receipt.status())) throw new IllegalStateException("Unexpected operation outcome: "+receipt.status());
            confirmations.record(start);
            if (job.after()==null) api.catalog.remove(new ClaimKey(row.world(),row.wgId()));
            else data.find(row.id()).ifPresent(api::publish);
            main(() -> { stage.committed(); return null; });
            unresolved.remove(job.operation());
            p.next=0;
        } catch (Exception error) {
            Throwable cause=NetworkClaimsService.root(error);
            problem(cause);
            data.defer(node,job,code(cause),Math.min(60,2+(int)Math.min(55,job.generation())));
        } finally { working=null; }
    }
    private void finishNotifications(ClaimStore data) {
        var batch = unresolved.entrySet().stream().limit(config.batchSize()).map(Map.Entry::copyOf).toList();
        for (var item:batch) {
            unresolved.remove(item.getKey());
            unresolved.put(item.getKey(),item.getValue());
            var receipt=data.operation(item.getKey()).orElse(null);
            if (receipt!=null && "APPLIED".equals(receipt.status())) {
                try { main(() -> { item.getValue().committed(); return null; }); }
                catch (RuntimeException error) {
                    Throwable cause=NetworkClaimsService.root(error);
                    if (cause instanceof ClaimOperationException failure &&
                            failure.getReason()==ClaimOperationException.Reason.WORLD_UNAVAILABLE) {
                        unresolved.remove(item.getKey());
                    }
                    problem(cause);
                    continue;
                }
                var region=receipt.after()==null?receipt.before():receipt.after();
                data.find(region.id()).ifPresent(api::publish);
                unresolved.remove(item.getKey());
            } else if (receipt!=null && "REJECTED".equals(receipt.status())) {
                problem(new IllegalStateException("Projection requires review for rejected operation "+item.getKey()));
            }
        }
    }
    private <T> T main(Supplier<T> task) { return api.main(task).join(); }
    private static String code(Throwable cause) {
        if (cause instanceof ClaimStore.StoreException e) return e.code();
        if (cause instanceof ClaimOperationException e) return e.getReason().name();
        return cause.getMessage()==null ? cause.getClass().getSimpleName() : cause.getMessage();
    }
    private void problem(Throwable failure) {
        Throwable cause=NetworkClaimsService.root(failure);
        String info=code(cause);
        if (cause instanceof ClaimOperationException && cause.getMessage()!=null)
            info+=" ("+cause.getMessage()+")";
        if (!info.equals(lastError)) {
            api.plugin.getLogger().warning("Network claims: "+info);
            lastError=info;
        }
    }
    String status() {
        ClaimStore.Job operation=working;
        return "TwilightClaims "+config.server()+" | SQL lease="+live()+" | catalog active="+activated+
                " | worlds ready="+readyWorlds.size()+"/"+config.worlds().size()+
                (activated ? "" : " | enrollment="+enrollmentStatus())+
                " | operation="+(operation==null?"idle":operation.operation())+
                " | last issue="+(lastError.isEmpty()?"none":lastError);
    }

    private String enrollmentStatus() {
        return adminBusy.get() ? "checking local worlds" : "waiting";
    }

    String measurements() {
        return "TwilightClaims "+config.server()+" | "+available().queueStats(config.server())+
                " | ms p95/p99 (last 256), SQL reservation="+reservations.summary()+
                ", WG save="+writes.summary()+", host attempt to ACK="+confirmations.summary();
    }

    private static final class Timings {
        private final long[] nanos = new long[256];
        private int next, size;

        synchronized void record(long start) {
            nanos[next] = System.nanoTime() - start;
            next = (next + 1) % nanos.length;
            if (size < nanos.length) size++;
        }

        synchronized String summary() {
            if (size == 0) return "n/a";
            long[] sorted = Arrays.copyOf(nanos, size);
            Arrays.sort(sorted);
            return TimeUnit.NANOSECONDS.toMillis(sorted[(size * 95 + 99) / 100 - 1]) + "/" +
                    TimeUnit.NANOSECONDS.toMillis(sorted[(size * 99 + 99) / 100 - 1]);
        }
    }

    CompletionStage<String> scan() { return inspect(true); }

    private CompletionStage<String> inspect(boolean scan) {
        if (!adminBusy.compareAndSet(false,true))
            return CompletableFuture.completedFuture("Already checking local worlds. Use /claimsnetwork status.");
        return api.query(() -> inspectNode(scan)).whenComplete((message, failure) -> {
            nextInspection=System.nanoTime()+TimeUnit.SECONDS.toNanos(5);
            adminBusy.set(false);
        });
    }

    private String inspectNode(boolean scan) {
        ClaimStore.Node owner=node;
        ClaimStore data=store;
        requireOwner(owner);
        if (data.isEnrolled(owner.server())) {
            verifyRegisteredWorlds(data.worlds(owner.server()));
            requireOwner(owner);
            activated=true;
            if (scan) {
                long count=inventory(data,owner,false);
                return "Found "+count+" personal claims on "+owner.server()+".";
            }
            return "Server is already enrolled.";
        }
        if (!readyWorlds.isEmpty()) main(() -> {
            for (World world : Bukkit.getWorlds()) if (readyWorlds.contains(world.getUID())) loaded(world);
            return null;
        });
        inventory(data,owner,true);
        requireOwner(owner);
        long imported=data.enroll(owner);
        verifyRegisteredWorlds(data.worlds(owner.server()));
        requireOwner(owner);
        activated=true;
        String result=imported==0 ? "Registered empty server "+owner.server()+"." :
                "Imported "+imported+" personal claims on "+owner.server()+".";
        api.plugin.getLogger().info(result);
        wake();
        return result;
    }

    private void requireOwner(ClaimStore.Node expected) {
        if (expected==null || expected!=node || !live()) throw new IllegalStateException("No active database lease");
    }

    private void verifyRegisteredWorlds(Map<UUID,String> registered) {
        if (!new HashSet<>(registered.values()).equals(config.worlds()))
            throw new IllegalStateException("CONFIGURED_WORLD_MANIFEST_CHANGED");
        for (Pass pass:worlds.values()) if (!pass.name.equals(registered.get(pass.world)))
            throw new IllegalStateException("WORLD_DATASET_CHANGED");
    }

    private InventoryScope inventoryScope() {
        Map<UUID,String> manifest=new HashMap<>();
        for (String name:config.worlds()) {
            World world=Bukkit.getWorld(name);
            if (world==null) throw new IllegalStateException("Waiting for configured world: "+name);
            manifest.put(world.getUID(),world.getName());
        }
        List<UUID> loaded=Bukkit.getWorlds().stream().map(World::getUID).sorted().toList();
        return new InventoryScope(Map.copyOf(manifest),loaded,worldGeneration);
    }

    private long inventory(ClaimStore data, ClaimStore.Node owner, boolean staging) {
        InventoryScope scope=main(this::inventoryScope);
        if (staging) {
            data.beginImport(owner);
            data.stageWorlds(owner,scope.manifest());
        }
        long count=0;
        for (UUID id:scope.loaded()) {
            boolean enrolled=scope.manifest().containsKey(id);
            var cursor=main(() -> {
                World world=Bukkit.getWorld(id);
                if (world==null) throw new IllegalStateException("WORLD_UNAVAILABLE");
                try {
                    return api.projector.inventoryCursor(owner.server(),world,staging);
                } catch (ClaimOperationException unavailable) {
                    if (!enrolled && unavailable.getReason()==ClaimOperationException.Reason.WORLD_UNAVAILABLE) return null;
                    throw unavailable;
                }
            });
            if (cursor==null) continue;
            boolean done;
            do {
                requireOwner(owner);
                var batch=main(() -> new InventoryBatch(cursor.next(config.batchSize()),cursor.done()));
                if (!enrolled && !batch.regions().isEmpty())
                    throw new IllegalStateException("Personal regions exist outside network.worlds: "+batch.regions().getFirst().worldName());
                count+=batch.regions().size();
                if (staging && !batch.regions().isEmpty()) data.stageImports(owner,batch.regions(),false);
                done=batch.done();
            } while (!done);
        }
        if (!scope.equals(main(this::inventoryScope))) throw new IllegalStateException("Worlds changed during inventory; retrying.");
        if (staging) data.stageImports(owner,List.of(),true);
        return count;
    }

    private record InventoryBatch(List<NetworkRegion> regions, boolean done) {}

    @Override public void close() {
        control.shutdownNow();
        budgetWorker.shutdownNow();
        delivery.shutdownNow();
        Thread closer=NetworkClaimsService.thread(() -> {
            try {
                while (!control.awaitTermination(1,TimeUnit.SECONDS) || !delivery.awaitTermination(1,TimeUnit.SECONDS)
                        || !budgetWorker.awaitTermination(1,TimeUnit.SECONDS)) { }
                api.awaitQueries();
                if (node!=null && store!=null) store.unbind(node);
            } catch (Exception e) { problem(e); }
            finally {
                if (pool!=null) pool.close();
                if (dataset!=null) try { dataset.close(); } catch (Exception e) { problem(e); }
            }
        },"shutdown");
        closer.start();
    }
}
