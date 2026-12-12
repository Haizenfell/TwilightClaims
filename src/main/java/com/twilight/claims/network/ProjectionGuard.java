package com.twilight.claims.network;

import com.sk89q.worldedit.math.BlockVector3;
import com.sk89q.worldguard.protection.flags.Flags;
import com.sk89q.worldguard.protection.flags.StateFlag;
import com.sk89q.worldguard.protection.managers.RegionManager;
import com.sk89q.worldguard.protection.managers.RemovalStrategy;
import com.sk89q.worldguard.protection.regions.ProtectedCuboidRegion;
import com.sk89q.worldguard.protection.regions.ProtectedRegion;
import com.twilight.claims.api.ClaimBounds;

import java.util.List;

public final class ProjectionGuard extends ProtectedCuboidRegion {
    private final boolean cold;

    private ProjectionGuard(String key, ClaimBounds bounds, boolean cold) {
        super(key, true, BlockVector3.at(bounds.minX(), bounds.minY(), bounds.minZ()),
                BlockVector3.at(bounds.maxX(), bounds.maxY(), bounds.maxZ()));
        this.cold = cold;
        setPriority(Integer.MAX_VALUE);
        for (StateFlag flag : List.of(Flags.BUILD, Flags.BLOCK_BREAK, Flags.BLOCK_PLACE, Flags.USE, Flags.INTERACT,
                Flags.CHEST_ACCESS, Flags.PISTONS, Flags.TNT, Flags.CREEPER_EXPLOSION, Flags.OTHER_EXPLOSION,
                Flags.POTION_SPLASH, Flags.PVP, Flags.DAMAGE_ANIMALS, Flags.FIRE_SPREAD, Flags.LAVA_FLOW,
                Flags.WATER_FLOW, Flags.DESTROY_VEHICLE, Flags.PLACE_VEHICLE, Flags.ITEM_FRAME_ROTATE,
                Flags.SLEEP, Flags.RESPAWN_ANCHORS, Flags.LIGHTER, Flags.RIDE, Flags.TRAMPLE_BLOCKS,
                Flags.USE_ANVIL, Flags.USE_DRIPLEAF, Flags.WIND_CHARGE_BURST, Flags.FIREWORK_DAMAGE,
                Flags.ENDERDRAGON_BLOCK_DAMAGE, Flags.GHAST_FIREBALL, Flags.BREEZE_WIND_CHARGE, Flags.WITHER_DAMAGE,
                Flags.ENDER_BUILD, Flags.RAVAGER_RAVAGE, Flags.ENTITY_PAINTING_DESTROY, Flags.ENTITY_ITEM_FRAME_DESTROY,
                Flags.LAVA_FIRE, Flags.LIGHTNING, Flags.SNOWMAN_TRAILS, Flags.FROSTED_ICE_FORM)) {
            setFlag(flag, StateFlag.State.DENY);
        }
    }

    static ProjectionGuard install(RegionManager manager, String name, ClaimBounds bounds, boolean cold) {
        for (int suffix = 0; ; suffix++) {
            String key = suffix == 0 ? name : name + "_" + suffix;
            ProtectedRegion current = manager.getRegion(key);
            if (current instanceof ProjectionGuard own && own.cold == cold && RegionData.bounds(own).equals(bounds)) return own;
            if (current == null || owned(current) && RegionData.bounds(current).equals(bounds)) {
                ProjectionGuard guard = new ProjectionGuard(key, bounds, cold);
                manager.addRegion(guard);
                return guard;
            }
        }
    }

    ProjectionGuard restore(RegionManager manager) {
        return manager.getRegion(getId()) == this ? this : install(manager, getId(), RegionData.bounds(this), cold);
    }

    void remove(RegionManager manager) {
        if (manager.getRegion(getId()) == this) manager.removeRegion(getId(), RemovalStrategy.UNSET_PARENT_IN_CHILDREN);
    }

    public static boolean cold(ProtectedRegion region) {
        return region instanceof ProjectionGuard guard ? guard.cold : owned(region) && region.getId().startsWith("__twclaims_loading__");
    }

    public static boolean owned(ProtectedRegion region) {
        return region != null && region.isTransient() && region.getClass().getName().equals(ProjectionGuard.class.getName());
    }
}
