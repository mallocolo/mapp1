package com.backcountry.maplibre

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import com.caverock.androidsvg.SVG
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

class AssetHelper(private val context: Context) {

    val externalBaseDir: File
        get() = context.getExternalFilesDir(null) ?: context.filesDir

    fun ensureOfflineFolders() {
        listOf("maps", "contours", "dem", "slopes", "packs").forEach { dirName ->
            File(externalBaseDir, dirName).mkdirs()
        }
    }

    fun buildStyleJson(pack: MapPack): String {
        val fontsDir = File(context.filesDir, "fonts").apply { mkdirs() }
        copyAssetDir("fonts", fontsDir)

        val raw = context.assets.open("backcountry_style.json").bufferedReader().use { it.readText() }
        val root = JSONObject(raw)
        root.put("glyphs", "file://${fontsDir.absolutePath}/{fontstack}/{range}.pbf")

        val sources = root.optJSONObject("sources") ?: JSONObject().also { root.put("sources", it) }
        val sourceFiles = mapOf(
            "base" to pack.baseFile,
            "contours" to pack.contoursFile,
            "dem" to pack.demFile,
            "slopes" to pack.slopesFile
        )

        val removedSources = mutableSetOf<String>()
        for ((key, file) in sourceFiles) {
            if (file != null && file.exists()) {
                sources.optJSONObject(key)?.put("url", "pmtiles://file://${file.absolutePath}")
            } else {
                sources.remove(key)
                removedSources.add(key)
            }
        }

        if (removedSources.isNotEmpty()) {
            val layers = root.optJSONArray("layers")
            if (layers != null) {
                val filtered = JSONArray()
                for (i in 0 until layers.length()) {
                    val layer = layers.getJSONObject(i)
                    val src = layer.optString("source", "")
                    if (src.isEmpty() || src !in removedSources) {
                        filtered.put(layer)
                    }
                }
                root.put("layers", filtered)
            }
        }

        return root.toString()
    }

    fun loadSvgBitmaps(sizePx: Int = 48): Map<String, Bitmap> {
        val names = listOf("alpine_hut", "bivouac", "shelter", "water", "water_no")
        val result = mutableMapOf<String, Bitmap>()
        for (name in names) {
            runCatching {
                context.assets.open("symbols/$name.svg").use { input ->
                    val svg = SVG.getFromInputStream(input)
                    val bmp = Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888)
                    val canvas = Canvas(bmp)
                    svg.setDocumentWidth(sizePx.toFloat())
                    svg.setDocumentHeight(sizePx.toFloat())
                    svg.renderToCanvas(canvas)
                    result[name] = bmp
                }
            }
        }
        return result
    }

    private fun copyAssetDir(assetPath: String, outDir: File) {
        val entries = context.assets.list(assetPath)
        if (entries.isNullOrEmpty()) {
            if (outDir.exists() && outDir.isFile) return
            runCatching {
                context.assets.open(assetPath).use { input ->
                    outDir.parentFile?.mkdirs()
                    outDir.outputStream().use { output -> input.copyTo(output) }
                }
            }
            return
        }
        outDir.mkdirs()
        for (entry in entries) {
            copyAssetDir("$assetPath/$entry", File(outDir, entry))
        }
    }
}
