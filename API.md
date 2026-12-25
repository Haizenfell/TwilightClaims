# TwilightClaims 2.4 API

Java 26 / Paper 26.3 and 26.4.1. The plugin exposes the ordinary `TwilightClaimsApi` and the lightweight `LinkedClaimsApi` through Bukkit ServicesManager. Compile against `com.twilight:TwilightClaims:2.4.0:api` with scope `provided`. Keep the API classes in the provider JAR. Install the full plugin JAR together with WorldEdit and WorldGuard.

```java
LinkedClaimsApi api = Bukkit.getServicesManager().load(LinkedClaimsApi.class);
```

Standalone and linked WorldGuard operations, policy registration, messages and visualization run on the server thread. The controller performs its SQL/network work asynchronously before or after these local calls. Local persistence follows the existing WorldGuard save mechanism.

## Player targets in 2.4

The commands resolve an active target through TwilightIdentity. An explicit known offline UUID can be used for trust, and removal accepts a UUID already present on the claim. Use `/trustlist` to inspect those IDs. A displayed name can change. Integrations calling the claim APIs must verify the actor, permission and intended UUID themselves before submitting an action.

## Priority, default flags and administrator overrides

The [claim settings](README.md#worldguard-priority-and-flags) apply to all creation routes. Existing API signatures are unchanged. `Claim.priority()` reports the effective region priority. `getFlag` and `getFlags` expose explicit WorldGuard values, so an unset flag can still have an inherited effect.

- Personal and linked creation use `claim.priority` and the configured state flags. Repeat linked provisioning, roster synchronization, trust, transfer and geometry changes preserve individual WorldGuard flag edits, including unset values and group restrictions. The linked controller does not need to repeat those edits.
- A conflicting `setPriority` or `setFlag` for a configured state flag raises `ClaimOperationException` with `INVALID_INPUT`. In network mode the equivalent operation returns `REJECTED` with detail `INVALID_INPUT`. Administrators can use WorldGuard directly for exceptions. Unconfigured flags remain editable through the API.
- An explicit `clearFlags` or `CLEAR_FLAGS` resets the flags to configured defaults, including removal of overrides. It preserves the boundary style and internal identity. Submit an empty flag map for `CLEAR_FLAGS`.
- Network `CREATE` uses the destination server's priority and configured flags. The host keeps other valid flags. A remote pending receipt can still show the submitted values. Read the confirmed result or use `find(id)` for the latest catalog state.
- The host imports ordinary WorldGuard flag changes during its next reconciliation pass. A change to effective stored flags or priority advances the claim revision and the owner's catalog version without changing area usage. Previously completed operation receipts keep their original result. Re-read the claim before retrying a stale request. Only matching region identity, revision, owner, ACL, bounds, parent and boundary style permit an in-place flag import. A restored older WorldGuard revision is repaired from MariaDB.
- Concurrent flag edits are merged into unrelated operations such as a resize. A conflicting flag edit, a full reset or deletion based on an outdated flag snapshot can be rejected with `CONFLICT`. Read the updated region and obtain a fresh decision before resubmitting those operations.

## Linked clan regions

A linked region is an ordinary persistent WorldGuard cuboid. Its primary owner and co-owners are WorldGuard owners; clan members and additional manually trusted players are WorldGuard members. The region ID remains `clan_<creation UUID without hyphens>`. Inspection and player lists show `displayName`, not the internal ID.

```java
record LinkedClaimDefinition(
    UUID clanId, UUID instanceId, UUID worldId, String displayName,
    UUID owner, Set<UUID> coOwners, Set<UUID> members,
    long areaBudget, BoundaryStyle style, ClaimBounds bounds) {}
```

`members` contains the full clan membership, including the owner and co-owners. The area budget is a whole number of horizontal blocks. The owner and co-owners never spend personal claim points for this region.

`BoundaryStyle` stores five canonical Minecraft block-state strings: `corner`, `edge`, `selectedCorner`, `errorCorner` and `errorEdge`. Construct it on the server thread using material names or block data, for example `new BoundaryStyle("minecraft:waxed_oxidized_copper_bulb[lit=true,powered=true]", "CINNABAR")`. Constructors accepting `Material` remain available. Air, items, and invalid properties are rejected. Native `visual.*-block` configuration entries accept the same syntax. Boundary markers are client-side block changes: `lit=true` selects the lit appearance without changing the world's lighting.

| Method | Meaning |
| --- | --- |
| `initialBounds(Player, Integer)` | Calculate and validate ordinary TClaims bounds around the player. A null radius uses `claim.min-radius`. |
| `create(definition)` | Create and save a linked region. Repeating the same identity returns the actual existing region without creating another or overwriting subsequent edits. |
| `update(definition)` | Synchronize owner, co-owners, automatic members, name, budget and style. Preserve actual WorldGuard geometry and separate manually trusted players. |
| `find(worldId, instanceId)` | Return the actual saved definition, or empty only when the loaded world's region is absent. |
| `find(ClaimKey)` | Return a linked definition for a native key; ordinary personal regions return empty. |
| `delete(worldId, instanceId)` | Save deletion. If the loaded region is already absent, flush WorldGuard state before confirming absence. A failed flush raises `SAVE_FAILED`. |
| `notifyCreated(Player, worldId, instanceId)` | Send the original `region_create` message and show the boundary. Call once after the controller confirms global creation. |
| `notifyDeleted(Player, definition)` | Send the configured clan deletion message after the controller confirms removal. The saved definition supplies the name and area. |
| `notifyFailure(Player, ClaimOperationException)` | Render a native local-operation error through the ordinary TClaims message templates. |
| `show(Player, worldId, instanceId)` | Show the native boundary in the claim's world. |
| `registerPolicy(Plugin, LinkedClaimPolicy)` | Register the one linked-region controller; returns an idempotent close handle. |

The controller reserves one global clan-region slot before `create`, stores its server/world/creation identity centrally, and releases that slot only after confirmed deletion. TClaims stores only the local WorldGuard association. A timeout or unavailable world must never be interpreted as proof that the region is absent. A lookup is an observation of loaded memory; after any uncertain save, the controller must call `delete` successfully before releasing its global slot. This also prevents a region saved to disk before an error from reappearing after restart.

`ClaimOperationException` distinguishes `WORLD_UNAVAILABLE`, `NOT_FOUND`, `CONFLICT`, `NOT_ENOUGH_POINTS`, `INVALID_BOUNDS`, `INVALID_OWNER`, `INVALID_STATE` and `SAVE_FAILED`. In particular, lookup/deletion on an unloaded world throws `WORLD_UNAVAILABLE`; it does not return empty or report successful deletion. An existing expected lifetime key with missing, malformed or conflicting linked metadata raises `INVALID_STATE`; it is never treated as confirmed absence or overwritten by create/delete.

## Native tools and authorization

The normal shovel selects and moves corners or sides. Linked regions use their own cached `areaBudget`; personal regions retain personal accounting. The inspector, `/claim info`, `/claim list`, and automatic shovel visualization use linked names and ownership. Players confirm linked deletion from `/claim list` or `/claim unclaim` with a single-use button valid for 30 seconds. The plugin checks the region snapshot, ownership and the controller's current `DELETE` policy again at confirmation. Controllers calling `delete(worldId, instanceId)` directly manage their own user interaction.

Before native resizing, deletion or trust changes, TClaims checks:

1. The player is currently an owner/co-owner in the region.
2. The external controller is enabled and registered.
3. The synchronous `LinkedClaimPolicy.allow(actor, definition, action)` accepts the operation.

The policy must use cached data and must not run SQL or network requests. Available actions are `RESIZE`, `DELETE`, `TRUST`, `UNTRUST`, and `GRANT_COOWNER`. Clan ownership/co-ownership is synchronized from clan roles through `update`; normal region transfers cannot detach a linked region from its clan.

All clan members remain automatically trusted. Native `/untrust` cannot remove that access; the controller must change clan membership. Co-owners can manually trust external players. Manual external trust is stored separately, survives roster/budget/style updates, and supports up to 512 players per linked region.

## Change events

`LinkedClaimChangedEvent` fires on the server thread only after WorldGuard successfully saved the change. It exposes:

- `getKind()`: `CREATED`, `UPDATED`, `RESIZED`, `DELETED`, or `TRUST_CHANGED`.
- `getDefinition()` and `getPreviousDefinition()`.
- `getActorId()`: the initiating native player UUID, or null for controller provisioning/synchronization.

A deletion event retains the previous definition so the controller can clear exactly that global creation identity. The controller should asynchronously save native bounds/deletion to its database. Controller metadata refreshes must not trigger an SQL echo loop. Local save failure restores the prior WorldGuard region and emits no successful event.

## Ordinary API

`TwilightClaimsApi` retains personal creation, resizing, flags, trust, points, visualizations and immutable region queries. Personal owner collections and point usage exclude linked regions. Global/spatial inspection can return both; `isOwner` and `isTrusted` recognize linked owner/member domains. Mutation through the ordinary personal API rejects linked regions: use linked provisioning or the native linked workflow instead. Personal transfers, child regions, flags and point purchases remain independent.

The former managed journal, durable receipt API, ACL leases and controller projection protocol are removed in version 2.0. This version is intended for a fresh setup.

## Network personal regions

The plugin registers `com.twilight.claims.api.network.NetworkClaimsApi` when `network.enabled` is true. During the automatic import of this server's existing personal claims, or during a database outage, a request can report unavailability. Other enrolled servers can continue serving requests while a new server joins. The public API is binary-compatible with 2.1. Call the service from any thread. Completion callbacks have no Bukkit thread affinity. Schedule player messages and world access on the main thread, and keep database waits off it.

| Method | Contract |
| --- | --- |
| `serverId()` | Stable routing ID of this node. World names and server display labels are for presentation. |
| `list(owner, offset, limit)` | Personal catalog across all enrolled nodes, in display-number order. Offset starts at zero and limit is 1–100. Each page contains the total and the owner's catalog version from the same read snapshot. Restart a multi-page traversal from zero if the version changes. |
| `find(claimId)` | Current personal catalog entry by permanent UUID, including pending states. A deleted lifetime has status `DELETED` and null state. An unknown UUID returns an empty optional. |
| `points(owner)` | Fresh total from the node with the player's ready YOV session and shared usage including reservations. An unavailable source or an offline owner completes exceptionally. |
| `cachedPoints(owner)` | Nonblocking local display snapshot. Returns empty while loading, after a disconnect, or when the usage sample expires. Always use quota enforcement on the actual write for player actions. |
| `submit(change)` | Submit an immutable request with operation UUID, change type, actor UUID, expected revision, full desired region and quota-enforcement flag. Persist both the operation UUID and the exact input in the caller when delivery must survive its own restart. |
| `operation(operationId)` | Query the original durable receipt from any enrolled node. Empty means that the reader found no committed operation at the time of the read. Read failures complete exceptionally. |

### Creating a personal region

Capture the actor, world UUID, world name and bounds on Paper's main thread. A caller targeting another server must use that server's registered world identity. Use a new lifetime UUID, expected revision zero and an empty WorldGuard ID. The store allocates the physical WG ID and personal number.

```java
NetworkClaimsApi network = Bukkit.getServicesManager().load(NetworkClaimsApi.class);
UUID owner = player.getUniqueId();
World world = player.getWorld();
ClaimBounds bounds = ClaimBounds.fullHeight(world, 20, 40, 30, 50);
RegionState state = new RegionState(bounds, Set.of(), Map.of(), 0, null, List.of());
NetworkRegion proposed = new NetworkRegion(UUID.randomUUID(), network.serverId(),
        world.getUID(), world.getName(), "", owner, 0, 0, state, "NEW");
UUID operationId = UUID.randomUUID();
NetworkChange change = new NetworkChange(operationId, ClaimChangeType.CREATE,
        owner, 0, proposed, true);
CompletionStage<NetworkResult> submission = network.submit(change);
```

`PENDING` and `RUNNING` mean that the area/number may already be held. The host checks geometry, conflicts and the cancellable event, then saves to WorldGuard. `APPLIED` confirms application. `REJECTED` carries the reason, for example `NOT_ENOUGH_POINTS`, `STALE_REVISION`, `INVALID_OWNER` or a WorldGuard validation result. A rejection recorded against an operation remains its result after an award or ownership change. Use a new operation for a new player decision. `BUSY`, `CLAIM_BUSY`, `POINTS_UNAVAILABLE` and availability failures can be retried. For `UNKNOWN`, look up the original operation or resend the identical request with the same UUID. Changing its contents yields `PAYLOAD_CONFLICT`. The result's region describes the requested target or previous region on deletion. Read `find(id)` for current authoritative state.

### Editing, style and deletion

Fetch the catalog entry once and use its revision. The SQL transaction also validates the actor against the current owner. Pass a null actor only for a privileged controller operation. Positive spending with `enforcePoints=true` needs fresh entitlement data and compares against the owner's global reservations under lock. Trusted system provisioning can explicitly pass `false`. Even then the resulting area counts toward personal usage. Clan provisioning uses the linked API and its separate budget.

```java
List<String> markers = List.of("minecraft:gold_block", "minecraft:quartz_block",
        "minecraft:emerald_block", "minecraft:redstone_block", "minecraft:blackstone");
RegionState styled = current.state().withStyle(markers);
NetworkChange update = new NetworkChange(UUID.randomUUID(), ClaimChangeType.SET_BOUNDARY_STYLE,
        current.owner(), current.revision(), current.withState(styled), true);
CompletionStage<NetworkResult> styleResult = network.submit(update);
```

For `DELETE`, bind the user's confirmation to the actor, lifetime UUID and revision captured when the prompt was shown. The example assumes the integration has just received confirmation. Keep that captured revision even if the user clicks an old button.

```java
NetworkChange deletion = new NetworkChange(operationId, ClaimChangeType.DELETE,
        actorId, confirmedRegion.revision(), confirmedRegion, true);
CompletionStage<NetworkResult> acknowledgement = network.submit(deletion);
```

| Change type | Desired state |
| --- | --- |
| `RESIZE` | Copy the current state using `withBounds`. Shrinks release their area after acknowledgement. |
| `TRANSFER_OWNER` | Use `current.withOwner(recipient)`. The recipient's slot and budget are reserved while the original owner's resources remain held. |
| `ADD_MEMBER`, `REMOVE_MEMBER` | Copy UUID members and change one entry using `withMembers`. Retain existing name and group domains. |
| `CLEAR_MEMBERS` | Supply empty UUID, name and group member sets. |
| `SET_FLAG`, `CLEAR_FLAGS` | Change one public flag, or supply an empty flag map. Values are JSON encodings of the registered WorldGuard flag's marshalled value. For a greeting, the Java value is `"\"Welcome\""`. Internal network, linked and style metadata are reserved. |
| `SET_PRIORITY`, `SET_PARENT` | Use `withPriority` or `withParent`. A parent is the permanent UUID of a personal region in the same world. Child creation uses `CREATE` with that parent in the initial state. |
| `SET_BOUNDARY_STYLE`, `RESET_BOUNDARY_STYLE` | Supply five canonical block states in corner, edge, selected corner, error corner, error edge order. Reset uses an empty list. |

Personal sync API calls that write regions in network mode report `ClaimOperationException(INVALID_STATE)`. Use the asynchronous service for network mutations. Existing local spatial queries, native visualization and the linked controller API retain their local scope. The ordinary `ClaimPreChangeEvent` and post-save `ClaimChangeEvent` run on the host. Recovery can emit `ClaimReconciledEvent` with a lifetime, operation ID and local key. Subscribers needing durable completion should consult the SQL receipt; local event delivery can be interrupted by a process crash.

### Clan integration in the network list

The optional Bukkit service `NetworkClanProvider` is implemented by the matching TwilightClans build. Its `serverId()` must agree with TwilightClaims. `findVisible(actor)` returns an optional entry containing the clan, region lifetime, revision, primary owner and display name, server, world, bounds and status. After a player confirms a specific entry, call `requestDeletion(operationId, actor, expectedEntry)`. TwilightClans rechecks the actor's current role, lifetime and revision in its own transaction and delivers the deletion to its own host. Personal SQL tables never charge clan area.
