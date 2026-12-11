package me.itemforge.config

import com.hypixel.hytale.logger.HytaleLogger
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

/**
 * Reads an override file with real corruption recovery, shared by every override store.
 *
 * ## Why this exists (review finding #14)
 * The stores used to return the primary file whenever it was readable and non-blank, and only fell
 * back to `.tmp` / a backup when it was missing or unreadable. A primary that was readable but
 * INVALID (a hand-edit typo, a wrong type) was returned, failed validation, and the store started
 * EMPTY. The next editor save then serialised "empty + one" over the file: every other override was
 * gone, with no copy kept. The documented ".tmp, then backup" recovery never ran for that case.
 *
 * ## What it does now
 * Candidates are tried in order — primary, `.tmp`, then every backup newest first — and the first
 * one that [accept] passes wins. A primary that exists but does not pass is first COPIED ASIDE to
 * `<name>.corrupt-<timestamp>` and announced loudly, so nothing the admin wrote is ever overwritten,
 * whatever candidate is then used.
 */
internal object RecoveringReader {

    private val STAMP = DateTimeFormatter.ofPattern("yyyy-MM-dd_HH-mm-ss")

    /**
     * @param filePath  the live file (e.g. `overrides/items.json`)
     * @param backups   backup lookup, or null when the file has no backups (translations)
     * @param accept    true when the content is valid enough to load (schema + parse)
     * @return the first accepted content, or null when no candidate passes (start empty)
     */
    fun read(
        filePath: Path,
        backups: BackupManager?,
        logger: HytaleLogger?,
        accept: (String) -> Boolean
    ): String? {
        val name = filePath.fileName.toString()

        // 1. Primary
        if (Files.exists(filePath)) {
            val content = readOrNull(filePath, logger)
            if (content != null && content.isNotBlank()) {
                if (accept(content)) return content
                quarantine(filePath, logger)
            }
        }

        // 2. .tmp left by an interrupted atomic write
        val tmp = filePath.resolveSibling("$name.tmp")
        if (Files.exists(tmp)) {
            val content = readOrNull(tmp, logger)
            if (content != null && content.isNotBlank() && accept(content)) {
                logger?.atWarning()?.log("%s: recovered from %s", name, tmp.fileName)
                return content
            }
        }

        // 3. Backups, newest first — the first VALID one, not merely the newest one
        if (backups != null) {
            val baseName = name.substringBeforeLast(".")
            for (backup in backups.listBackups(baseName)) {
                val content = readOrNull(backup, logger) ?: continue
                if (content.isNotBlank() && accept(content)) {
                    logger?.atWarning()?.log("%s: recovered from backup %s", name, backup.fileName)
                    return content
                }
            }
        }

        return null
    }

    private fun readOrNull(path: Path, logger: HytaleLogger?): String? =
        try {
            Files.readString(path)
        } catch (e: IOException) {
            logger?.atWarning()?.log("Could not read %s: %s", path.fileName, e.message)
            null
        }

    /** Copies an invalid live file aside so a later save can never destroy what it held. */
    fun quarantine(filePath: Path, logger: HytaleLogger?) {
        if (!Files.exists(filePath)) return
        val aside = filePath.resolveSibling("${filePath.fileName}.corrupt-${LocalDateTime.now().format(STAMP)}")
        try {
            Files.copy(filePath, aside, StandardCopyOption.REPLACE_EXISTING)
            logger?.atSevere()?.log(
                "%s is invalid or corrupted and was not loaded. It was copied to %s. " +
                    "Fix the copy, rename it to %s, then run /itemforge reload.",
                filePath.fileName, aside.fileName, filePath.fileName
            )
        } catch (e: IOException) {
            logger?.atSevere()?.log(
                "%s is invalid or corrupted and could not be copied (%s). Back it up yourself before saving anything.",
                filePath.fileName, e.message
            )
        }
    }
}
