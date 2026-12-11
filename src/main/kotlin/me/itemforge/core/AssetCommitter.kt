package me.itemforge.core

import com.hypixel.hytale.protocol.ItemBase
import com.hypixel.hytale.protocol.UpdateType
import com.hypixel.hytale.protocol.packets.assets.UpdateItems
import com.hypixel.hytale.server.core.asset.type.item.config.CraftingRecipe
import com.hypixel.hytale.server.core.asset.type.item.config.Item
import com.hypixel.hytale.server.core.universe.Universe

/**
 * Commits modified items and recipes to the engine for live sync.
 *
 * Wraps `AssetStore.loadAssets()` — the single call that handles:
 * 1. Replacing the asset in the asset map
 * 2. Firing `LoadedAssetsEvent` (CraftingPlugin rebuilds recipe registries)
 * 3. Generating `UpdateItems`/`UpdateRecipes` packets via `ItemPacketGenerator`
 * 4. Broadcasting to ALL connected players via `Universe.broadcastPacketNoCache()`
 * 5. Invalidating cached Init packets (new players get fresh data)
 *
 * ## Feedback Loop Guard
 *
 * `loadAssets()` fires `LoadedAssetsEvent` synchronously. Our `AssetLoadListener`
 * handles that event to re-apply overrides. Without a guard, this creates an
 * infinite loop:
 *
 * ```
 * commitItem() → loadAssets() → LoadedAssetsEvent → AssetLoadListener
 *   → applyOverride() → commitItem() → loadAssets() → ... (11+ cycles)
 * ```
 *
 * The [flushing] flag (per thread — see the guard section below) breaks this cycle. When true,
 * `AssetLoadListener` skips re-application because it knows the event came from our own commit.
 *
 * **Evidence**: ToO `ItemSyncCoordinator.java:481-491` discovered this the hard
 * way (11+ cycles, 1903 client warnings). Their `currentlyFlushing` flag is the
 * exact same pattern.
 *
 * ## Evidence
 *
 * - `AssetStore.java:420` (loadAssets is public)
 * - `HytaleAssetStore.java:93-122` (handleRemoveOrUpdate broadcasts automatically)
 * - `ItemPacketGenerator.java:37-48` (generates UpdateItems with AddOrUpdate)
 * - SimpleEnchantments, LifeCrops, CraftingPlugin, FunctionalTargetDummy all use loadAssets()
 * - Probe 1.4: loaded 1, failed 0, value persisted, restoration synced
 */
class AssetCommitter {

    // ── Feedback-loop guards: PER THREAD ─────────────────────────────────
    //
    // Until 2026-12 this was one shared `@Volatile var flushing`, documented "loadAssets fires
    // synchronously on the same thread — no concurrent access". That premise was false: the editor
    // (EditorRuntime.asyncExecutor), batch ops (DashboardBridge.batchExecutor), /itemforge reload
    // (the command thread) and real mod reloads (world thread) all commit, from DIFFERENT threads.
    // With one shared flag, a commit on thread B that overlapped one on thread A saw `flushing`
    // true and RETURNED SILENTLY — config said "changed", the game never loaded it until restart
    // (review finding #26) — and a real mod reload on the world thread skipped re-applying our
    // overrides (AssetLoadListener read the other thread's flag).
    //
    // Everything the guard protects happens on ONE call stack: our loadAssets() fires
    // LoadedAssetsEvent synchronously on the calling thread. So a ThreadLocal keeps every
    // protection and drops every false positive. No cross-thread lock is added on purpose: a
    // world-thread mod reload holds the engine's load path while its event reaches us; if we then
    // waited on a lock held by a worker that is itself inside loadAssets, the two could deadlock.
    // Concurrent loadAssets from different threads is the engine's normal case (every plugin does it).

    private val inItemCommit: ThreadLocal<Boolean> = ThreadLocal.withInitial { false }
    private val inRecipeCommit: ThreadLocal<Boolean> = ThreadLocal.withInitial { false }

    /**
     * True while THIS thread is inside one of our item commits. AssetLoadListener skips override
     * re-application in that case, because the LoadedAssetsEvent came from our own commit.
     */
    val flushing: Boolean
        get() = inItemCommit.get()

    /**
     * True while THIS thread is inside one of our recipe commits/removals. The recipe listener
     * skips in that case (the recipe being loaded IS our override).
     *
     * Deliberately separate from [flushing]: when we commit an ITEM, the engine's
     * `CraftingPlugin.onItemAssetLoad` regenerates that item's generated recipes and loads them
     * on this same thread, inside our item commit. Those are NOT ours and must be overridden
     * again (review finding #13), so the recipe listener must not treat an item commit as its own.
     */
    val committingRecipes: Boolean
        get() = inRecipeCommit.get()

    /**
     * Single worker for work that must run AFTER the engine finishes the load in progress —
     * today: re-applying recipe overrides the engine just regenerated over (#13). Running it here
     * instead of inside the event avoids starting a second CraftingRecipe load from within the
     * first one's event dispatch.
     */
    val deferredExecutor: java.util.concurrent.ExecutorService =
        java.util.concurrent.Executors.newSingleThreadExecutor { r ->
            Thread(r, "ItemForge-commit").apply { isDaemon = true }
        }

    /** Stops [deferredExecutor]. Called from plugin shutdown. */
    fun shutdown() {
        deferredExecutor.shutdownNow()
    }

