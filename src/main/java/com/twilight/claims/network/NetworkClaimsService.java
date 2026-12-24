package com.twilight.claims.network;

import com.twilight.claims.TwilightClaims;
import com.twilight.claims.api.ClaimKey;
import com.twilight.claims.api.ClaimPoints;
import com.twilight.claims.api.network.*;
import com.twilight.claims.config.ClaimsConfig;
import com.twilight.claims.config.ClaimRules;
import com.twilight.claims.manager.ClaimManager;
import com.twilight.claims.visual.RegionVisualizer;
import com.twilight.claims.wg.WGHook;
import org.bukkit.Bukkit;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.world.WorldLoadEvent;
import org.bukkit.event.world.WorldUnloadEvent;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Supplier;

public final class NetworkClaimsService implements NetworkClaimsApi, CommandExecutor, Listener, AutoCloseable {
    private record Budget(int purchased, int hours, int rate, UUID session, long sampled) {
        long total() { return purchased + (long) hours * rate; }
        ClaimPoints points(long used) { return new ClaimPoints(used, total(), purchased, hours, rate); }
    }
    private record Sample(boolean local, Budget budget) {}
    private record CachedUsage(ClaimStore.Usage value, long sampled) {}
    final TwilightClaims plugin;
    final NetworkSettings settings;
    final ClaimRules rules;
    final RegionProjector projector;
    final NetworkHost host;
    private final ClaimManager points;
    private final ThreadPoolExecutor queries;
    private final Set<CompletableFuture<?>> requests = ConcurrentHashMap.newKeySet();
    private final Map<UUID, Budget> budgets = new ConcurrentHashMap<>();
    private final Map<UUID, UUID> sessions = new ConcurrentHashMap<>();
    private final Map<UUID, CachedUsage> usage = new ConcurrentHashMap<>();
    final Map<ClaimKey, NetworkRegion> catalog = new ConcurrentHashMap<>();
    volatile boolean closed;

    public NetworkClaimsService(TwilightClaims plugin, WGHook wg, ClaimsConfig config, ClaimManager points, RegionVisualizer visualizer) {
        this.plugin = plugin;
        this.points = points;
        rules = config.rules();
        settings = NetworkSettings.read(Objects.requireNonNull(plugin.getConfig().getConfigurationSection("network")));
        queries = new ThreadPoolExecutor(settings.threads(),settings.threads(),0,TimeUnit.MILLISECONDS,
                new ArrayBlockingQueue<>(settings.queueCapacity()), task -> thread(task,"queries"),new ThreadPoolExecutor.AbortPolicy());
        projector = new RegionProjector(plugin,wg,config,points,visualizer);
        host = new NetworkHost(this);
    }

    static Thread thread(Runnable task,String name) {
        Thread thread = new Thread(task,"TwilightClaims-" + name);
        thread.setDaemon(true);
        return thread;
    }

    public void start() {
        Bukkit.getPluginManager().registerEvents(projector,plugin);
        Bukkit.getPluginManager().registerEvents(this,plugin);
        Bukkit.getWorlds().forEach(host::loaded);
        host.start();
    }

    @EventHandler(priority=EventPriority.HIGHEST)
    public void load(WorldLoadEvent event) { host.loaded(event.getWorld()); }

    @EventHandler(priority=EventPriority.MONITOR)
    public void unload(WorldUnloadEvent event) {
        var world = event.getWorld();
        if (!settings.worlds().contains(world.getName())) return;
        if (event.isCancelled()) {
            host.loaded(world);
        } else {
            host.unloaded(world);
            Bukkit.getScheduler().runTask(plugin, () -> {
                if (!closed && Bukkit.getWorld(world.getUID()) == world) host.loaded(world);
            });
        }
    }

    @Override public String serverId() { return settings.server(); }
    public Optional<NetworkRegion> local(ClaimKey key) { return Optional.ofNullable(catalog.get(key)); }

    void publish(NetworkRegion row) {
        if (row == null) return;
        ClaimKey key = new ClaimKey(row.world(),row.wgId());
        if ("DELETED".equals(row.status())) catalog.remove(key);
        else catalog.compute(key,(ignored,old) -> old == null || row.revision() >= old.revision() ? row : old);
    }

    @Override public CompletionStage<NetworkPage> list(UUID owner,int offset,int limit) {
        return query(() -> {
            var page = host.available().list(owner,offset,limit);
            return new NetworkPage(page.regions(),page.total(),page.version());
        });
    }

    @Override public CompletionStage<Optional<NetworkRegion>> find(UUID id) {
        return query(() -> host.available().find(id));
    }

