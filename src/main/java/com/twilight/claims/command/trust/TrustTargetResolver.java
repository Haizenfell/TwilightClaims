package com.twilight.claims.command.trust;

import com.tidentify.client.Identity;
import com.twilight.claims.TwilightClaims;
import com.twilight.claims.wg.WGHook;
import com.sk89q.worldguard.protection.regions.ProtectedRegion;
import org.bukkit.OfflinePlayer;
import org.bukkit.entity.Player;

import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;

final class TrustTargetResolver {
    record Subject(UUID id,String display) {}
    private TrustTargetResolver() {}

    static void find(Player actor, ProtectedRegion region, WGHook wg, String key, boolean add, Consumer<Subject> result) {
        var owner=Identity.current(actor);
        if (owner==null) { result.accept(null);return; }
        var originalWorld=actor.getWorld().getUID();
        var plugin=TwilightClaims.getInstance();
        Consumer<Subject> apply=subject->{
            if (!Identity.same(actor,owner)) return;
            if (!originalWorld.equals(actor.getWorld().getUID()) || wg.getClaimAt(actor,actor.getLocation())!=region
                    || !wg.isOwner(actor,region)) { result.accept(null);return; }
            result.accept(subject);
        };
        UUID explicit=Identity.uuid(key);
        if (!add && explicit!=null) {
            // The UUID inside this existing membership is sufficient evidence for revocation.
            apply.accept(revoke(explicit,region.getMembers().getUniqueIds()));
            return;
        }
        Identity.verified(plugin,actor,key,match->{
            if (match!=null) {
                apply.accept(new Subject(match.uuid(),match.name()));
            } else if (explicit!=null && add) {
                Identity.knownOffline(explicit).thenAccept(known->Identity.main(plugin,()->
                        apply.accept(known?new Subject(explicit,explicit.toString()):null)));
            } else apply.accept(null);
        });
    }

    static Subject revoke(UUID explicit,Set<UUID> members) {
        return members.contains(explicit) ? new Subject(explicit,explicit.toString()) : null;
    }

    static String member(String name,UUID id) {
        return name==null || name.isBlank() ? id.toString() : name+" ("+id+")";
    }

    static String displayName(OfflinePlayer target, String fallback) {
        return target.getName()==null ? fallback : target.getName();
    }
}
