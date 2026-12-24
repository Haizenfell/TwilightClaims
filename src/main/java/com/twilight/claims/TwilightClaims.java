package com.twilight.claims;

import com.twilight.claims.command.ClaimCommand;
import com.twilight.claims.api.TwilightClaimsApi;
import com.twilight.claims.api.DefaultTwilightClaimsApi;
import com.twilight.claims.command.CommandManager;
import com.twilight.claims.command.TrustCommand;
import com.twilight.claims.command.claim.ClaimDeletionService;
import com.twilight.claims.config.ClaimsConfig;
import com.twilight.claims.config.ClaimRules;
import com.twilight.claims.config.Messages;
import com.twilight.claims.manager.ClaimManager;
import com.twilight.claims.network.NetworkClaimsService;
import com.twilight.claims.network.RegionProjector;
import com.twilight.claims.api.network.NetworkClaimsApi;
import com.twilight.claims.placeholder.PlaceholderResolver;
import com.twilight.claims.placeholder.TwilightClaimsExpansion;
import com.twilight.claims.tool.ShovelToolListener;
import com.twilight.claims.tool.StickToolListener;
import com.twilight.claims.visual.AutoRegionViewListener;
import com.twilight.claims.visual.RegionVisualizer;
import com.twilight.claims.visual.BoundaryStyles;
import com.twilight.claims.wg.WGHook;
import org.bukkit.Bukkit;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.ServicePriority;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.world.WorldLoadEvent;

import java.util.Objects;

public class TwilightClaims extends JavaPlugin {

    private static TwilightClaims instance;

    private ClaimsConfig claimsConfig;
    private Messages messages;
    private WGHook wgHook;
    private ClaimManager claimManager;
    private RegionVisualizer visualizer;
    private TwilightClaimsExpansion expansion;
    private ClaimDeletionService deletions;
    private DefaultTwilightClaimsApi api;
    private NetworkClaimsService network;
    public NetworkClaimsService getNetwork() { return network; }
    private com.twilight.claims.linked.DefaultLinkedClaimsApi linkedApi;

    public com.twilight.claims.linked.DefaultLinkedClaimsApi getLinkedApi(){return linkedApi;}

    public TwilightClaimsApi getApi() {
        if (api == null || !isEnabled()) throw new IllegalStateException("TwilightClaims is not enabled");
        return api;
    }

    @Override
    public void onLoad() {
        ClaimRules.registerFlag();
        BoundaryStyles.registerFlag();
        RegionProjector.registerFlag();
        com.twilight.claims.linked.LinkedRegions.registerFlag();
    }

    public static TwilightClaims getInstance() {
        return instance;
    }

    public RegionVisualizer getVisualizer() {
        return visualizer;
    }

    public Messages getMessages() {
        return messages;
    }

    @Override
    public void onEnable() {
        instance = this;
        saveDefaultConfig();

        claimsConfig = new ClaimsConfig(this);
        messages = new Messages(this);

        wgHook = new WGHook(this);
        boolean standalone = !getConfig().getBoolean("network.enabled");
        Bukkit.getWorlds().forEach(world -> wgHook.applyLocalRules(world, claimsConfig.rules(), standalone));
        claimManager = new ClaimManager(wgHook, claimsConfig, new PlaceholderResolver(this));
        visualizer = new RegionVisualizer(this);
        deletions = new ClaimDeletionService(wgHook, messages, visualizer);
        api = new DefaultTwilightClaimsApi(this, wgHook, claimsConfig, claimManager, visualizer, deletions, messages);
        linkedApi = new com.twilight.claims.linked.DefaultLinkedClaimsApi(this,wgHook,claimsConfig,claimManager,visualizer,messages);
        if (!standalone) {
            network = new NetworkClaimsService(this,wgHook,claimsConfig,claimManager,visualizer);
            network.start();
            Bukkit.getServicesManager().register(NetworkClaimsApi.class,network,this,ServicePriority.Normal);
            Objects.requireNonNull(getCommand("claimsnetwork")).setExecutor(network);
        } else {
            Objects.requireNonNull(getCommand("claimsnetwork")).setExecutor((sender,command,label,args) -> {
                sender.sendMessage("TwilightClaims uses standalone storage on this server.");
                return true;
            });
        }
        Bukkit.getServicesManager().register(com.twilight.claims.api.linked.LinkedClaimsApi.class,linkedApi,this,ServicePriority.Normal);
        Bukkit.getPluginManager().registerEvents(deletions, this);

        Plugin papi = Bukkit.getPluginManager().getPlugin("PlaceholderAPI");
        if (papi != null && papi.isEnabled()) {
            expansion = new TwilightClaimsExpansion(this, claimManager);
            if (expansion.register()) {
                getLogger().info("Registered TwilightClaims PlaceholderAPI expansion.");
            } else {
                getLogger().warning("Could not register %tc_*% placeholders: identifier already registered.");
                expansion = null;
            }
        } else {
            getLogger().warning("PlaceholderAPI not found, %tc_*% placeholders disabled.");
        }

        CommandManager router = new CommandManager(
                new ClaimCommand(claimsConfig, messages, wgHook, claimManager, visualizer, deletions),
                new TrustCommand(messages, wgHook), messages
        );

        register(router, "claim");
        register(router, "trust");
        register(router, "untrust");
        register(router, "trustlist");

        ShovelToolListener shovelTool = new ShovelToolListener(
                claimsConfig, messages, wgHook, claimManager, visualizer
        );

        Bukkit.getPluginManager().registerEvents(
                new StickToolListener(claimsConfig, messages, wgHook),
                this
        );

        Bukkit.getPluginManager().registerEvents(shovelTool, this);
        Bukkit.getPluginManager().registerEvents(
                new AutoRegionViewListener(claimsConfig, wgHook, visualizer),
                this
        );

        Bukkit.getPluginManager().registerEvents(new Listener() {
            @EventHandler(priority = EventPriority.MONITOR)
            public void onWorldLoad(WorldLoadEvent event) {
                wgHook.applyLocalRules(event.getWorld(), claimsConfig.rules(), standalone);
            }

            @EventHandler
            public void onJoin(PlayerJoinEvent event) {
                claimManager.refresh(event.getPlayer());
            }

            @EventHandler
            public void onQuit(PlayerQuitEvent event) {
                claimManager.forget(event.getPlayer());
            }
        }, this);
        Bukkit.getScheduler().runTaskTimer(this,
                () -> Bukkit.getOnlinePlayers().forEach(claimManager::refresh), 1L, 20L);

        Bukkit.getServicesManager().register(TwilightClaimsApi.class, api, this, ServicePriority.Normal);
        getLogger().info("TwilightClaims enabled.");
    }

    private void register(CommandManager router, String command) {
        Objects.requireNonNull(getCommand(command)).setExecutor(router);
        Objects.requireNonNull(getCommand(command)).setTabCompleter(router);
    }

    @Override
    public void onDisable() {
        Bukkit.getServicesManager().unregisterAll(this);
        if (network != null) {
            network.close();
            network = null;
        }
        if (linkedApi != null) linkedApi.close();
        if (api != null) api.close();
        if (deletions != null) deletions.close();
        if (visualizer != null) visualizer.close();
        if (expansion != null) {
            expansion.unregister();
            expansion = null;
        }
        Bukkit.getScheduler().cancelTasks(this);
        instance = null;
        getLogger().info("TwilightClaims disabled.");
    }
}
