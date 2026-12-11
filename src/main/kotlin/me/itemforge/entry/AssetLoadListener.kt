package me.itemforge.entry

import com.google.gson.JsonObject
import com.hypixel.hytale.assetstore.event.LoadedAssetsEvent
import com.hypixel.hytale.assetstore.map.DefaultAssetMap
import com.hypixel.hytale.logger.HytaleLogger
import com.hypixel.hytale.server.core.asset.type.item.config.CraftingRecipe
import com.hypixel.hytale.server.core.asset.type.item.config.Item
import me.itemforge.config.ConfigManager
import me.itemforge.core.AssetCommitter
import me.itemforge.core.OriginalsCache
import me.itemforge.core.OverrideEngine
import me.itemforge.core.RecipeOverrideEngine
import me.itemforge.metadata.MaterialIndex
import me.itemforge.metadata.ModSourceTracker
import me.itemforge.metadata.TagCache
import org.bson.BsonDocument

/**
 * Handles LoadedAssetsEvent<Item> — applies saved overrides and rebuilds
 * metadata caches when items are loaded or reloaded.
 *
 * ## Registration (in plugin setup())
 *
 * ```kotlin
 * eventRegistry.register(
 *     LoadedAssetsEvent::class.java,
 *     Item::class.java,
 *     assetLoadListener::onItemsLoaded
 * )
 * ```
 *
 * Evidence: CraftingPlugin.java:141-144 uses this exact pattern.
 *
 * ## Call Sequence
 *
 * This is called by the Hytale engine when:
 * 1. Server starts — all items loaded from mod JSON files (isInitial = true)
 * 2. A mod reloads — items from that mod are re-loaded (isInitial = false)
 * 3. ItemForge commits — loadAssets() fires LoadedAssetsEvent (isInitial = false)
 *
 * For case 3, the [AssetCommitter.flushing] guard prevents re-application.
 *
 * ## Override Application Order
 *
 * ```
 * 1. Skip if committer.flushing (our own commit — don't re-apply)
 * 2. Rebuild metadata (ModSourceTracker, TagCache) for loaded items
 * 3. For each loaded item with a saved override:
 *    a. Capture original values (OriginalsCache) — BEFORE override
 *    b. Apply override (OverrideEngine)
 * 4. Batch commit all overridden items
 * ```
 */
