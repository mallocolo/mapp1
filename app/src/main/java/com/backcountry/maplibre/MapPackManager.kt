package com.backcountry.maplibre

import android.content.Context
import android.net.Uri
import android.os.Environment
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.ZipInputStream

data class MapPack(
    val id: String,
    val name: String,
    val dirPath: String,
    val isImportedZip: Boolean,
    val baseFile: File?,
    val contoursFile: File?,
    val demFile: File?,
    val slopesFile: File?
) {
    val hasAnyLayer: Boolean
        get() = baseFile != null || contoursFile != null || demFile != null || slopesFile != null

    val isDefault: Boolean
        get() = id == MapPackManager.DEFAULT_PACK_ID

    fun layerSummary(): String {
        val parts = mutableListOf<String>()
        if (baseFile != null) parts.add("Base")
        if (contoursFile != null) parts.add("Contours")
        if (demFile != null) parts.add("DEM")
        if (slopesFile != null) parts.add("Slopes")
        return if (parts.isEmpty()) "No .pmtiles found" else parts.joinToString(", ")
    }
}

data class PmTilesCenter(val lat: Double, val lon: Double, val zoom: Double)

class MapPackManager(private val context: Context) {

    companion object {
        const val DEFAULT_PACK_ID = "default_app_folder"
        private const val PREFS_NAME = "backcountry_map_packs"
        private const val KEY_PACKS = "saved_packs_json"
        private const val KEY_ACTIVE_ID = "active_pack_id"
    }

    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    val externalBaseDir: File
        get() = context.getExternalFilesDir(null) ?: context.filesDir

    private val packsRootDir: File
        get() = File(externalBaseDir, "packs").apply { mkdirs() }

    private data class SavedPackMeta(
        val id: String,
        val name: String,
        val dirPath: String,
        val isImportedZip: Boolean
    )

    fun getAllPacks(): List<MapPack> {
        val list = mutableListOf<MapPack>()
        list.add(
            scanFolder(
                id = DEFAULT_PACK_ID,
                name = "Default folder",
                dir = externalBaseDir,
                isImportedZip = false
            )
        )
        for (meta in loadSavedMetas()) {
            list.add(
                scanFolder(
                    id = meta.id,
                    name = meta.name,
                    dir = File(meta.dirPath),
                    isImportedZip = meta.isImportedZip
                )
            )
        }
        return list
    }

    fun getActivePack(): MapPack {
        val activeId = prefs.getString(KEY_ACTIVE_ID, DEFAULT_PACK_ID) ?: DEFAULT_PACK_ID
        val all = getAllPacks()
        return all.firstOrNull { it.id == activeId && it.hasAnyLayer }
            ?: all.firstOrNull { it.hasAnyLayer }
            ?: all.first()
    }

    fun setActivePack(id: String) {
        prefs.edit().putString(KEY_ACTIVE_ID, id).apply()
    }

    fun registerFolder(dir: File): MapPack {
        val canonical = runCatching { dir.canonicalFile }.getOrElse { dir }
        val existing = loadSavedMetas().toMutableList()
        val match = existing.firstOrNull { it.dirPath == canonical.absolutePath }
        val id = match?.id ?: "folder_${System.currentTimeMillis()}"
        val name = canonical.name.ifBlank { "External folder" }

        val scanned = scanFolder(id, name, canonical, isImportedZip = false)
        if (!scanned.hasAnyLayer) {
            throw IllegalStateException("No .pmtiles files found in ${canonical.name}")
        }

        existing.removeAll { it.dirPath == canonical.absolutePath }
        existing.add(SavedPackMeta(id, name, canonical.absolutePath, isImportedZip = false))
        saveMetas(existing)
        setActivePack(id)
        return scanned
    }

