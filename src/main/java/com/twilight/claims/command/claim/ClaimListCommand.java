package com.twilight.claims.command.claim;

import com.twilight.claims.TwilightClaims;
import com.twilight.claims.config.Messages;
import com.twilight.claims.api.network.NetworkClanProvider;
import com.twilight.claims.api.network.NetworkPage;
import com.twilight.claims.linked.LinkedRegions;
import org.bukkit.Bukkit;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import com.twilight.claims.wg.WGHook;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.event.HoverEvent;
import org.bukkit.entity.Player;

import java.util.List;

public class ClaimListCommand {
    private static final int PAGE_SIZE = 10;
    private final Messages msg;
    private final WGHook wg;
    private final ClaimDeletionService deletions;

    public ClaimListCommand(Messages msg, WGHook wg, ClaimDeletionService deletions) {
        this.msg = msg;
        this.wg = wg;
        this.deletions = deletions;
    }

    public void execute(Player player) {
        execute(player, 1);
    }

    public void execute(Player player, String[] args) {
        if (args.length == 1) {
            execute(player);
            return;
        }
        try {
            if (args.length != 2 || !args[1].matches("[0-9]+")) throw new NumberFormatException();
            execute(player, Integer.parseInt(args[1]));
        } catch (NumberFormatException ex) {
            msg.send(player, "claim_list_usage", text -> text);
        }
    }

    public void execute(Player player, int page) {
        if (page <= 0) {
            msg.send(player, "claim_list_usage", text -> text);
            return;
        }
        if (NetworkClaimUi.service() != null) {
            showNetwork(player, page);
            return;
        }
        List<WGHook.ClaimRef> list = wg.getDisplayedOwnedClaims(player);
        if (list.isEmpty()) {
            msg.send(player, "claim_list_empty", text -> text);
            return;
        }
        int pages = (list.size() - 1) / PAGE_SIZE + 1;
        if (page > pages) {
            msg.send(player, "claim_list_page_missing", text -> text.replace("%pages%", String.valueOf(pages)));
            return;
        }
        var pagination = (Messages.Placeholder) text -> text.replace("%page%", String.valueOf(page))
                .replace("%pages%", String.valueOf(pages)).replace("%owner%", player.getName());
        player.sendMessage(msg.component("claim_list_header", pagination));
        int start = (page - 1) * PAGE_SIZE;
        for (WGHook.ClaimRef ref : list.subList(start, Math.min(list.size(), start + PAGE_SIZE))) {
            var placeholders = ClaimPresentation.placeholders(player, ref, wg, msg);
            Component line = msg.component("claim_list_entry", placeholders);
            if (deletions.mayRequest(player, ref.region())) {
                String token = deletions.createRequest(player, ref);
                line = appendRemove(line, token, placeholders);
            }
            player.sendMessage(line);
        }
        navigation(player, page, pages, pagination);
    }

    private record ClanPage(Optional<NetworkClanProvider.Entry> entry, boolean unavailable) {}
    private record Directory(NetworkPage personal, ClanPage clan) {}

