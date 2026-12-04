package com.backcountry.maplibre

import android.Manifest
import android.annotation.SuppressLint
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.backcountry.maplibre.databinding.ActivityMainBinding
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import org.maplibre.android.MapLibre
import org.maplibre.android.camera.CameraPosition
import org.maplibre.android.camera.CameraUpdateFactory
import org.maplibre.android.geometry.LatLng
import org.maplibre.android.maps.MapLibreMap
import org.maplibre.android.maps.Style
import org.maplibre.android.style.layers.BackgroundLayer
import org.maplibre.android.style.layers.CircleLayer
import org.maplibre.android.style.layers.FillLayer
import org.maplibre.android.style.layers.HillshadeLayer
import org.maplibre.android.style.layers.LineLayer
import org.maplibre.android.style.layers.Property
import org.maplibre.android.style.layers.PropertyFactory
import org.maplibre.android.style.layers.SymbolLayer
import org.maplibre.android.style.sources.GeoJsonSource
import kotlin.math.abs

class MainActivity : AppCompatActivity(), LocationListener, SensorEventListener {

    private lateinit var binding: ActivityMainBinding
    private lateinit var assetHelper: AssetHelper
    private lateinit var packManager: MapPackManager

    private var mapLibreMap: MapLibreMap? = null
    private var styleLoaded: Style? = null
    private var activePack: MapPack? = null
    private var svgBitmaps: Map<String, Bitmap> = emptyMap()

    private var isWinter = false
    private var showHuts = true
    private var showWater = true
    private var showSlopes = false
    private var showPistes = true
    private var showSkitour = true
    private var showPeaks = true
    private var showClimbing = true
    private var showLandforms = true
    private var showPlaces = true
    private var showStreets = true
    private var showContourEle = true

    private var followGps = false
    private var currentLatLng: LatLng? = null

    private lateinit var locationManager: LocationManager
    private lateinit var sensorManager: SensorManager
    private var rotationSensor: Sensor? = null
    private val rotationMatrix = FloatArray(9)
    private val orientationAngles = FloatArray(3)
    private var lastHeadingDrawn = -999f
    private var lastCompassMs = 0L

    private val gpsSourceId = "gps-position-source"
    private val gpsAccuracyLayerId = "gps-accuracy-layer"
    private val gpsDotLayerId = "gps-dot-layer"

    private val locationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { granted ->
        if (granted[Manifest.permission.ACCESS_FINE_LOCATION] == true) {
            startLocationAndCompass()
        }
    }

