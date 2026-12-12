package com.twilight.claims.network;

import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import yov.api.YOVApi;

final class YovBudget {
    static int purchased(Player player) {
        if (!Bukkit.getPluginManager().isPluginEnabled("YourOwnVariables")) throw new IllegalStateException("YOV_UNAVAILABLE");
        YOVApi api = Bukkit.getServicesManager().load(YOVApi.class);
        if (api == null || !api.isPlayerReady(player.getUniqueId())) throw new IllegalStateException("YOV_NOT_READY");
        String raw = api.getVariable(player.getUniqueId(), "claim_points");
        try {
            if (raw==null) throw new NumberFormatException();
            java.math.BigDecimal value = new java.math.BigDecimal(raw.strip());
            return value.max(java.math.BigDecimal.ZERO).min(java.math.BigDecimal.valueOf(Integer.MAX_VALUE)).intValue();
        } catch (NumberFormatException e) { throw new IllegalStateException("INVALID_CLAIM_POINTS"); }
    }
}