    private void showNetwork(Player player, int page) {
        var network = NetworkClaimUi.service();
        boolean personalAccess = player.hasPermission("twilight.claim.command.claim");
        long start = ((long) page - 1L) * PAGE_SIZE;
        if (start > Integer.MAX_VALUE) {
            msg.send(player, "claim_list_usage", s -> s);
            return;
        }
        NetworkClanProvider provider = Bukkit.getServicesManager().load(NetworkClanProvider.class);
        var localClans = provider == null && TwilightClaims.getInstance().getLinkedApi().hasController() ? wg.getDisplayedOwnedClaims(player).stream()
                .filter(ref -> LinkedRegions.isLinked(ref.region())).toList() : List.<WGHook.ClaimRef>of();
        CompletionStage<ClanPage> clan;
        if (provider == null) clan = CompletableFuture.completedFuture(new ClanPage(Optional.empty(), false));
        else if (!network.serverId().equals(provider.serverId())) clan = CompletableFuture.completedFuture(new ClanPage(Optional.empty(), true));
        else clan = provider.findVisible(player.getUniqueId()).handle((entry, error) ->
                new ClanPage(error == null ? entry : Optional.empty(), error != null));
        var personal = personalAccess ? network.list(player.getUniqueId(), (int) start, PAGE_SIZE).exceptionally(error -> null)
                : CompletableFuture.completedFuture(new NetworkPage(List.of(), 0L, 0L));
        NetworkClaimUi.reply(player, msg, personal.thenCombine(clan, Directory::new), directory -> {
            var linked = directory.clan().entry();
            if (directory.clan().unavailable()) msg.send(player, "network_clan_unavailable", s -> s);
            boolean personalUnavailable = directory.personal() == null;
            if (personalUnavailable) msg.send(player, "network_unavailable", s -> s);
            long personalCount = personalUnavailable ? 0L : directory.personal().total();
            long count = personalCount + localClans.size() + (linked.isPresent() ? 1 : 0);
            if (count == 0) {
                if (!directory.clan().unavailable() && !personalUnavailable)
                    msg.send(player, personalAccess ? "claim_list_empty" : "no_permission", s -> s);
                return;
            }
            long pages = 1L + (count - 1L) / PAGE_SIZE;
            if (page > pages) {
                msg.send(player, "claim_list_page_missing", s -> s.replace("%pages%", Long.toString(pages)));
                return;
            }
            Messages.Placeholder header = s -> s.replace("%page%", Integer.toString(page))
                    .replace("%pages%", Long.toString(pages)).replace("%owner%", player.getName());
            player.sendMessage(msg.component("claim_list_header", header));
            if (!personalUnavailable) {
                for (var region : directory.personal().regions()) sendNetwork(player, NetworkListEntry.of(region));
            }
            for (long index = Math.max(start, personalCount); index < Math.min(count, start + PAGE_SIZE); index++) {
                if (linked.isPresent()) sendNetwork(player, NetworkListEntry.of(linked.get()));
                else {
                    var ref = localClans.get((int)(index - personalCount));
                    var text = ClaimPresentation.placeholders(player, ref, wg, msg);
                    Messages.Placeholder labels = s -> text.apply(s.replace("%server%", msg.getServerName(network.serverId())).replace("%status%", ""));
                    Component line = msg.component("network_list_entry", labels);
                    if (deletions.mayRequest(player, ref.region())) line = appendRemove(line, deletions.createRequest(player, ref), labels);
                    player.sendMessage(line);
                }
            }
            navigation(player, page, pages, header);
        });
    }

    private void sendNetwork(Player player, NetworkListEntry entry) {
        var labels = entry.text(player.getName(), msg);
        var line = msg.component("network_list_entry", labels);
        if (entry.active() && (entry.clan() != null || player.hasPermission("twilight.claim.command.unclaim"))) {
            line = appendRemove(line, deletions.createRequest(player, entry), labels);
        }
        player.sendMessage(line);
    }

    private Component appendRemove(Component line, String token, Messages.Placeholder labels) {
        return line.append(Component.space()).append(msg.component("claim_list_remove", labels)
                .clickEvent(ClickEvent.runCommand("/claim unclaim " + token))
                .hoverEvent(HoverEvent.showText(msg.component("claim_list_remove_hover", labels))));
    }

    private void navigation(Player player, int page, long pages, Messages.Placeholder pagination) {
        Component navigation = Component.empty();
        if (page > 1) {
            navigation = msg.component("claim_list_previous", pagination)
                    .clickEvent(ClickEvent.runCommand("/claim list " + (page - 1)));
        }
        if (page < pages) {
            if (page > 1) navigation = navigation.append(Component.space());
            navigation = navigation.append(msg.component("claim_list_next", pagination)
                    .clickEvent(ClickEvent.runCommand("/claim list " + (page + 1))));
        }
        if (pages > 1) player.sendMessage(navigation);
    }
}