    private val legacyStoragePermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            openFolderLauncher.launch(null)
        } else {
            Toast.makeText(this, "Storage permission is needed to open local folders", Toast.LENGTH_LONG).show()
        }
    }

    private val manageAllFilesLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && Environment.isExternalStorageManager()) {
            openFolderLauncher.launch(null)
        } else {
            Toast.makeText(this, "All files access not granted — use Import .zip instead", Toast.LENGTH_LONG).show()
        }
    }

    private val openFolderLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { uri ->
        if (uri != null) handleSelectedFolder(uri)
    }

    private val importZipLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) handleSelectedZip(uri)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        MapLibre.getInstance(this)

        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        assetHelper = AssetHelper(this).apply { ensureOfflineFolders() }
        packManager = MapPackManager(this)
        svgBitmaps = assetHelper.loadSvgBitmaps(48)

        locationManager = getSystemService(LOCATION_SERVICE) as LocationManager
        sensorManager = getSystemService(SENSOR_SERVICE) as SensorManager
        rotationSensor = sensorManager.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)

        binding.mapView.onCreate(savedInstanceState)
        setupToggles()
        initMap()
        requestLocationIfNeeded()
    }

    private fun initMap() {
        val initialPack = packManager.getActivePack()

        binding.mapView.getMapAsync { map ->
            mapLibreMap = map
            map.setMinZoomPreference(8.0)
            map.setMaxZoomPreference(18.0)
            map.setMaxPitchPreference(0.0)

            val center = packManager.readPmTilesCenter(initialPack.baseFile ?: initialPack.demFile)
            map.cameraPosition = CameraPosition.Builder()
                .target(LatLng(center?.lat ?: 45.84, center?.lon ?: 9.29))
                .zoom(center?.zoom ?: 12.0)
                .build()

            loadPack(initialPack, moveCamera = false)
        }
    }

    private fun loadPack(pack: MapPack, moveCamera: Boolean) {
        activePack = pack
        packManager.setActivePack(pack.id)

        val hasSlopes = pack.slopesFile != null
        binding.chipSlopes.isEnabled = hasSlopes
        binding.chipSlopes.alpha = if (hasSlopes) 1.0f else 0.45f

        val hasContours = pack.contoursFile != null
        binding.chipContourEle.isEnabled = hasContours
        binding.chipContourEle.alpha = if (hasContours) 1.0f else 0.45f

        binding.txtStatus.text = if (pack.hasAnyLayer) {
            "${pack.name} • ${pack.layerSummary()}"
        } else {
            "No offline maps yet — tap the map button to open a folder or import a .zip"
        }

        val map = mapLibreMap ?: return
        val styleJson = assetHelper.buildStyleJson(pack)

        map.setStyle(Style.Builder().fromJson(styleJson)) { style ->
            styleLoaded = style
            svgBitmaps.forEach { (id, bmp) ->
                style.addImage(id, bmp)
            }
            setupGpsSourceAndLayers(style)
            currentLatLng?.let { updateGpsGeoJson(it) }
            applyAllStates(style)

            if (moveCamera) {
                val center = packManager.readPmTilesCenter(pack.baseFile ?: pack.demFile ?: pack.contoursFile)
                if (center != null) {
                    followGps = false
                    map.moveCamera(
                        CameraUpdateFactory.newLatLngZoom(LatLng(center.lat, center.lon), center.zoom)
                    )
                }
            }
        }
    }

    private fun showMapsDialog() {
        val packs = packManager.getAllPacks()
        val currentId = activePack?.id ?: MapPackManager.DEFAULT_PACK_ID

        val labels = packs.map { pack ->
            val prefix = if (pack.id == currentId) "● " else "   "
            val tag = when {
                pack.isDefault -> ""
                pack.isImportedZip -> " [ZIP]"
                else -> " [Folder]"
            }
            "$prefix${pack.name}$tag\n   ${pack.layerSummary()}"
        }.toTypedArray()

        val builder = MaterialAlertDialogBuilder(this)
            .setTitle("Offline Maps")
            .setItems(labels) { _, which ->
                val chosen = packs[which]
                if (!chosen.hasAnyLayer) {
                    Toast.makeText(this, "No .pmtiles files found in ${chosen.name}", Toast.LENGTH_LONG).show()
                } else {
                    loadPack(chosen, moveCamera = true)
                }
            }
            .setPositiveButton("Open folder") { _, _ ->
                launchOpenFolderWithPermission()
            }
            .setNegativeButton("Import .zip") { _, _ ->
                importZipLauncher.launch(
                    arrayOf("application/zip", "application/x-zip-compressed", "application/octet-stream")
                )
            }

        val removable = packs.filterNot { it.isDefault }
        if (removable.isNotEmpty()) {
            builder.setNeutralButton("Remove…") { _, _ ->
                showRemovePackDialog(removable)
            }
        }

        builder.show()
    }

    private fun showRemovePackDialog(removable: List<MapPack>) {
        val names = removable.map { pack ->
            if (pack.isImportedZip) {
                val mb = String.format("%.1f MB", packManager.folderSizeMb(pack.dirPath))
                "${pack.name} [ZIP, $mb]"
            } else {
                "${pack.name} [Folder link]"
            }
        }.toTypedArray()

        MaterialAlertDialogBuilder(this)
            .setTitle("Remove map")
            .setItems(names) { _, which ->
                val target = removable[which]
                val msg = if (target.isImportedZip) {
                    val mb = String.format("%.1f MB", packManager.folderSizeMb(target.dirPath))
                    "Delete imported pack \"${target.name}\" and free $mb?"
                } else {
                    "Remove \"${target.name}\" from the list? Your files on disk will not be deleted."
                }
                MaterialAlertDialogBuilder(this)
                    .setTitle("Confirm")
                    .setMessage(msg)
                    .setPositiveButton("Remove") { _, _ ->
                        val wasActive = activePack?.id == target.id
                        packManager.removePack(target)
                        Toast.makeText(this, "Removed ${target.name}", Toast.LENGTH_SHORT).show()
                        if (wasActive) {
                            loadPack(packManager.getActivePack(), moveCamera = true)
                        }
                    }
                    .setNegativeButton("Cancel", null)
                    .show()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun launchOpenFolderWithPermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            if (Environment.isExternalStorageManager()) {
                openFolderLauncher.launch(null)
            } else {
                MaterialAlertDialogBuilder(this)
                    .setTitle("Allow folder access")
                    .setMessage(
                        "To read .pmtiles directly from your folders without copying them, enable \"All files access\" for BackcountryMap once. (If you prefer not to, use \"Import .zip\" instead.)"
                    )
                    .setPositiveButton("Open Settings") { _, _ ->
                        val intent = runCatching {
                            Intent(
                                Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                                Uri.parse("package:$packageName")
                            )
                        }.getOrElse {
                            Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)
                        }
                        manageAllFilesLauncher.launch(intent)
                    }
                    .setNegativeButton("Cancel", null)
                    .show()
            }
        } else {
            val granted = ContextCompat.checkSelfPermission(
                this, Manifest.permission.READ_EXTERNAL_STORAGE
            ) == PackageManager.PERMISSION_GRANTED
            if (granted) {
                openFolderLauncher.launch(null)
            } else {
                legacyStoragePermissionLauncher.launch(Manifest.permission.READ_EXTERNAL_STORAGE)
            }
        }
    }

    private fun handleSelectedFolder(uri: Uri) {
        val dir = packManager.resolveTreeUriToFile(uri)
        if (dir == null) {
            Toast.makeText(
                this,
                "Please choose a folder on device storage (or use Import .zip for cloud files)",
                Toast.LENGTH_LONG
            ).show()
            return
        }

        try {
            val pack = packManager.registerFolder(dir)
            Toast.makeText(this, "Loaded ${pack.name} (${pack.layerSummary()})", Toast.LENGTH_SHORT).show()
            loadPack(pack, moveCamera = true)
        } catch (e: Exception) {
            Toast.makeText(this, e.message ?: "Failed to open folder", Toast.LENGTH_LONG).show()
        }
    }

    private fun handleSelectedZip(uri: Uri) {
        val pad = (20 * resources.displayMetrics.density).toInt()
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(pad, pad, pad, pad)
        }
        val spinner = ProgressBar(this)
        val label = TextView(this).apply {
            text = "Opening archive…"
            setPadding(pad, 0, 0, 0)
            textSize = 14f
        }
        row.addView(spinner)
        row.addView(label)

        val progressDialog = MaterialAlertDialogBuilder(this)
            .setTitle("Importing map pack")
            .setView(row)
            .setCancelable(false)
            .show()

        Thread {
            try {
                val pack = packManager.importZip(uri) { status ->
                    runOnUiThread { label.text = status }
                }
                runOnUiThread {
                    if (!isFinishing && !isDestroyed) {
                        progressDialog.dismiss()
                        Toast.makeText(
                            this,
                            "Imported ${pack.name} (${pack.layerSummary()})",
                            Toast.LENGTH_SHORT
                        ).show()
                        loadPack(pack, moveCamera = true)
                    }
                }
            } catch (e: Exception) {
                runOnUiThread {
                    if (!isFinishing && !isDestroyed) {
                        progressDialog.dismiss()
                        Toast.makeText(
                            this,
                            e.message ?: "Failed to import .zip",
                            Toast.LENGTH_LONG
                        ).show()
                    }
                }
            }
        }.start()
    }

    private fun setupGpsSourceAndLayers(style: Style) {
        val source = GeoJsonSource(gpsSourceId, "{\"type\":\"FeatureCollection\",\"features\":[]}")
        style.addSource(source)

        style.addLayer(
            CircleLayer(gpsAccuracyLayerId, gpsSourceId).withProperties(
                PropertyFactory.circleRadius(24f),
                PropertyFactory.circleColor(Color.argb(45, 25, 118, 210)),
                PropertyFactory.circleStrokeColor(Color.argb(120, 25, 118, 210)),
                PropertyFactory.circleStrokeWidth(1.5f)
            )
        )
        style.addLayer(
            CircleLayer(gpsDotLayerId, gpsSourceId).withProperties(
                PropertyFactory.circleRadius(7f),
                PropertyFactory.circleColor(Color.rgb(25, 118, 210)),
                PropertyFactory.circleStrokeColor(Color.WHITE),
                PropertyFactory.circleStrokeWidth(2.5f)
            )
        )
    }

    private fun updateGpsGeoJson(latLng: LatLng) {
        val style = styleLoaded ?: return
        val src = style.getSourceAs<GeoJsonSource>(gpsSourceId) ?: return
        src.setGeoJson(
            """{"type":"FeatureCollection","features":[{"type":"Feature","geometry":{"type":"Point","coordinates":[${latLng.longitude},${latLng.latitude}]},"properties":{}}]}"""
        )
    }

    private fun setupToggles() {
        binding.chipSeason.setOnClickListener {
            isWinter = !isWinter
            binding.chipSeason.text = if (isWinter) "Winter" else "Summer"
            val skiVis = if (isWinter) View.VISIBLE else View.GONE
            binding.chipPistes.visibility = skiVis
            binding.chipSkitour.visibility = skiVis
            styleLoaded?.let { applySeasonAndSki(it) }
        }

        binding.chipHuts.setOnCheckedChangeListener { _, checked ->
            showHuts = checked
            styleLoaded?.let { setGroupVisible(it, listOf("poi-huts"), checked) }
        }

        binding.chipWater.setOnCheckedChangeListener { _, checked ->
            showWater = checked
            styleLoaded?.let { setGroupVisible(it, listOf("poi-water"), checked) }
        }

        binding.chipSlopes.setOnCheckedChangeListener { _, checked ->
            showSlopes = checked
            styleLoaded?.let { setGroupVisible(it, listOf("slopes-overlay"), checked) }
        }

        binding.chipPistes.setOnCheckedChangeListener { _, checked ->
            showPistes = checked
            styleLoaded?.let { applySeasonAndSki(it) }
        }

        binding.chipSkitour.setOnCheckedChangeListener { _, checked ->
            showSkitour = checked
            styleLoaded?.let { applySeasonAndSki(it) }
        }

        binding.chipPeaks.setOnCheckedChangeListener { _, checked ->
            showPeaks = checked
            styleLoaded?.let {
                setGroupVisible(it, listOf("poi-peak-dot", "poi-peak-label", "poi-pass-dot", "poi-pass-label"), checked)
            }
        }

        binding.chipClimbing.setOnCheckedChangeListener { _, checked ->
            showClimbing = checked
            styleLoaded?.let {
                setGroupVisible(it, listOf("poi-climbing-dot", "poi-climbing-label"), checked)
            }
        }

        binding.chipLandforms.setOnCheckedChangeListener { _, checked ->
            showLandforms = checked
            styleLoaded?.let {
                setGroupVisible(it, listOf("landforms-valley", "landforms-ridge", "water-labels"), checked)
            }
        }

        binding.chipPlaces.setOnCheckedChangeListener { _, checked ->
            showPlaces = checked
            styleLoaded?.let {
                setGroupVisible(
                    it,
                    listOf("places-town-city", "places-village", "places-hamlet", "places-locality", "places-square"),
                    checked
                )
            }
        }

        binding.chipStreets.setOnCheckedChangeListener { _, checked ->
            showStreets = checked
            styleLoaded?.let {
                setGroupVisible(it, listOf("roads-major-labels", "roads-minor-labels"), checked)
            }
        }

        binding.chipContourEle.setOnCheckedChangeListener { _, checked ->
            showContourEle = checked
            styleLoaded?.let {
                setGroupVisible(it, listOf("contours-major-labels", "contours-medium-labels"), checked)
            }
        }

        binding.fabMaps.setOnClickListener {
            showMapsDialog()
        }

        binding.fabMyLocation.setOnClickListener {
            val pos = currentLatLng
            if (pos != null) {
                followGps = true
                val targetZoom = maxOf(mapLibreMap?.cameraPosition?.zoom ?: 14.0, 14.0)
                mapLibreMap?.animateCamera(
                    CameraUpdateFactory.newLatLngZoom(pos, targetZoom),
                    250
                )
            } else {
                requestLocationIfNeeded()
                Toast.makeText(this, "Waiting for GPS fix…", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun applyAllStates(style: Style) {
        applySeasonAndSki(style)
        setGroupVisible(style, listOf("poi-huts"), showHuts)
        setGroupVisible(style, listOf("poi-water"), showWater)
        setGroupVisible(style, listOf("slopes-overlay"), showSlopes)
        setGroupVisible(style, listOf("poi-peak-dot", "poi-peak-label", "poi-pass-dot", "poi-pass-label"), showPeaks)
        setGroupVisible(style, listOf("poi-climbing-dot", "poi-climbing-label"), showClimbing)
        setGroupVisible(style, listOf("landforms-valley", "landforms-ridge", "water-labels"), showLandforms)
        setGroupVisible(
            style,
            listOf("places-town-city", "places-village", "places-hamlet", "places-locality", "places-square"),
            showPlaces
        )
        setGroupVisible(style, listOf("roads-major-labels", "roads-minor-labels"), showStreets)
        setGroupVisible(style, listOf("contours-major-labels", "contours-medium-labels"), showContourEle)
    }

    private fun applySeasonAndSki(style: Style) {
        style.getLayerAs<BackgroundLayer>("background")?.setProperties(
            PropertyFactory.backgroundColor(if (isWinter) "#F4F8FB" else "#FAF9F5")
        )
        style.getLayerAs<FillLayer>("landcover-meadow")?.setProperties(
            PropertyFactory.fillColor(if (isWinter) "#EFF4F8" else "#F1F8E6")
        )
        style.getLayerAs<FillLayer>("landcover-scrub")?.setProperties(
            PropertyFactory.fillColor(if (isWinter) "#E6EEED" else "#E4F1D4")
        )
        style.getLayerAs<FillLayer>("landcover-forest")?.setProperties(
            PropertyFactory.fillColor(if (isWinter) "#DDE7E5" else "#D5ECC4")
        )
        style.getLayerAs<FillLayer>("landcover-rock")?.setProperties(
            PropertyFactory.fillColor(if (isWinter) "#DBE1E7" else "#E7E5E1")
        )
        style.getLayerAs<FillLayer>("landcover-glacier")?.setProperties(
            PropertyFactory.fillColor(if (isWinter) "#D6EEFA" else "#DFF3FA")
        )
        style.getLayerAs<FillLayer>("landcover-urban")?.setProperties(
            PropertyFactory.fillColor(if (isWinter) "#E2E7EC" else "#EAE6DF")
        )
        style.getLayerAs<HillshadeLayer>("hillshade")?.setProperties(
            PropertyFactory.hillshadeShadowColor(arrayOf(if (isWinter) "#334E68" else "#3E4A3E")),
            PropertyFactory.hillshadeAccentColor(if (isWinter) "#4A6580" else "#5A6555")
        )
        style.getLayerAs<FillLayer>("water-fill")?.setProperties(
            PropertyFactory.fillColor(if (isWinter) "#A4CCE8" else "#92CEF2")
        )
        style.getLayerAs<LineLayer>("waterway-river")?.setProperties(
            PropertyFactory.lineColor(if (isWinter) "#629BC4" else "#4E9ED6")
        )
        style.getLayerAs<LineLayer>("waterway-stream")?.setProperties(
            PropertyFactory.lineColor(if (isWinter) "#74A6CC" else "#62ACE0")
        )
        style.getLayerAs<LineLayer>("contours-minor")?.setProperties(
            PropertyFactory.lineColor(if (isWinter) "#7D90A6" else "#A67444")
        )
        style.getLayerAs<LineLayer>("contours-medium")?.setProperties(
            PropertyFactory.lineColor(if (isWinter) "#73879C" else "#9C6838")
        )
        style.getLayerAs<LineLayer>("contours-major")?.setProperties(
            PropertyFactory.lineColor(if (isWinter) "#62778E" else "#8C5628")
        )
        style.getLayerAs<SymbolLayer>("contours-medium-labels")?.setProperties(
            PropertyFactory.textColor(if (isWinter) "#5C7085" else "#8A5628")
        )
        style.getLayerAs<SymbolLayer>("contours-major-labels")?.setProperties(
            PropertyFactory.textColor(if (isWinter) "#4E6278" else "#7D4B1E")
        )

        setGroupVisible(
            style,
            listOf("ski-piste-area", "ski-piste-casing", "ski-piste-downhill"),
            isWinter && showPistes
        )
        setGroupVisible(
            style,
            listOf("ski-skitour-casing", "ski-skitour", "ski-piste-freeride-casing", "ski-piste-freeride"),
            isWinter && showSkitour
        )
    }

    private fun setGroupVisible(style: Style, layerIds: List<String>, visible: Boolean) {
        val prop = PropertyFactory.visibility(if (visible) Property.VISIBLE else Property.NONE)
        for (id in layerIds) {
            style.getLayer(id)?.setProperties(prop)
        }
    }

    private fun requestLocationIfNeeded() {
        val granted = ContextCompat.checkSelfPermission(
            this, Manifest.permission.ACCESS_FINE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED
        if (granted) {
            startLocationAndCompass()
        } else {
            locationPermissionLauncher.launch(
                arrayOf(
                    Manifest.permission.ACCESS_FINE_LOCATION,
                    Manifest.permission.ACCESS_COARSE_LOCATION
                )
            )
        }
    }

    @SuppressLint("MissingPermission")
    private fun startLocationAndCompass() {
        val granted = ContextCompat.checkSelfPermission(
            this, Manifest.permission.ACCESS_FINE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED
        if (!granted) return

        if (locationManager.isProviderEnabled(LocationManager.GPS_PROVIDER)) {
            locationManager.requestLocationUpdates(LocationManager.GPS_PROVIDER, 3000L, 5f, this)
            locationManager.getLastKnownLocation(LocationManager.GPS_PROVIDER)?.let { onLocationChanged(it) }
        }
        rotationSensor?.let {
            sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_UI)
        }
    }

    private fun stopLocationAndCompass() {
        locationManager.removeUpdates(this)
        sensorManager.unregisterListener(this)
    }

    override fun onLocationChanged(location: Location) {
        val latLng = LatLng(location.latitude, location.longitude)
        currentLatLng = latLng
        updateGpsGeoJson(latLng)
        if (followGps) {
            mapLibreMap?.moveCamera(CameraUpdateFactory.newLatLng(latLng))
        }
    }

    override fun onSensorChanged(event: SensorEvent) {
        if (event.sensor.type != Sensor.TYPE_ROTATION_VECTOR) return
        val now = System.currentTimeMillis()
        if (now - lastCompassMs < 140L) return

        SensorManager.getRotationMatrixFromVector(rotationMatrix, event.values)
        SensorManager.getOrientation(rotationMatrix, orientationAngles)
        val azimuth = ((Math.toDegrees(orientationAngles[0].toDouble()) + 360.0) % 360.0).toFloat()

        val delta = abs(azimuth - lastHeadingDrawn).let { if (it > 180f) 360f - it else it }
        if (delta >= 4f) {
            lastHeadingDrawn = azimuth
            lastCompassMs = now
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit

    override fun onStart() {
        super.onStart()
        binding.mapView.onStart()
    }

    override fun onResume() {
        super.onResume()
        binding.mapView.onResume()
        startLocationAndCompass()
    }

    override fun onPause() {
        stopLocationAndCompass()
        binding.mapView.onPause()
        super.onPause()
    }

    override fun onStop() {
        binding.mapView.onStop()
        super.onStop()
    }

    override fun onLowMemory() {
        super.onLowMemory()
        binding.mapView.onLowMemory()
    }

    override fun onDestroy() {
        binding.mapView.onDestroy()
        super.onDestroy()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        binding.mapView.onSaveInstanceState(outState)
    }
}
