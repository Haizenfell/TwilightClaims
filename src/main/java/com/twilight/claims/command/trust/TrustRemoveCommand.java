package com.twilight.claims.command.trust;

import com.twilight.claims.config.Messages;
import com.twilight.claims.TwilightClaims;
import com.twilight.claims.api.ClaimKey;
import com.twilight.claims.command.claim.NetworkClaimUi;
import com.twilight.claims.api.ClaimOperationException;
import com.twilight.claims.wg.ClaimIdentity;
import com.twilight.claims.wg.WGHook;
import com.sk89q.worldguard.protection.regions.ProtectedRegion;
import org.bukkit.entity.Player;

public class TrustRemoveCommand {

    private final Messages msg;
    private final WGHook wg;

    public TrustRemoveCommand(Messages msg, WGHook wg) {
        this.msg = msg;
        this.wg = wg;
    }

    public void execute(Player player, ProtectedRegion region, String targetName) {
        if (!wg.isOwner(player, region)) {
            msg.send(player, "not_owner", text -> text);
            return;
        }
        TrustTargetResolver.find(player, region, wg, targetName, false,
                target -> apply(player, region, targetName, target));
    }

    private void apply(Player player, ProtectedRegion region, String targetName, TrustTargetResolver.Subject target) {
        if (target == null) {
            msg.send(player, "trust_not_found", x -> x.replace("%player%", targetName));
            return;
        }

        String displayName = target.display();
        var linked=com.twilight.claims.linked.LinkedRegions.definition(region).orElse(null);
        if(linked!=null&&linked.members().contains(target.id())){
            msg.send(player,"trust_automatic_member",text->text.replace("%player%",displayName));
            return;
        }
        if (!region.getMembers().contains(target.id())) {
            msg.send(player, "trust_not_in_list", x -> x.replace("%player%", displayName));
            return;
        }

        try {
            ClaimKey key=new ClaimKey(player.getWorld().getUID(),region.getId());
            if(com.twilight.claims.linked.LinkedRegions.isLinked(region))TwilightClaims.getInstance().getLinkedApi().trust(player,key,target.id(),false);
            else if (NetworkClaimUi.service() != null) {
                NetworkClaimUi.trust(player, msg, key, target.id(), false, changed ->
                        msg.send(player, "trust_remove", x -> x.replace("%player%", displayName)
                                .replace("%region%", "claim_" + changed.number()).replace("%owner%", player.getName())));
                return;
            }
            else TwilightClaims.getInstance().getApi().removeMember(key,target.id());
        } catch (ClaimOperationException exception) {
            msg.send(player, exception.getReason() == ClaimOperationException.Reason.CANCELLED
                    ? "claim_action_cancelled" : "region_save_failed", text -> text);
            return;
        }

        msg.send(player, "trust_remove",
                x -> x.replace("%player%", displayName)
                        .replace("%region%", ClaimIdentity.displayName(region))
                        .replace("%owner%", TrustTargetResolver.displayName(player, "Unknown")));
    }
}
