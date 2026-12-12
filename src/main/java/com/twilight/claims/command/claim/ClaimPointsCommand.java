package com.twilight.claims.command.claim;

import com.twilight.claims.api.ClaimPoints;
import com.twilight.claims.api.network.NetworkPage;
import com.twilight.claims.config.Messages;
import com.twilight.claims.manager.ClaimManager;
import com.twilight.claims.wg.ClaimIdentity;
import com.twilight.claims.wg.WGHook;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import org.bukkit.entity.Player;

public class ClaimPointsCommand {
    private static final int PAGE_SIZE = 10;
    private final Messages msg;
    private final ClaimManager claim;
    private final WGHook wg;

    public ClaimPointsCommand(Messages msg, ClaimManager claim, WGHook wg) {
        this.msg = msg;
        this.claim = claim;
        this.wg = wg;
    }

    public void execute(Player player) {
        execute(player, 1);
    }

    public void execute(Player player, int page) {
        var network = NetworkClaimUi.service();
        if (network != null) {
            if (page < 1 || (long) (page - 1) * PAGE_SIZE > Integer.MAX_VALUE) {
                msg.send(player, "network_points_usage", s -> s);
                return;
            }
            var owner = player.getUniqueId();
            var result = network.points(owner).thenCombine(network.list(owner, (page - 1) * PAGE_SIZE, PAGE_SIZE), Summary::new);
            NetworkClaimUi.reply(player, msg, result, summary -> renderNetwork(player, page, summary));
            return;
        }
        claim.refresh(player);
        var snapshot = claim.getSnapshot(player);
        header(player, new ClaimPoints(snapshot.used(), snapshot.total(), snapshot.purchased(), snapshot.hoursPlayed(), snapshot.perHour()));
        int index = 0;
        for (var region : wg.getRegionsOwnedBy(player)) {
            String ordinal = Integer.toString(++index);
            msg.send(player, "claim_points_entry", text -> text.replace("%index%", ordinal)
                    .replace("%area%", Long.toString(wg.getArea(region))).replace("%id%", ClaimIdentity.displayName(region))
                    .replace("%owner%", player.getName()));
        }
    }

    private record Summary(ClaimPoints points, NetworkPage page) {}

    private void renderNetwork(Player player, int index, Summary summary) {
        long pages = Math.max(1L, 1L + (summary.page().total() - 1L) / PAGE_SIZE);
        if (index > pages) {
            msg.send(player, "claim_list_page_missing", s -> s.replace("%pages%", Long.toString(pages)));
            return;
        }
        header(player, summary.points());
        int offset = (index - 1) * PAGE_SIZE;
        for (var region : summary.page().regions()) {
            var labels = NetworkListEntry.of(region).text(player.getName(), msg);
            String ordinal = Integer.toString(++offset);
            msg.send(player, "network_points_entry", s -> labels.apply(s.replace("%index%", ordinal)));
        }
        if (pages == 1) return;
        Messages.Placeholder labels = s -> s.replace("%page%", Integer.toString(index)).replace("%pages%", Long.toString(pages));
        Component navigation = Component.empty();
        if (index > 1) navigation = msg.component("claim_list_previous", labels)
                .clickEvent(ClickEvent.runCommand("/claim points " + (index - 1)));
        if (index < pages) navigation = navigation.append(Component.space()).append(msg.component("claim_list_next", labels)
                .clickEvent(ClickEvent.runCommand("/claim points " + (index + 1))));
        player.sendMessage(navigation);
    }

    private void header(Player player, ClaimPoints points) {
        msg.send(player, "claim_points_header", s -> s);
        msg.send(player, "claim_points_free", s -> s.replace("%free_points%", Long.toString(points.free())));
        msg.send(player, "claim_points_used", s -> s.replace("%points_used%", Long.toString(points.used())));
        msg.send(player, "claim_points_total", s -> s.replace("%points_total%", Long.toString(points.total())));
        msg.send(player, "claim_points_per_hour", s -> s.replace("%per_hour%", Integer.toString(points.perHour())));
        msg.send(player, "claim_points_purchased", s -> s.replace("%purchased%", Integer.toString(points.purchased())));
        msg.send(player, "claim_points_hours", s -> s.replace("%hours_points%", Long.toString(points.hoursPoints())));
    }
}
