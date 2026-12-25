# TwilightClaims 2.4.0

Use an exact current name for a new trust or give a known UUID explicitly. `/trustlist` shows UUIDs so that a previous member can be removed unambiguously after a rename. The command rechecks the owner and selected region before writing. Run `mvn install` here before rebuilding TwilightClans.

Build after `mvn install` in TwilightIdentity 1.0.0. Install the main provider JAR on every Paper server in the network. The `api` classifier is for compilation only.

WorldGuard-based personal and clan regions for Java 26 and Paper 26.3. Build both artifacts with `mvn clean install` on JDK 26. Install `target/TwilightClaims-2.3.0.jar` alongside WorldEdit 7.4.6 and WorldGuard 7.0.20. The separate `-api.jar` is for compiling integrations.

## Playing

`/claim` creates a personal region. `/claim list` shows its personal number, center, world and area. In network mode the list includes every server and its display name. Click **Remove** and confirm within 30 seconds. A remote host can finish the request after it comes back online. The number and area become available after that host confirms removal. A new claim uses the owner's first available number.

`/claim points` shows purchased points, hours, the group's rate, and used and free area. A player may own any number of claims within that budget. The shovel edits boundaries and the inspector identifies nearby regions. Linked clan regions have their own budget, names, permissions and confirmation flow.

## WorldGuard priority and flags

TwilightClaims adds missing settings to `plugins/TwilightClaims/config.yml` on upgrade. Restart the server after editing them.

```yaml
claim:
  min-radius: 5
  priority: 1
  flags:
    fire-spread: ALLOW
    pistons: ALLOW
    lava-flow: ALLOW
```

The same priority and default flags cover personal claims, child claims and linked clan claims, including API creation. The server hosting the world supplies the settings for remote requests. TwilightClaims leaves `__global__`, spawn, event areas and other technical regions alone.

Use WorldGuard state flags with `ALLOW`, `DENY` or `NONE` (no explicit value). Names accept hyphens or underscores, so `fire_spread` also works. A partial mapping uses only the listed flags. With `flags: {}` the plugin stops supplying flag defaults and keeps the configured priority. Removing a key leaves existing values alone. To remove an automatic value, use `NONE`.

Existing explicit flags and group restrictions survive the first upgrade. Later changes to defaults affect claims still following those defaults. An administrator can set or unset a flag on a single claim using its physical WorldGuard ID. For example, replace `<wg-id>` with the ID from WorldGuard.

```text
/rg flag -w world <wg-id> pistons deny
/rg flag -w world <wg-id> lava-flow
```

The first command denies piston use on that claim. The second removes the local lava flag so inherited and global rules apply. These exceptions survive restarts, resizing and clan roster changes. The priority still follows `claim.priority`. In network mode the world host records changed flags in MariaDB on reconciliation. Changing ownership, membership, geometry, parents or internal TwilightClaims flags directly in WorldGuard can block reconciliation.

For WorldGuard 7.0.20 to check `lava-flow` and fire ignition by spread, set `regions.high-frequency-flags: true` in the relevant **WorldGuard** configuration. A piston pushing across a boundary can encounter rules on both sides.

## Server setup

Standalone storage is the default. For a shared network, install the same TwilightClaims build on every node, enable YOV 6.0 with a synchronized numeric `claim_points` variable (initial value `0`), and synchronize played hours and group permissions across the network. Install the matching TwilightClans build on nodes that expose clan regions in the global list. Personal delivery uses MariaDB. Redis requirements for HuskSync or TwilightClans are determined by those plugins.

To add a server, set `network.enabled: true`, give it a unique `network.server-id`, list its local claim worlds under `network.worlds`, and point it to the network's MariaDB writer. Start that server with those worlds loaded. The node joins automatically and imports its existing TwilightClaims personal claims into the shared balance. Ownerless WorldGuard regions (including spawn and event areas) stay local. Check readiness with `/claimsnetwork status`. The existing servers keep serving players during enrollment. Optional entries in `network.server-names` give the new ID a display name.

For a network upgrade to 2.3.0, back up MariaDB and WorldGuard together and update all nodes. The first node automatically adds the nullable `twclaims_claims.flag_defaults` column (schema 5) and needs `ALTER` permission. Keep their database, server IDs, local worlds and `plugins/TwilightClaims/network-identity` files. The plugin recognizes their existing enrollment and reads the old `network.migration.worlds` setting. See the [network setup and recovery guide (Russian)](NETWORK-PLAN.md) and [default config](src/main/resources/config.yml).

Integration plugins can register linked clan regions, customize the five boundary blocks, read the global personal catalog, and submit asynchronous versioned changes. See the [API contracts and examples](API.md).
