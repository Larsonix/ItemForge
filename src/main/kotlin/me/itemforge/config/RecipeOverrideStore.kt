package me.itemforge.config

import com.google.gson.Gson
import com.google.gson.GsonBuilder
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import me.itemforge.config.migration.MigrationResult
import me.itemforge.config.migration.MigrationRunner
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import com.hypixel.hytale.logger.HytaleLogger

/**
 * Persistent storage for recipe overrides.
 *
 * Same architecture as [ItemOverrideStore] — nullable overlay pattern,
 * Gson+JSON, debounced atomic writes, schema validation, migration support.
 * See ItemOverrideStore for detailed documentation of the shared patterns.
 *
 * ## Recipe-Specific Design (CONFIG_VERSIONING.md §3.3)
 *
 * Recipe input overrides use **full list replacement** — if inputs are modified,
 * ALL inputs must be listed. This avoids fragile per-index patching that would
 * break when a mod reorders its recipe inputs between updates.
 *
 * @param filePath Path to overrides/recipes.json
 * @param debouncedWriter Shared debounced writer (may differ from item store's writer)
 * @param migrationRunner For schema version upgrades
 * @param backupManager For periodic snapshots
 * @param logger For load/save logging
 */
class RecipeOverrideStore(
    private val filePath: Path,
    private val debouncedWriter: DebouncedWriter,
    private val migrationRunner: MigrationRunner,
    private val backupManager: BackupManager,
    private val logger: HytaleLogger? = null
) {

    /** In-memory override data: recipe ID → override JsonObject. */
    private val overrides = HashMap<String, JsonObject>()
    private val lock = Any()

    private var saveCount = 0

    // ── Loading ─────────────────────────────────────────────────────────

    /**
     * Loads recipe overrides from disk with recovery hierarchy.
     * @return Number of recipe overrides loaded
     */
    fun load(): Int {
        // Same recovery as ItemOverrideStore (finding #14) — see RecoveringReader.
        val json = RecoveringReader.read(filePath, backupManager, logger) { content ->
            val v = SchemaValidator.validateRecipeOverrides(content)
            if (v.hasErrors) {
                logger?.atSevere()?.log("Recipe override validation failed:")
                v.errors.forEach { logger?.atSevere()?.log("  - $it") }
            }
            !v.hasErrors && runCatching { JsonParser.parseString(content).asJsonObject }.isSuccess
        } ?: run {
            logger?.atInfo()?.log("No usable recipe overrides found — starting fresh")
            return 0
        }

        SchemaValidator.validateRecipeOverrides(json).warnings.forEach { logger?.atWarning()?.log(it) }
        val root = JsonParser.parseString(json).asJsonObject // accepted above, so it parses

        val migrated = migrateIfNeeded(root) ?: run {
            RecoveringReader.quarantine(filePath, logger)
            return 0
        }
        return loadFromParsed(migrated)
    }

    fun reload(): Int {
        synchronized(lock) { overrides.clear() }
        return load()
    }

    // ── Queries ─────────────────────────────────────────────────────────

    fun getOverride(recipeId: String): JsonObject? {
        synchronized(lock) {
            return overrides[recipeId]?.deepCopy()
        }
    }

    fun hasOverride(recipeId: String): Boolean {
        synchronized(lock) {
            return overrides.containsKey(recipeId)
        }
    }

    fun getOverriddenRecipeIds(): Set<String> {
        synchronized(lock) {
            return overrides.keys.toSet()
        }
    }

    fun overrideCount(): Int {
        synchronized(lock) {
            return overrides.size
        }
    }

    fun getSnapshot(): Map<String, JsonObject> {
        synchronized(lock) {
            return overrides.mapValues { it.value.deepCopy() }
        }
    }

    // ── Mutations ───────────────────────────────────────────────────────

    /**
     * Saves or replaces an override for the given recipe.
     *
     * Unlike ItemOverrideStore which MERGES fields, recipe overrides use
     * full REPLACEMENT — the entire override object is replaced because
     * recipe inputs must be provided as a complete list.
     */
    fun saveOverride(recipeId: String, overrideFields: JsonObject) {
        synchronized(lock) {
            overrides[recipeId] = overrideFields.deepCopy()
        }
        scheduleSave()
    }

    fun removeOverride(recipeId: String) {
        val removed = synchronized(lock) {
            overrides.remove(recipeId) != null
        }
        if (removed) scheduleSave()
    }

    // ── Serialization ───────────────────────────────────────────────────

    private fun scheduleSave() {
        // Serialise and hand over under the lock — see ItemOverrideStore.scheduleSave (finding #15).
        val snapshotDue = synchronized(lock) {
            debouncedWriter.schedule(filePath, serialize())
            saveCount++
            saveCount % SNAPSHOT_INTERVAL == 0
        }
        if (snapshotDue) {
            debouncedWriter.flush()
            backupManager.createSnapshot(filePath)
        }
    }

    private fun serialize(): String {
        val root = JsonObject()
        root.addProperty("schema_version", SchemaValidator.CURRENT_RECIPE_SCHEMA_VERSION)

        val overridesObj = JsonObject()
        synchronized(lock) {
            for (recipeId in overrides.keys.sorted()) {
                overridesObj.add(recipeId, overrides[recipeId]!!.deepCopy())
            }
        }
        root.add("overrides", overridesObj)

        return GSON.toJson(root)
    }

    // ── File I/O ────────────────────────────────────────────────────────

    private fun migrateIfNeeded(root: JsonObject): JsonObject? {
        return when (val result = migrationRunner.migrate(root, SchemaValidator.CURRENT_RECIPE_SCHEMA_VERSION)) {
            is MigrationResult.NoChange -> root
            is MigrationResult.Migrated -> {
                backupManager.createMigrationBackup(filePath, result.fromVersion)
                try {
                    val json = GSON.toJson(result.data)
                    debouncedWriter.flush()
                    AtomicFileWriter().write(filePath, json)
                } catch (e: IOException) {
                    logger?.atSevere()?.log("Failed to write migrated recipes.json: ${e.message}")
                }
                result.data
            }
            is MigrationResult.Error -> {
                logger?.atSevere()?.log("Recipe config migration failed: ${result.reason}")
                null
            }
        }
    }

    private fun loadFromParsed(root: JsonObject): Int {
        val overridesObj = root.getAsJsonObject("overrides") ?: return 0

        synchronized(lock) {
            for ((recipeId, element) in overridesObj.entrySet()) {
                if (element.isJsonObject) {
                    overrides[recipeId] = element.asJsonObject.deepCopy()
                }
            }
        }

        val count = synchronized(lock) { overrides.size }
        logger?.atInfo()?.log("Loaded $count recipe override(s) from recipes.json")
        return count
    }

    companion object {
        private val GSON: Gson = GsonBuilder().setPrettyPrinting().create()
        private const val SNAPSHOT_INTERVAL = 50
    }
}
