package com.twilight.claims.command.trust;

import com.twilight.claims.config.Messages;
import com.twilight.claims.TwilightClaims;
import com.twilight.claims.api.ClaimKey;
import com.twilight.claims.command.claim.NetworkClaimUi;
import com.twilight.claims.api.ClaimOperationException;
import com.twilight.claims.wg.ClaimIdentity;
import com.twilight.claims.wg.WGHook;
import com.sk89q.worldguard.protection.regions.ProtectedRegion;
import org.bukkit.OfflinePlayer;
import org.bukkit.entity.Player;

public class TrustAddCommand {

    private final Messages msg;
    private final WGHook wg;

    public TrustAddCommand(Messages msg, WGHook wg) {
        this.msg = msg;
        this.wg = wg;
    }

    public void execute(Player player, ProtectedRegion region, String targetName) {
        if (!wg.isOwner(player, region)) {
            msg.send(player, "not_owner", text -> text);
            return;
        }
        OfflinePlayer target = TrustTargetResolver.find(targetName);

        if (target == null) {
            msg.send(player, "trust_not_found", x -> x.replace("%player%", targetName));
            return;
        }

        String displayName = TrustTargetResolver.displayName(target, targetName);
        if (region.getMembers().contains(target.getUniqueId()) || region.getOwners().contains(target.getUniqueId())) {
            msg.send(player, "trust_already", x -> x.replace("%player%", displayName));
            return;
        }

        try {
            ClaimKey key=new ClaimKey(player.getWorld().getUID(),region.getId());
            if(com.twilight.claims.linked.LinkedRegions.isLinked(region))TwilightClaims.getInstance().getLinkedApi().trust(player,key,target.getUniqueId(),true);
            else if (NetworkClaimUi.service() != null) {
                NetworkClaimUi.trust(player, msg, key, target.getUniqueId(), true, changed ->
                        msg.send(player, "trust_add", x -> x.replace("%player%", displayName)
                                .replace("%region%", "claim_" + changed.number()).replace("%owner%", player.getName())));
                return;
            }
            else TwilightClaims.getInstance().getApi().addMember(key,target.getUniqueId());
        } catch (ClaimOperationException exception) {
            msg.send(player, exception.getReason() == ClaimOperationException.Reason.CANCELLED
                    ? "claim_action_cancelled" : "region_save_failed", text -> text);
            return;
        }

        msg.send(player, "trust_add",
                x -> x.replace("%player%", displayName)
                        .replace("%region%", ClaimIdentity.displayName(region))
                        .replace("%owner%", TrustTargetResolver.displayName(player, "Unknown")));
    }
}
