package com.twilight.claims.command.claim;

import com.twilight.claims.api.ClaimBounds;
import com.twilight.claims.api.network.NetworkClanProvider;
import com.twilight.claims.api.network.NetworkRegion;
import com.twilight.claims.config.Messages;

record NetworkListEntry(NetworkRegion personal, NetworkClanProvider.Entry clan) {
    static NetworkListEntry of(NetworkRegion claim) { return new NetworkListEntry(claim, null); }
    static NetworkListEntry of(NetworkClanProvider.Entry link) { return new NetworkListEntry(null, link); }

    String server() { return personal != null ? personal.server() : clan.server(); }
    String status() { return personal != null ? personal.status() : clan.status(); }
    boolean active() { return "ACTIVE".equals(status()); }

    Messages.Placeholder text(String actor, Messages messages) {
        ClaimBounds bounds = personal != null ? personal.state().bounds() : clan.bounds();
        String name = personal != null ? "claim_" + personal.number() : clan.name();
        String owner = personal != null ? actor : clan.ownerName();
        String worldName = personal != null ? personal.worldName() : clan.worldName();
        String statusText = active() ? "" : messages.msg("network_state_pending");
        return text -> text.replace("%id%", name).replace("%region%", name).replace("%owner%", owner)
                .replace("%area%", Long.toString(bounds.area())).replace("%server%", messages.getServerName(server()))
                .replace("%world%", messages.getWorldName(worldName)).replace("%status%", statusText)
                .replace("%x%", ClaimPresentation.centerCoordinate(bounds.minX(), bounds.maxX()))
                .replace("%z%", ClaimPresentation.centerCoordinate(bounds.minZ(), bounds.maxZ()));
    }
}
