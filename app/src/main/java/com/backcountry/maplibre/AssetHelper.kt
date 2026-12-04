package com.backcountry.maplibre

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import com.caverock.androidsvg.SVG
import java.io.File

class AssetHelper(private val context: Context) {

    val externalBaseDir: File
        get() = context.getExternalFilesDir(null) ?: context.filesDir

    fun ensureOfflineFolders() {
        listOf("maps", "contours", "dem", "slopes").forEach { dirName ->
            File(externalBaseDir, dirName).mkdirs()
        }
    }

    fun prepareStyleJson(): String {
        val fontsDir = File(context.filesDir, "fonts").apply { mkdirs() }
        copyAssetDir("fonts", fontsDir)

        val basePm = File(externalBaseDir, "maps/lario_base.pmtiles").absolutePath
        val contoursPm = File(externalBaseDir, "contours/lario_contours.pmtiles").absolutePath
        val demPm = File(externalBaseDir, "dem/lario_dem.pmtiles").absolutePath
        val slopesPm = File(externalBaseDir, "slopes/lario_slopes.pmtiles").absolutePath

        var raw = context.assets.open("backcountry_style.json").bufferedReader().use { it.readText() }
        raw = raw
            .replace(
                "https://tiles.openfreemap.org/fonts/",
                "file://${fontsDir.absolutePath}/"
            )
            .replace(
                "file:///data/user/0/com.backcountry.maplibre/files/fonts/",
                "file://${fontsDir.absolutePath}/"
            )
            .replace(
                "pmtiles://http://localhost:8000/lario_base.pmtiles",
                "pmtiles://file://$basePm"
            )
            .replace(
                "pmtiles://http://localhost:8000/lario_contours.pmtiles",
                "pmtiles://file://$contoursPm"
            )
            .replace(
                "pmtiles://http://localhost:8000/lario_dem.pmtiles",
                "pmtiles://file://$demPm"
            )
            .replace(
                "pmtiles://http://localhost:8000/lario_slopes.pmtiles",
                "pmtiles://file://$slopesPm"
            )
            .replace(
                "pmtiles://file:///data/user/0/com.backcountry.maplibre/files/maps/lario_base.pmtiles",
                "pmtiles://file://$basePm"
            )
            .replace(
                "pmtiles://file:///data/user/0/com.backcountry.maplibre/files/contours/lario_contours.pmtiles",
                "pmtiles://file://$contoursPm"
            )
            .replace(
                "pmtiles://file:///data/user/0/com.backcountry.maplibre/files/dem/lario_dem.pmtiles",
                "pmtiles://file://$demPm"
            )
            .replace(
                "pmtiles://file:///data/user/0/com.backcountry.maplibre/files/slopes/lario_slopes.pmtiles",
                "pmtiles://file://$slopesPm"
            )

        val outStyle = File(context.filesDir, "resolved_style.json")
        outStyle.writeText(raw)
        return "file://${outStyle.absolutePath}"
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