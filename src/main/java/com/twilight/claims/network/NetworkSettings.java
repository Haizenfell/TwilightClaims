package com.twilight.claims.network;

import org.bukkit.configuration.ConfigurationSection;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

record NetworkSettings(String server, Set<String> worlds, String url,
                       String user, String password, int poolSize, int acquireTimeout, int queryTimeout,
                       int threads, int queueCapacity, int pollMillis, int batchSize, int leaseSeconds,
                       int reconcileSeconds) {
    static NetworkSettings read(ConfigurationSection c) {
        String server = c.getString("server-id", "").strip();
        String worldsKey = c.contains("migration.worlds", true) && !c.contains("worlds", true)
                ? "migration.worlds" : "worlds";
        Set<String> worlds = names(c.getStringList(worldsKey));
        if (!server.matches("[a-zA-Z0-9_-]{1,128}") || worlds.isEmpty()) {
            throw new IllegalArgumentException("Configure a unique network.server-id and at least one local network.worlds entry");
        }
        String url = c.getString("database.url", "");
        String user = c.getString("database.username", "").strip();
        if (!url.startsWith("jdbc:mariadb://") || user.isEmpty()) throw new IllegalArgumentException("Invalid network.database.url or username");
        String variable = c.getString("database.password-env", "").strip();
        String password = variable.isEmpty() ? null : System.getenv(variable);
        if (password == null || password.isEmpty()) password = c.getString("database.password", "");
        int threads = number(c, "workers.threads", 1, 64);
        int pool = number(c, "database.pool-size", 2, 96);
        return new NetworkSettings(server, worlds, url, user, password, pool,
                number(c,"database.acquire-timeout-ms",250,60_000), number(c,"database.query-timeout-seconds",1,60),
                threads, number(c,"workers.queue-capacity",1,8192), number(c,"delivery.poll-interval-ms",50,10_000),
                number(c,"delivery.batch-size",1,256), number(c,"delivery.lease-seconds",10,600),
                number(c,"delivery.reconcile-interval-seconds",1,3600));
    }

    private static Set<String> names(List<String> values) {
        Set<String> result = new HashSet<>();
        for (String name : values) {
            if (name.isBlank() || !name.equals(name.strip()) || !result.add(name))
                throw new IllegalArgumentException("Manifest names must be nonempty and unique");
        }
        return Set.copyOf(result);
    }

    private static int number(ConfigurationSection c, String key, int min, int max) {
        int value = c.getInt(key);
        if (value < min || value > max) throw new IllegalArgumentException("network." + key + " must be " + min + ".." + max);
        return value;
    }
    @Override public String toString() { return "NetworkSettings[" + server + "]"; }
}
