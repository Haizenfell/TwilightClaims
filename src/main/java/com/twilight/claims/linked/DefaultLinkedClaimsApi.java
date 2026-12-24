package com.twilight.claims.linked;

import com.sk89q.worldedit.math.BlockVector3;
import com.sk89q.worldguard.domains.DefaultDomain;
import com.sk89q.worldguard.protection.managers.RegionManager;
import com.sk89q.worldguard.protection.managers.RemovalStrategy;
import com.sk89q.worldguard.protection.regions.ProtectedCuboidRegion;
import com.sk89q.worldguard.protection.regions.ProtectedRegion;
import com.twilight.claims.TwilightClaims;
import com.twilight.claims.api.*;
import com.twilight.claims.api.linked.*;
import com.twilight.claims.api.linked.event.LinkedClaimChangedEvent;
import com.twilight.claims.config.ClaimsConfig;
import com.twilight.claims.config.ClaimRules;
import com.twilight.claims.config.Messages;
import com.twilight.claims.manager.ClaimManager;
import com.twilight.claims.manager.ClaimOperations;
import com.twilight.claims.visual.BoundaryStyles;
import com.twilight.claims.visual.RegionVisualizer;
import com.twilight.claims.wg.WGHook;
import org.bukkit.Bukkit;
import org.bukkit.World;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;

import java.util.*;
import static com.twilight.claims.api.ClaimOperationException.Reason.*;