    @Override public CompletionStage<NetworkResult> submit(NetworkChange change) {
        Objects.requireNonNull(change);
        CompletableFuture<Sample> sample = change.enforcePoints() ? sample(change.desired().owner())
                : CompletableFuture.completedFuture(new Sample(false, null));
        var command = new ClaimStore.Change(change.operation(),change.type().name(),change.actor(),
                change.expectedRevision(),change.desired(),change.enforcePoints());
        return sample.thenCompose(observed -> query(() -> {
            long total = -1;
            Budget b = observed.budget();
            if (b != null && b.session().equals(sessions.get(change.desired().owner())) &&
                    System.nanoTime()-b.sampled() <= TimeUnit.SECONDS.toNanos(5)) total = b.total();
            return reserve(command,total);
        }).exceptionallyCompose(error -> {
            Throwable reason=root(error);
            if (!observed.local() && reason instanceof ClaimStore.StoreException se && "POINTS_UNAVAILABLE".equals(se.code()))
                return host.relay.request(change.desired().owner()).thenCompose(quote -> {
                    long issued=System.nanoTime();
                    return query(() -> reserve(command,System.nanoTime()-issued<TimeUnit.SECONDS.toNanos(2) ? quote.total() : -1));
                });
            return CompletableFuture.failedFuture(reason);
        })).exceptionally(failure -> {
            Throwable cause = root(failure);
            String code = cause instanceof ClaimStore.StoreException se ? se.code()
                    : cause instanceof RejectedExecutionException ? "BUSY" :
                    "POINTS_UNAVAILABLE".equals(cause.getMessage()) ? "POINTS_UNAVAILABLE" : "UNAVAILABLE";
            if ("COMMIT_UNKNOWN".equals(code) || "PROVIDER_STOPPED".equals(cause.getMessage())) code="UNKNOWN";
            return new NetworkResult(change.operation(),code,code,null);
        });
    }
    private NetworkResult reserve(ClaimStore.Change change,long total) {
        var result=result(host.reserve(change,total));
        host.wake();
        return result;
    }

    static Throwable root(Throwable failure) {
        while ((failure instanceof CompletionException || failure instanceof ExecutionException) && failure.getCause()!=null) failure=failure.getCause();
        return failure;
    }
    static NetworkResult result(ClaimStore.Job job) {
        NetworkRegion region = job.after()==null ? job.before() : job.after();
        return new NetworkResult(job.operation(),job.status(),job.detail(),region);
    }
    @Override public CompletionStage<Optional<NetworkResult>> operation(UUID id) {
        return query(() -> host.available().operation(id).map(NetworkClaimsService::result));
    }

    public CompletionStage<NetworkResult> await(UUID id) {
        CompletableFuture<NetworkResult> result = track(new CompletableFuture<>());
        pollResult(id, result, System.nanoTime()+TimeUnit.SECONDS.toNanos(12));
        return result;
    }

    private void pollResult(UUID id,CompletableFuture<NetworkResult> output,long deadline) {
        if (output.isDone()) return;
        operation(id).whenComplete((found,error) -> {
            if (error!=null) { output.completeExceptionally(root(error)); return; }
            NetworkResult result=found.orElseGet(() -> new NetworkResult(id,"NOT_FOUND","NOT_FOUND",null));
            if (!Set.of("PENDING","RUNNING").contains(result.status()) || System.nanoTime()>=deadline) {
                output.complete(result); return;
            }
            CompletableFuture.delayedExecutor(Math.max(150,settings.pollMillis()),TimeUnit.MILLISECONDS)
                    .execute(() -> pollResult(id,output,deadline));
        });
    }

