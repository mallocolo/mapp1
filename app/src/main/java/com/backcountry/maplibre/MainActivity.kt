package com.backcountry.maplibre

import android.Manifest
import android.annotation.SuppressLint
import android.content.pm.PackageManager
import android.graphics.Color
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Bundle
import android.view.View
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.backcountry.maplibre.databinding.ActivityMainBinding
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
import java.io.File
import kotlin.math.abs

class MainActivity : AppCompatActivity(), LocationListener, SensorEventListener {

    private lateinit var binding: ActivityMainBinding
    private lateinit var assetHelper: AssetHelper

    private var mapLibreMap: MapLibreMap? = null
    private var styleLoaded: Style? = null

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

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { granted ->
        if (granted[Manifest.permission.ACCESS_FINE_LOCATION] == true) {
            startLocationAndCompass()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // Must be initialized before inflating MapView
        MapLibre.getInstance(this)

        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        assetHelper = AssetHelper(this).apply { ensureOfflineFolders() }
        locationManager = getSystemService(LOCATION_SERVICE) as LocationManager
        sensorManager = getSystemService(SENSOR_SERVICE) as SensorManager
        rotationSensor = sensorManager.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)

        binding.mapView.onCreate(savedInstanceState)
        setupToggles()
        initMap()
        requestLocationIfNeeded()
    }

    private fun initMap() {
        val styleUri = assetHelper.prepareStyleJson()
        val missingFiles = listOf(
            File(assetHelper.externalBaseDir, "maps/lario_base.pmtiles"),
            File(assetHelper.externalBaseDir, "contours/lario_contours.pmtiles"),
            File(assetHelper.externalBaseDir, "dem/lario_dem.pmtiles")
        ).filterNot { it.exists() }

        binding.txtStatus.text = if (missingFiles.isEmpty()) {
            "Offline PMTiles ready (${assetHelper.externalBaseDir.absolutePath})"
        } else {
            "Missing in ${assetHelper.externalBaseDir.absolutePath}:\n" +
                missingFiles.joinToString("\n") { it.name }
        }

        binding.mapView.getMapAsync { map ->
            mapLibreMap = map
            map.setMinZoomPreference(8.0)
            map.setMaxZoomPreference(18.0)
            map.setMaxPitchPreference(0.0)
            map.cameraPosition = CameraPosition.Builder()
                .target(LatLng(45.84, 9.29))
                .zoom(12.0)
                .build()

            map.setStyle(Style.Builder().fromUri(styleUri)) { style ->
                styleLoaded = style
                assetHelper.loadSvgBitmaps(48).forEach { (id, bmp) ->
                    style.addImage(id, bmp)
                }
                setupGpsSourceAndLayers(style)
                applyAllStates(style)
            }
        }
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
            permissionLauncher.launch(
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