    private inline fun guardedItems(block: () -> Unit) {
        inItemCommit.set(true)
        try { block() } finally { inItemCommit.set(false) }
    }

    private inline fun guardedRecipes(block: () -> Unit) {
        inRecipeCommit.set(true)
        try { block() } finally { inRecipeCommit.set(false) }
    }

    /**
     * Commits a single modified item to the engine.
     *
     * After this call, all connected players will see the updated item stats
     * in their tooltips, equipment, and inventory.
     *
     * @param item The modified Item object
     */
    fun commitItem(item: Item) {
        if (flushing) return // re-entry from our own event on this thread — feedback loop

        guardedItems {
            Item.getAssetStore().loadAssets(PACK_KEY, listOf(item))
        }

        // Corrected weapon tooltip re-broadcast (see broadcastWeaponTooltipCorrection KDoc)
        broadcastWeaponTooltipCorrection(listOf(item))
    }

    /**
     * Commits multiple modified items in a single loadAssets call.
     *
     * More efficient than calling [commitItem] in a loop — generates one
     * UpdateItems packet containing all changes instead of N separate packets.
     * The engine batches them into a single broadcast.
     *
     * @param items The modified Item objects
     */
    fun commitItems(items: List<Item>) {
        if (items.isEmpty()) return
        if (flushing) return

        guardedItems {
            Item.getAssetStore().loadAssets(PACK_KEY, items)
        }

        // Corrected weapon tooltip re-broadcast (see broadcastWeaponTooltipCorrection KDoc)
        broadcastWeaponTooltipCorrection(items)
    }

    /**
     * Commits a single modified recipe to the engine.
     *
     * After this call, crafting benches will reflect the updated recipe
     * (inputs, quantities, time, etc.) for all connected players.
     *
     * @param recipe The modified CraftingRecipe object
     */
    fun commitRecipe(recipe: CraftingRecipe) {
        if (committingRecipes) return

        guardedRecipes {
            CraftingRecipe.getAssetStore().loadAssets(PACK_KEY, listOf(recipe))
        }
    }

    /**
     * Commits multiple modified recipes in a single loadAssets call.
     *
     * @param recipes The modified CraftingRecipe objects
     */
    fun commitRecipes(recipes: List<CraftingRecipe>) {
        if (recipes.isEmpty()) return
        if (committingRecipes) return

        guardedRecipes {
            CraftingRecipe.getAssetStore().loadAssets(PACK_KEY, recipes)
        }
    }

    /**
     * Removes a recipe from the engine and broadcasts the removal to all players.
     *
     * Used to delete a recipe ItemForge created (an item that had no recipe of its own — see
     * [me.itemforge.core.RecipeOverrideEngine.deleteRecipe]). `removeAssets` drops the asset
     * from the map and emits an `UpdateRecipes` Remove packet so crafting menus update live.
     *
     * Scoped to [PACK_KEY] (`all = false`) — the same pack created recipes are committed under
     * — so this never touches recipes loaded from other packs. The [flushing] guard mirrors
     * [commitRecipe]: removal fires `RemovedAssetsEvent`, and the guard keeps any listener that
     * reacts by re-committing from looping back into us.
     *
     * @param recipeId The recipe ID to remove
     */
    fun removeRecipe(recipeId: String) {
        if (committingRecipes) return

        guardedRecipes {
            CraftingRecipe.getAssetStore().removeAssets(
                PACK_KEY,
                false,
                setOf(recipeId),
                com.hypixel.hytale.assetstore.AssetUpdateQuery.DEFAULT
            )
        }
    }

    // ── Weapon Tooltip Correction ──────────────────────────────────────

    /**
     * Sends a corrected UpdateItems packet for weapon items after loadAssets.
     *
     * **Why this is needed:**
     *
     * `DamageBreakdown` is a `transient` field on `ItemWeapon` — not part of the
     * codec, not encoded/decoded. It's computed by `ItemModule.computeWeaponData()`
     * which runs on `LoadedAssetsEvent`. But `AssetStore.loadAssets()` broadcasts
     * the `UpdateItems` packet (line 859) **before** firing `LoadedAssetsEvent`
     * (line 870). So the first broadcast has null `DamageBreakdown` → client
     * tooltip shows no "Damage Data" section.
     *
     * After `loadAssets()` returns, events have fired synchronously and
     * `computeWeaponData` has populated `DamageBreakdown` + invalidated the
     * packet cache. This method sends a second corrected packet where
     * `item.toPacket()` now includes the weapon tooltip data.
     *
     * The double-packet is imperceptible to clients (processed sequentially,
     * second overwrites first within the same network tick).
     *
     * @param items The items that were just committed via loadAssets
     */
    fun broadcastWeaponTooltipCorrection(items: List<Item>) {
        val weapons = items.filter { it.weapon != null }
        if (weapons.isEmpty()) return

        val packet = UpdateItems()
        packet.type = UpdateType.AddOrUpdate
        val itemMap = HashMap<String, ItemBase>()
        for (item in weapons) {
            itemMap[item.id] = item.toPacket()
        }
        packet.items = itemMap
        Universe.get().broadcastPacketNoCache(packet)
    }

    companion object {
        /**
         * Pack key used for all ItemForge commits.
         *
         * The pack key identifies the source of the loaded assets in the asset map.
         * Using a unique key lets other systems distinguish ItemForge-loaded assets
         * from mod-loaded ones.
         */
        const val PACK_KEY = "ItemForge:overrides"
    }
}