    private Budget capture(Player p) {
        UUID id = p.getUniqueId();
        if (Bukkit.getPlayer(id)!=p) return null;
        try {
            int purchased=YovBudget.purchased(p);
            Budget budget=new Budget(purchased,points.getHoursPlayed(p),points.getPointsPerHourFromGroup(p),
                    sessions.computeIfAbsent(id,key -> UUID.randomUUID()),System.nanoTime());
            budgets.put(id,budget);
            return budget;
        } catch (IllegalStateException | LinkageError unavailable) {
            budgets.remove(id);
            return null;
        }
    }
    private CompletableFuture<Sample> sample(UUID owner) {
        return main(() -> {
            Player player = Bukkit.getPlayer(owner);
            return new Sample(player != null, player == null ? null : capture(player));
        });
    }
    public void refresh(Player player) { capture(player); }
    public void forget(UUID player) {
        sessions.remove(player);
        budgets.remove(player);
        usage.remove(player);
    }
    List<UUID> onlineBudgets() { return List.copyOf(budgets.keySet()); }
    ClaimPoints freshBudget(UUID owner) {
        Budget b=budgets.get(owner);
        return b!=null && b.session().equals(sessions.get(owner)) &&
                System.nanoTime()-b.sampled()<TimeUnit.SECONDS.toNanos(2) ? b.points(0) : null;
    }
    void updateUsage(Map<UUID,ClaimStore.Usage> rows) {
        rows.forEach((id,value) -> {
            if (budgets.containsKey(id))
                usage.compute(id,(key,old) -> old == null || old.value().version() <= value.version()
                        ? new CachedUsage(value, System.nanoTime()) : old);
        });
    }
    @Override public Optional<ClaimPoints> cachedPoints(UUID player) {
        Budget b = budgets.get(player);
        var used = usage.get(player);
        if (b == null || used == null || !b.session().equals(sessions.get(player)) ||
                System.nanoTime() - used.sampled() > TimeUnit.SECONDS.toNanos(5)) return Optional.empty();
        return Optional.of(b.points(used.value().used()));
    }
    @Override public CompletionStage<ClaimPoints> points(UUID owner) {
        return sample(owner).thenCompose(observed -> {
            Budget budget = observed.budget();
            if (budget == null && observed.local()) return CompletableFuture.failedFuture(new IllegalStateException("POINTS_UNAVAILABLE"));
            if (budget == null) return query(() -> { host.available(); return host.relay; })
                    .thenCompose(relay -> relay.request(owner)).thenCompose(quote -> query(() -> {
                        var actual=host.available().usage(owner);
                        return new ClaimPoints(actual.used(),quote.total(),quote.purchased(),quote.hoursPlayed(),quote.perHour());
                    }));
            return query(() -> {
                var used=host.available().usage(owner);
                if (!budget.session().equals(sessions.get(owner))) throw new IllegalStateException("SESSION_CHANGED");
                updateUsage(Map.of(owner,used));
                return budget.points(used.used());
            });
        });
    }
    private <T> CompletableFuture<T> track(CompletableFuture<T> future) {
        requests.add(future);
        future.whenComplete((v,e) -> requests.remove(future));
        if (closed) future.completeExceptionally(new IllegalStateException("PROVIDER_STOPPED"));
        return future;
    }
    <T> CompletableFuture<T> main(Supplier<T> action) {
        CompletableFuture<T> result=track(new CompletableFuture<>());
        Runnable run=() -> {
            if (result.isDone()) return;
            try { result.complete(action.get()); } catch (Throwable failure) { result.completeExceptionally(failure); }
        };
        try {
            if (Bukkit.isPrimaryThread()) run.run();
            else if (!closed) Bukkit.getScheduler().runTask(plugin,run);
        } catch (RuntimeException failure) { result.completeExceptionally(failure); }
        return result;
    }
    <T> CompletableFuture<T> query(Supplier<T> action) {
        CompletableFuture<T> result=track(new CompletableFuture<>());
        try {
            if (!closed) queries.execute(() -> {
                if (result.isDone()) return;
                try { result.complete(action.get()); } catch (Throwable failure) { result.completeExceptionally(failure); }
            });
        } catch (RejectedExecutionException failure) { result.completeExceptionally(failure); }
        return result;
    }

    @Override public boolean onCommand(CommandSender sender,Command cmd,String label,String[] args) {
        if (!sender.hasPermission("twilight.claim.admin.network")) return true;
        String action=args.length==0 ? "status" : args[0].toLowerCase(Locale.ROOT);
        if (args.length<=1 && action.equals("status")) {
            sender.sendMessage(host.status());
            if (host.ready()) report(sender, query(host::measurements));
        } else if (args.length==2 && action.equals("operation")) {
            try {
                UUID id=UUID.fromString(args[1]);
                report(sender,operation(id).thenApply(found -> found.map(result ->
                        result.operation()+" | "+result.status()+" | "+result.detail()+
                        (result.region()==null?"":" | "+result.region().server()+" | "+result.region().id()))
                        .orElse("Unknown operation "+id)));
            } catch (IllegalArgumentException e) { sender.sendMessage("Expected an operation UUID."); }
        } else if (args.length==1 && action.equals("scan")) {
            sender.sendMessage("TwilightClaims: scan requested.");
            report(sender,host.scan());
        } else if (args.length==1 && Set.of("stage", "activate", "import").contains(action)) {
            sender.sendMessage("Server registration and personal claim import are automatic. Use /claimsnetwork status to check progress.");
        } else sender.sendMessage("/claimsnetwork status | scan | operation <uuid>");
        return true;
    }

    private void report(CommandSender sender, CompletionStage<String> result) {
        result.whenComplete((value,failure) -> main(() -> {
            sender.sendMessage(failure==null ? value : "TwilightClaims: "+root(failure).getMessage());
            return null;
        }));
    }

    @Override public void close() {
        closed=true;
        requests.forEach(f -> f.completeExceptionally(new IllegalStateException("PROVIDER_STOPPED")));
        queries.shutdownNow();
        host.close();
        projector.close();
        catalog.clear();
    }

    void awaitQueries() throws InterruptedException {
        while (!queries.awaitTermination(1, TimeUnit.SECONDS)) { }
    }
}