    fun importZip(uri: Uri, onProgress: (String) -> Unit): MapPack {
        val displayName = queryDisplayName(uri)
        val packName = displayName
            .removeSuffix(".zip")
            .removeSuffix(".ZIP")
            .ifBlank { "Imported Map" }

        val safeDirName = packName
            .replace(Regex("[^a-zA-Z0-9._-]"), "_")
            .trim('_')
            .ifBlank { "pack_${System.currentTimeMillis()}" }

        val tempDir = File(packsRootDir, ".tmp_${System.currentTimeMillis()}").apply { mkdirs() }
        var extractedCount = 0

        try {
            val inputStream = context.contentResolver.openInputStream(uri)
                ?: throw IllegalStateException("Cannot open selected archive")

            inputStream.use { rawIn ->
                ZipInputStream(BufferedInputStream(rawIn, 65536)).use { zis ->
                    val buffer = ByteArray(65536)
                    while (true) {
                        val entry = zis.nextEntry ?: break
                        if (!entry.isDirectory) {
                            val entryPath = entry.name.replace('\\', '/')
                            val fileName = entryPath.substringAfterLast('/')
                            val isMacJunk = entryPath.startsWith("__MACOSX/") || fileName.startsWith(".")
                            if (!isMacJunk && fileName.endsWith(".pmtiles", ignoreCase = true)) {
                                onProgress("Extracting $fileName…")
                                val outFile = File(tempDir, fileName)
                                outFile.outputStream().use { out ->
                                    while (true) {
                                        val read = zis.read(buffer)
                                        if (read <= 0) break
                                        out.write(buffer, 0, read)
                                    }
                                }
                                extractedCount++
                            }
                        }
                        zis.closeEntry()
                    }
                }
            }

            if (extractedCount == 0) {
                tempDir.deleteRecursively()
                throw IllegalStateException("No .pmtiles files found inside $displayName")
            }

            val finalDir = File(packsRootDir, safeDirName)
            if (finalDir.exists()) {
                finalDir.deleteRecursively()
            }
            if (!tempDir.renameTo(finalDir)) {
                tempDir.copyRecursively(finalDir, overwrite = true)
                tempDir.deleteRecursively()
            }

            val existing = loadSavedMetas().toMutableList()
            val prev = existing.firstOrNull { it.dirPath == finalDir.absolutePath }
            val id = prev?.id ?: "zip_${System.currentTimeMillis()}"
            existing.removeAll { it.dirPath == finalDir.absolutePath }
            existing.add(SavedPackMeta(id, packName, finalDir.absolutePath, isImportedZip = true))
            saveMetas(existing)
            setActivePack(id)

            return scanFolder(id, packName, finalDir, isImportedZip = true)
        } catch (e: Exception) {
            tempDir.deleteRecursively()
            throw e
        }
    }

    fun removePack(pack: MapPack) {
        if (pack.isDefault) return
        val existing = loadSavedMetas().toMutableList()
        existing.removeAll { it.id == pack.id }
        saveMetas(existing)
        if (pack.isImportedZip) {
            File(pack.dirPath).deleteRecursively()
        }
        if (prefs.getString(KEY_ACTIVE_ID, null) == pack.id) {
            setActivePack(DEFAULT_PACK_ID)
        }
    }

    fun folderSizeMb(dirPath: String): Double {
        val dir = File(dirPath)
        if (!dir.exists()) return 0.0
        val bytes = dir.walkTopDown().filter { it.isFile }.sumOf { it.length() }
        return bytes / (1024.0 * 1024.0)
    }

    fun resolveTreeUriToFile(uri: Uri): File? {
        val docId = runCatching { DocumentsContract.getTreeDocumentId(uri) }.getOrNull() ?: return null
        val parts = docId.split(":", limit = 2)
        val volume = parts[0]
        val relPath = if (parts.size > 1) parts[1] else ""
        val root = if (volume.equals("primary", ignoreCase = true)) {
            Environment.getExternalStorageDirectory()
        } else {
            File("/storage/$volume")
        }
        val target = if (relPath.isEmpty()) root else File(root, relPath)
        return if (target.exists() && target.isDirectory) target else null
    }

