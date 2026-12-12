# TwilightClaims

WorldGuard-based personal and clan regions for Java 26 and Paper 26.3. Build both artifacts with `mvn clean install` on JDK 26. Install `target/TwilightClaims-2.2.0.jar` alongside WorldEdit 7.4.6 and WorldGuard 7.0.20. The separate `-api.jar` is for compiling integrations.

## Playing

`/claim` creates a personal region. `/claim list` shows its personal number, center, world and area. In network mode the list includes every server and its display name. Click **Remove** and confirm within 30 seconds. A remote host can finish the request after it comes back online. The number and area become available after that host confirms removal. A new claim uses the owner's first available number.

`/claim points` shows purchased points, hours, the group's rate, and used and free area. A player may own any number of claims within that budget. The shovel edits boundaries and the inspector identifies nearby regions. Linked clan regions have their own budget, names, permissions and confirmation flow.

## Server setup

Standalone storage is the default. For a shared network, install the same TwilightClaims build on every node, enable YOV 6.0 with a synchronized numeric `claim_points` variable (initial value `0`), and synchronize played hours and group permissions across the network. Install the matching TwilightClans build on nodes that expose clan regions in the global list. Personal delivery uses MariaDB. Redis requirements for HuskSync or TwilightClans are determined by those plugins.

To add a server, set `network.enabled: true`, give it a unique `network.server-id`, list its local claim worlds under `network.worlds`, and point it to the network's MariaDB writer. Start that server with those worlds loaded. The node joins automatically and imports its existing TwilightClaims personal claims into the shared balance. Ownerless WorldGuard regions (including spawn and event areas) stay local. Check readiness with `/claimsnetwork status`. The existing servers keep serving players during enrollment. Optional entries in `network.server-names` give the new ID a display name.

When upgrading an active 2.1.0 network, upgrade the existing nodes before adding another one. Keep their database, server IDs, local worlds and `plugins/TwilightClaims/network-identity` files. The plugin recognizes their existing enrollment and reads the old `network.migration.worlds` setting. See the [network setup and recovery guide (Russian)](NETWORK-PLAN.md) and [default config](src/main/resources/config.yml).

Integration plugins can register linked clan regions, customize the five boundary blocks, read the global personal catalog, and submit asynchronous versioned changes. See the [API contracts and examples](API.md).