class AssetLoadListener(
    private val configManager: ConfigManager,
    private val overrideEngine: OverrideEngine,
    private val originalsCache: OriginalsCache,
    private val committer: AssetCommitter,
    private val modSourceTracker: ModSourceTracker,
    private val tagCache: TagCache,
    private val logger: HytaleLogger? = null,
    /** Nullable — set after dashboard bridge is created (startup order). */
    var dashboardBridge: me.itemforge.vuetale.DashboardBridge? = null,
    /** Nullable — set after material index is created. Invalidated on asset reload. */
    var materialIndex: MaterialIndex? = null,
    /** Re-applies recipe overrides the engine regenerated over (see [onRecipesLoaded]). */
    var recipeOverrideEngine: RecipeOverrideEngine? = null,
    /** Rebuilt after runtime recipe loads (see [onRecipesLoaded]). */
    var benchRegistry: me.itemforge.metadata.BenchRegistry? = null
) {

    /**
     * Handles LoadedAssetsEvent for Item assets.
     *
     * This is the Consumer<LoadedAssetsEvent> registered with the event system.
     * The event provides the newly loaded items via [LoadedAssetsEvent.getLoadedAssets].
     *
     * @param event The loaded assets event containing newly loaded/reloaded items
     */
    fun onItemsLoaded(event: LoadedAssetsEvent<String, Item, DefaultAssetMap<String, Item>>) {
        // Skip if this is our own commit (feedback loop guard)
        if (committer.flushing) return

        val loadedItems = event.loadedAssets
        if (loadedItems.isEmpty()) return

        var overridesApplied = 0
        val modifiedItems = mutableListOf<Item>()

        for ((itemId, item) in loadedItems) {
            // Rebuild metadata for this item
            val packKey = try {
                event.assetMap.getAssetPack(itemId)
            } catch (_: Exception) { null }
            modSourceTracker.track(itemId, packKey)
            tagCache.index(itemId, item)

            // Apply saved override if one exists
            if (configManager.hasItemOverride(itemId)) {
                val overrideJson = configManager.itemOverrides.getOverride(itemId) ?: continue

                // Capture originals BEFORE applying override
                originalsCache.capture(itemId, item)

                // Convert Gson JsonObject to BSON for the override engine
                val overrideBson = jsonObjectToBson(overrideJson) ?: continue

                if (overrideEngine.applyWithoutSync(itemId, overrideBson)) {
                    // Re-fetch from asset map — Path B may have replaced the object
                    Item.getAssetMap().getAsset(itemId)?.let { modifiedItems.add(it) }
                    overridesApplied++
                }
            }
        }

        // Batch commit all overridden items
        if (modifiedItems.isNotEmpty()) {
            committer.commitItems(modifiedItems)
        }

        if (overridesApplied > 0) {
            logger?.atInfo()?.log("Applied %d saved override(s) on asset load", overridesApplied)
        }

        // Invalidate caches — item stats/names may have changed from asset reload
        dashboardBridge?.invalidateCache()
        materialIndex?.invalidate()
    }

    /**
     * Handles LoadedAssetsEvent for CraftingRecipe assets: re-applies our recipe overrides when
     * someone else loads over them (review finding #13).
     *
     * ## Why this exists
     * On every `LoadedAssetsEvent<Item>` the engine's `CraftingPlugin.onItemAssetLoad` (0.8.0,
     * CraftingPlugin.java:159-182) regenerates each loaded item's GENERATED recipes
     * (`<Item>_Recipe_Generated_N`) and `loadAssets` them under `DEFAULT_PACK_KEY`, replacing
     * whatever was live — including our override. Every item save, batch op, `/itemforge reload`
     * or mod reload of that item therefore silently reverted an edited generated recipe until
     * restart. A mod reload of recipe files does the same to any recipe.
     *
     * ## How
     * - Skip the boot load (`isInitial`): `applySavedRecipeOverrides` covers startup.
     * - Skip loads that ARE our recipe commit ([AssetCommitter.committingRecipes], per thread).
     *   An ITEM commit does not count: the regeneration happens inside it, on the same thread.
     * - Re-apply on [AssetCommitter.deferredExecutor], i.e. after this load returns, never by
     *   starting a second CraftingRecipe load from inside this one's event dispatch.
     */
    fun onRecipesLoaded(
        event: LoadedAssetsEvent<String, CraftingRecipe, DefaultAssetMap<String, CraftingRecipe>>
    ) {
        if (event.isInitial) return
        if (committer.committingRecipes) return

        // A runtime recipe load can bring a bench no recipe used before (a mod reload): rebuild
        // the bench dropdown's registry off this thread (finding #37). Cheap, swap-published.
        benchRegistry?.let { registry -> committer.deferredExecutor.execute { registry.init() } }

        val engine = recipeOverrideEngine ?: return

        val store = configManager.recipeOverrides
        val ids = event.loadedAssets.keys.filter { store.hasOverride(it) }
        if (ids.isEmpty()) return

        committer.deferredExecutor.execute {
            var reapplied = 0
            for (recipeId in ids) {
                // Re-read at run time: the override may have been reset in the meantime.
                val json = store.getOverride(recipeId) ?: continue
                val bson = jsonObjectToBson(json) ?: continue
                if (engine.applyAndSync(recipeId, bson)) reapplied++
            }
            if (reapplied > 0) {
                logger?.atInfo()?.log(
                    "Re-applied %d recipe override(s) the engine had reloaded over", reapplied
                )
            }
        }
    }

    // ── Conversion ──────────────────────────────────────────────────────

    /**
     * Converts a Gson JsonObject to a MongoDB BsonDocument.
     *
     * Uses BsonDocument.parse() — confirmed available in Hytale runtime
     * (used by TrailOfOrbis GearStashRepository, MapStashRepository).
     */
    private fun jsonObjectToBson(json: JsonObject): BsonDocument? {
        return try {
            BsonDocument.parse(json.toString())
        } catch (e: Exception) {
            logger?.atWarning()?.log("Failed to convert override JSON to BSON: %s", e.message)
            null
        }
    }
}