    fun readPmTilesCenter(file: File?): PmTilesCenter? {
        if (file == null || !file.exists() || file.length() < 127L) return null
        return runCatching {
            val header = ByteArray(127)
            RandomAccessFile(file, "r").use { raf ->
                raf.readFully(header)
            }
            val magic = String(header, 0, 7, Charsets.US_ASCII)
            if (magic != "PMTiles" || header[7].toInt() != 3) return null

            val buf = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN)
            val minLon = buf.getInt(102) / 1e7
            val minLat = buf.getInt(106) / 1e7
            val maxLon = buf.getInt(110) / 1e7
            val maxLat = buf.getInt(114) / 1e7
            val centerZoom = buf.get(118).toInt() and 0xFF
            val centerLon = buf.getInt(119) / 1e7
            val centerLat = buf.getInt(123) / 1e7

            val validCenter = (centerLat != 0.0 || centerLon != 0.0) &&
                centerLat in -85.0..85.0 && centerLon in -180.0..180.0
            val validBounds = (minLat != 0.0 || maxLat != 0.0 || minLon != 0.0 || maxLon != 0.0) &&
                minLat in -85.0..85.0 && maxLat in -85.0..85.0

            val (lat, lon) = when {
                validCenter -> centerLat to centerLon
                validBounds -> ((minLat + maxLat) / 2.0) to ((minLon + maxLon) / 2.0)
                else -> return null
            }
            val zoom = if (centerZoom in 8..16) centerZoom.toDouble() else 12.0
            PmTilesCenter(lat, lon, zoom)
        }.getOrNull()
    }

    private fun scanFolder(
        id: String,
        name: String,
        dir: File,
        isImportedZip: Boolean
    ): MapPack {
        val skipDirs = if (id == DEFAULT_PACK_ID) setOf("packs") else emptySet()
        val pmFiles = mutableListOf<File>()
        collectPmTiles(dir, depth = 0, maxDepth = 2, skipDirs = skipDirs, out = pmFiles)
        pmFiles.sortBy { it.name.lowercase() }

        var base: File? = null
        var contours: File? = null
        var dem: File? = null
        var slopes: File? = null
        val unmatched = mutableListOf<File>()

        for (file in pmFiles) {
            val lower = file.nameWithoutExtension.lowercase()
            when {
                slopes == null && (lower.contains("slope") || lower.contains("pendenz")) -> slopes = file
                contours == null && (lower.contains("contour") || lower.contains("curv") || lower.contains("isoips")) -> contours = file
                dem == null && (lower.contains("dem") || lower.contains("hillshade") || lower.contains("terrain") || lower.contains("dtm")) -> dem = file
                base == null && (lower.contains("base") || lower.contains("osm") || lower.contains("topo")) -> base = file
                else -> unmatched.add(file)
            }
        }

        if (base == null && unmatched.isNotEmpty()) {
            base = unmatched.maxByOrNull { it.length() }
        }

        return MapPack(
            id = id,
            name = name,
            dirPath = dir.absolutePath,
            isImportedZip = isImportedZip,
            baseFile = base,
            contoursFile = contours,
            demFile = dem,
            slopesFile = slopes
        )
    }

    private fun collectPmTiles(
        dir: File,
        depth: Int,
        maxDepth: Int,
        skipDirs: Set<String>,
        out: MutableList<File>
    ) {
        if (!dir.exists() || !dir.isDirectory) return
        val children = dir.listFiles() ?: return
        for (child in children) {
            if (child.isFile && child.extension.equals("pmtiles", ignoreCase = true)) {
                out.add(child)
            } else if (child.isDirectory && depth < maxDepth && !child.name.startsWith(".") && child.name !in skipDirs) {
                collectPmTiles(child, depth + 1, maxDepth, skipDirs, out)
            }
        }
    }

    private fun queryDisplayName(uri: Uri): String {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) {
                val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (idx >= 0) return cursor.getString(idx) ?: "ImportedMap.zip"
            }
        }
        return uri.lastPathSegment?.substringAfterLast('/') ?: "ImportedMap.zip"
    }

    private fun loadSavedMetas(): List<SavedPackMeta> {
        val raw = prefs.getString(KEY_PACKS, null) ?: return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            (0 until arr.length()).map { i ->
                val obj = arr.getJSONObject(i)
                SavedPackMeta(
                    id = obj.getString("id"),
                    name = obj.getString("name"),
                    dirPath = obj.getString("dirPath"),
                    isImportedZip = obj.optBoolean("isImportedZip", false)
                )
            }
        }.getOrDefault(emptyList())
    }

    private fun saveMetas(list: List<SavedPackMeta>) {
        val arr = JSONArray()
        for (m in list) {
            arr.put(
                JSONObject().apply {
                    put("id", m.id)
                    put("name", m.name)
                    put("dirPath", m.dirPath)
                    put("isImportedZip", m.isImportedZip)
                }
            )
        }
        prefs.edit().putString(KEY_PACKS, arr.toString()).apply()
    }
}