/** Local native regions; clan-wide uniqueness and cross-server lifecycle belong to the controller. */
public final class DefaultLinkedClaimsApi implements LinkedClaimsApi,AutoCloseable {
    private final TwilightClaims plugin;
    private final WGHook wg;
    private final ClaimOperations operations;
    private final ClaimRules rules;
    private final RegionVisualizer visualizer;
    private final Messages messages;
    private final int defaultRadius;
    private Plugin controller;
    private LinkedClaimPolicy policy;
    private boolean active=true,changing;
    public DefaultLinkedClaimsApi(TwilightClaims plugin,WGHook wg,ClaimsConfig config,ClaimManager points,RegionVisualizer visualizer,Messages messages){
        this.plugin=plugin;this.wg=wg;this.operations=new ClaimOperations(wg,config,points);this.visualizer=visualizer;this.messages=messages;
        this.defaultRadius=config.getMinRadius();
        this.rules=config.rules();
    }
    @Override public ClaimBounds initialBounds(Player actor,Integer radiusOverride){
        check();int radius=radiusOverride==null?defaultRadius:radiusOverride;
        if(radius<0||radius>29_999_983)throw failure(INVALID_BOUNDS,"Invalid claim radius");
        var at=actor.getLocation();var world=actor.getWorld();
        ClaimBounds bounds=ClaimBounds.fullHeight(world,Math.subtractExact(at.getBlockX(),radius),Math.subtractExact(at.getBlockZ(),radius),Math.addExact(at.getBlockX(),radius),Math.addExact(at.getBlockZ(),radius));
        operations.validateLinked(world,bounds,null);return bounds;
    }
    private void check(){if(!active||!Bukkit.isPrimaryThread())throw new IllegalStateException("Linked claims require an active API on the server thread");}
    private RegionManager manager(UUID worldId){
        check();World world=Bukkit.getWorld(worldId);RegionManager manager=world==null?null:wg.getManager(world);
        if(manager==null)throw failure(WORLD_UNAVAILABLE,"The linked claim world is unavailable");return manager;
    }
    @Override public AutoCloseable registerPolicy(Plugin owner,LinkedClaimPolicy value){
        check();Objects.requireNonNull(owner);Objects.requireNonNull(value);
        if(controller!=null&&controller.isEnabled()&&controller!=owner)throw new IllegalStateException("Linked claim controller already registered");
        controller=owner;policy=value;
        return ()->{if(controller==owner&&policy==value){controller=null;policy=null;}};
    }
    public boolean hasController() {
        return active && controller != null && controller.isEnabled() && policy != null;
    }
    public boolean mayUse(UUID actor,ProtectedRegion region,LinkedClaimAction action){
        check();var definition=LinkedRegions.definition(region).orElse(null);
        if(definition==null||actor==null||!region.getOwners().contains(actor)||controller==null||!controller.isEnabled()||policy==null)return false;
        if(action==LinkedClaimAction.GRANT_COOWNER&&!definition.owner().equals(actor))return false;
        try{return policy.allow(actor,definition,action);}catch(RuntimeException denied){return false;}
    }
    public boolean ownsHere(Player player){
        check();ProtectedRegion region=wg.getClaimAt(player,player.getLocation());
        return LinkedRegions.isLinked(region)&&region.getOwners().contains(player.getUniqueId());
    }
    public boolean ownsAny(UUID owner){
        check();for(World world:Bukkit.getWorlds())for(ProtectedRegion region:wg.getAllRegions(world))
            if(LinkedRegions.isLinked(region)&&region.getOwners().contains(owner))return true;
        return false;
    }
    public void requirePlayer(Player actor,ProtectedRegion region,LinkedClaimAction action){
        if(!mayUse(actor.getUniqueId(),region,action))throw failure(INVALID_OWNER,"The clan does not permit this action");
    }
    @Override public Optional<LinkedClaimDefinition> find(UUID worldId,UUID instanceId){
        Objects.requireNonNull(worldId);Objects.requireNonNull(instanceId);
        ProtectedRegion region=manager(worldId).getRegion(LinkedRegions.regionId(instanceId));
        if(region==null)return Optional.empty();
        var definition=requireBinding(region,worldId).definition();
        if(!definition.instanceId().equals(instanceId))throw failure(INVALID_STATE,"The local region belongs to another creation identity");
        return Optional.of(definition.withBounds(bounds(region)));
    }
    @Override public Optional<LinkedClaimDefinition> find(ClaimKey key){
        ProtectedRegion region=manager(key.worldId()).getRegion(key.regionId());
        if(region==null||!LinkedRegions.isLinked(region))return Optional.empty();
        var definition=requireBinding(region,key.worldId()).definition();return Optional.of(definition.withBounds(bounds(region)));
    }
    @Override public Claim create(LinkedClaimDefinition definition){
        check();RegionManager manager=manager(definition.worldId());ProtectedRegion existing=manager.getRegion(definition.regionId());
        if(existing!=null){
            validateIdentity(requireBinding(existing,definition.worldId()).definition(),definition);
            if(rules.matches(existing))return snapshot(definition.worldId(),existing);
            ProtectedCuboidRegion replacement=copy(existing,bounds(existing));
            commit(definition.worldId(),existing,replacement);
            return snapshot(definition.worldId(),replacement);
        }
        validate(definition,null);
        ProtectedCuboidRegion created=new ProtectedCuboidRegion(definition.regionId(),min(definition.bounds()),max(definition.bounds()));
        apply(created,new LinkedRegions.Binding(definition,Set.of()));
        commit(definition.worldId(),null,created);
        emit(LinkedClaimChangedEvent.Kind.CREATED,null,definition,null);return snapshot(definition.worldId(),created);
    }
    @Override public Claim update(LinkedClaimDefinition definition){
        check();ProtectedRegion existing=manager(definition.worldId()).getRegion(definition.regionId());
        if(existing==null)throw failure(NOT_FOUND,"The linked claim is absent");
        var binding=requireBinding(existing,definition.worldId());validateIdentity(binding.definition(),definition);
        definition=definition.withBounds(bounds(existing));validate(definition,existing);
        if(binding.definition().equals(definition)&&bounds(existing).equals(definition.bounds())&&matchesAccess(existing,binding)&&rules.matches(existing))return snapshot(definition.worldId(),existing);
        ProtectedCuboidRegion replacement=copy(existing,definition.bounds());apply(replacement,new LinkedRegions.Binding(definition,binding.manualMembers()));
        commit(definition.worldId(),existing,replacement);
        emit(LinkedClaimChangedEvent.Kind.UPDATED,binding.definition(),definition,null);return snapshot(definition.worldId(),replacement);
    }
    public Claim resize(Player actor,ClaimKey key,ClaimBounds next){
        ProtectedRegion existing=manager(key.worldId()).getRegion(key.regionId());
        if(existing==null)throw failure(NOT_FOUND,"The linked claim is absent");requirePlayer(actor,existing,LinkedClaimAction.RESIZE);
        var binding=requireBinding(existing,key.worldId());var definition=binding.definition().withBounds(next);validate(definition,existing);
        ProtectedCuboidRegion replacement=copy(existing,next);apply(replacement,new LinkedRegions.Binding(definition,binding.manualMembers()));
        commit(key.worldId(),existing,replacement);emit(LinkedClaimChangedEvent.Kind.RESIZED,binding.definition(),definition,actor.getUniqueId());
        return snapshot(key.worldId(),replacement);
    }
    @Override public void delete(UUID worldId,UUID instanceId){delete(worldId,instanceId,null);}
    public void delete(UUID worldId,UUID instanceId,Player actor){
        ProtectedRegion existing=manager(worldId).getRegion(LinkedRegions.regionId(instanceId));
        if(existing==null){
            // A previous failed save may have committed to disk before reporting failure.
            // Persist the currently absent state before the controller releases its global slot.
            if(!wg.save(Bukkit.getWorld(worldId)))throw failure(SAVE_FAILED,"Could not durably confirm linked claim absence");
            return;
        }
        var definition=requireBinding(existing,worldId).definition();
        if(actor!=null)requirePlayer(actor,existing,LinkedClaimAction.DELETE);
        if(manager(worldId).getRegions().values().stream().anyMatch(other->existing.equals(other.getParent())))throw failure(HAS_CHILDREN,"A linked claim cannot have children");
        commit(worldId,existing,null);World world=Bukkit.getWorld(worldId);visualizer.clearRegion(world,existing.getId());
        emit(LinkedClaimChangedEvent.Kind.DELETED,definition,definition,actor==null?null:actor.getUniqueId());
    }
    public void trust(Player actor,ClaimKey key,UUID target,boolean add){
        ProtectedRegion existing=manager(key.worldId()).getRegion(key.regionId());if(existing==null)throw failure(NOT_FOUND,"The linked claim is absent");
        requirePlayer(actor,existing,add?LinkedClaimAction.TRUST:LinkedClaimAction.UNTRUST);
        var binding=requireBinding(existing,key.worldId());var definition=binding.definition();
        if(!add&&definition.members().contains(target))throw failure(INVALID_STATE,"Automatic clan trust is controlled by clan membership");
        Set<UUID> manual=new HashSet<>(binding.manualMembers());if(add){if(!definition.members().contains(target))manual.add(target);}else manual.remove(target);
        ProtectedCuboidRegion replacement=copy(existing,bounds(existing));apply(replacement,new LinkedRegions.Binding(definition,manual));
        commit(key.worldId(),existing,replacement);emit(LinkedClaimChangedEvent.Kind.TRUST_CHANGED,definition,definition,actor.getUniqueId());
    }
    @Override public void notifyCreated(Player actor,UUID worldId,UUID instanceId){
        var definition=find(worldId,instanceId).orElseThrow(()->failure(NOT_FOUND,"The linked claim is absent"));
        messages.send(actor,"region_create",text->format(text,definition));
        if(actor.getWorld().getUID().equals(worldId))visualizer.show(actor,manager(worldId).getRegion(definition.regionId()),null);
    }
    @Override public void notifyDeleted(Player actor,LinkedClaimDefinition definition){
        check();messages.send(actor,"region_delete_clan",text->format(text,definition));
    }
    @Override public void show(Player actor,UUID worldId,UUID instanceId){
        var definition=find(worldId,instanceId).orElseThrow(()->failure(NOT_FOUND,"The linked claim is absent"));
        if(!actor.getWorld().getUID().equals(worldId))throw failure(WORLD_UNAVAILABLE,"The viewer is in another world");
        visualizer.show(actor,manager(worldId).getRegion(definition.regionId()),null);
    }
    @Override public void notifyFailure(Player actor,ClaimOperationException failure){
        check();String key=switch(failure.getReason()){
            case NOT_FOUND->"no_region";case WORLD_UNAVAILABLE->"claim_world_unavailable";
            case INVALID_BOUNDS->"region_invalid_size";case CONFLICT->"region_create_conflict";
            case HAS_CHILDREN->"region_has_children";case INVALID_OWNER->"not_owner";
            case CANCELLED->"claim_action_cancelled";default->"region_save_failed";
        };
        messages.send(actor,key,text->text.replace("%owner%","Unknown").replace("%region%","another claim").replace("%id%","another claim"));
    }
    public static String format(String text,LinkedClaimDefinition definition){
        long used=definition.bounds().area();String owner=Bukkit.getOfflinePlayer(definition.owner()).getName();
        return text.replace("%id%",definition.displayName()).replace("%region%",definition.displayName()).replace("%owner%",owner==null?"Unknown":owner)
                .replace("%area%",Long.toString(used)).replace("%used%",Long.toString(used)).replace("%total%",Long.toString(definition.areaBudget()))
                .replace("%free%",Long.toString(Math.max(0,definition.areaBudget()-used)));
    }
    private void validate(LinkedClaimDefinition definition,ProtectedRegion ignored){
        if(definition.bounds().area()>definition.areaBudget())throw failure(NOT_ENOUGH_POINTS,"The clan area budget is insufficient");
        operations.validateLinked(Bukkit.getWorld(definition.worldId()),definition.bounds(),ignored);
    }
    private static void validateIdentity(LinkedClaimDefinition previous,LinkedClaimDefinition next){
        if(!previous.clanId().equals(next.clanId())||!previous.instanceId().equals(next.instanceId())||!previous.worldId().equals(next.worldId()))
            throw failure(INVALID_STATE,"The linked claim identity cannot change");
    }
    private LinkedRegions.Binding requireBinding(ProtectedRegion region,UUID world){
        var binding=LinkedRegions.read(region).orElseThrow(()->failure(INVALID_STATE,"The region ID is occupied without a linked association"));
        if(!binding.definition().worldId().equals(world))throw failure(INVALID_STATE,"Linked claim belongs to another world");return binding;
    }
    private static void apply(ProtectedCuboidRegion region,LinkedRegions.Binding binding){
        var definition=binding.definition();DefaultDomain owners=new DefaultDomain();owners.addPlayer(definition.owner());definition.coOwners().forEach(owners::addPlayer);region.setOwners(owners);
        DefaultDomain members=new DefaultDomain();definition.members().forEach(members::addPlayer);binding.manualMembers().forEach(members::addPlayer);region.setMembers(members);
        BoundaryStyles.set(region,definition.style());LinkedRegions.write(region,binding);
    }
    private static boolean matchesAccess(ProtectedRegion region,LinkedRegions.Binding binding){
        var definition=binding.definition();Set<UUID> owners=new HashSet<>(definition.coOwners());owners.add(definition.owner());
        Set<UUID> members=new HashSet<>(definition.members());members.addAll(binding.manualMembers());
        if(!region.getOwners().getUniqueIds().equals(owners)||!region.getOwners().getPlayers().isEmpty()||!region.getOwners().getGroups().isEmpty()
                ||!region.getMembers().getUniqueIds().equals(members)||!region.getMembers().getPlayers().isEmpty()||!region.getMembers().getGroups().isEmpty())return false;
        try{return BoundaryStyles.get(region).filter(definition.style()::equals).isPresent();}catch(RuntimeException invalid){return false;}
    }
    private void commit(UUID worldId,ProtectedRegion before,ProtectedCuboidRegion after){
        if(changing)throw failure(INVALID_STATE,"Recursive linked claim mutation");changing=true;
        try{
            RegionManager manager=manager(worldId);String id=after==null?before.getId():after.getId();
            if(after!=null)rules.apply(after);
            if(after==null)manager.removeRegion(id,RemovalStrategy.UNSET_PARENT_IN_CHILDREN);else manager.addRegion(after);
            try{
                if(!wg.save(Bukkit.getWorld(worldId)))throw failure(SAVE_FAILED,"Could not persist linked claim");
            }catch(RuntimeException failure){
                if(before==null)manager.removeRegion(id,RemovalStrategy.UNSET_PARENT_IN_CHILDREN);else manager.addRegion(before);
                throw failure;
            }
        }finally{changing=false;}
    }
    private void emit(LinkedClaimChangedEvent.Kind kind,LinkedClaimDefinition before,LinkedClaimDefinition after,UUID actor){
        Bukkit.getPluginManager().callEvent(new LinkedClaimChangedEvent(kind,before,after,actor));
    }
    private Claim snapshot(UUID worldId,ProtectedRegion region){return new Claim(new ClaimKey(worldId,region.getId()),wg.getDisplayName(region),bounds(region),region.getOwners().getUniqueIds(),region.getMembers().getUniqueIds(),region.getPriority(),null,visualizer.getBoundaryStyle(region));}
    public static ClaimBounds bounds(ProtectedRegion region){var a=region.getMinimumPoint();var b=region.getMaximumPoint();return new ClaimBounds(a.x(),a.y(),a.z(),b.x(),b.y(),b.z());}
    private static ProtectedCuboidRegion copy(ProtectedRegion old,ClaimBounds bounds){
        ProtectedCuboidRegion next=new ProtectedCuboidRegion(old.getId(),min(bounds),max(bounds));next.copyFrom(old);next.setFlags(new HashMap<>(old.getFlags()));return next;
    }
    private static BlockVector3 min(ClaimBounds bounds){return BlockVector3.at(bounds.minX(),bounds.minY(),bounds.minZ());}
    private static BlockVector3 max(ClaimBounds bounds){return BlockVector3.at(bounds.maxX(),bounds.maxY(),bounds.maxZ());}
    private static ClaimOperationException failure(ClaimOperationException.Reason reason,String text){return new ClaimOperationException(reason,text);}
    @Override public void close(){active=false;controller=null;policy=null;}
}
