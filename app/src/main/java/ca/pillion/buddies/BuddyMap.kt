package ca.pillion.buddies

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import ca.pillion.data.BuddySpot
import org.maplibre.android.MapLibre
import org.maplibre.android.camera.CameraUpdateFactory
import org.maplibre.android.geometry.LatLng
import org.maplibre.android.geometry.LatLngBounds
import org.maplibre.android.maps.MapLibreMap
import org.maplibre.android.maps.MapView
import org.maplibre.android.maps.Style
import org.maplibre.android.style.expressions.Expression
import org.maplibre.android.style.layers.CircleLayer
import org.maplibre.android.style.layers.PropertyFactory
import org.maplibre.android.style.layers.SymbolLayer
import org.maplibre.android.style.sources.GeoJsonSource
import org.maplibre.geojson.Feature
import org.maplibre.geojson.FeatureCollection
import org.maplibre.geojson.Point

/** OpenStreetMap data, drawn by OpenFreeMap: free, no key or account. */
private const val STYLE = "https://tiles.openfreemap.org/styles/liberty"
private const val SOURCE = "buddies"

/** One dot on the map: the user ([me]) or a buddy, with its label. */
data class MapDot(val lat: Double, val lon: Double, val label: String, val me: Boolean = false)

fun BuddySpot.dot(label: String = name) = MapDot(lat, lon, label)

/**
 * A map with the user (amber) and buddies (blue), each labelled. It fits
 * everyone in view the first time they appear, then leaves the map where the
 * user puts it; "Show everyone" fits them again.
 */
@Composable
fun BuddyMap(dots: List<MapDot>, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var map by remember { mutableStateOf<MapLibreMap?>(null) }
    var style by remember { mutableStateOf<Style?>(null) }
    var fitted by remember { mutableStateOf(false) }
    var fitAgain by remember { mutableIntStateOf(0) }

    val view = remember {
        MapLibre.getInstance(context)
        MapView(context).apply {
            onCreate(null)
            getMapAsync { m ->
                map = m
                m.uiSettings.isRotateGesturesEnabled = false
                m.uiSettings.isTiltGesturesEnabled = false
                m.setStyle(Style.Builder().fromUri(STYLE)) { s ->
                    s.addSource(GeoJsonSource(SOURCE, FeatureCollection.fromFeatures(emptyArray<Feature>())))
                    s.addLayer(CircleLayer("buddy-dots", SOURCE).withProperties(
                        PropertyFactory.circleRadius(9f),
                        PropertyFactory.circleColor(Expression.switchCase(
                            Expression.get("me"), Expression.color(0xFFF5A524.toInt()), Expression.color(0xFF3B82F6.toInt()))),
                        PropertyFactory.circleStrokeWidth(2.5f),
                        PropertyFactory.circleStrokeColor(0xFFFFFFFF.toInt())))
                    s.addLayer(SymbolLayer("buddy-names", SOURCE).withProperties(
                        PropertyFactory.textField(Expression.get("label")),
                        PropertyFactory.textFont(arrayOf("Noto Sans Bold")),
                        PropertyFactory.textSize(15f),
                        PropertyFactory.textOffset(arrayOf(0f, 1.3f)),
                        PropertyFactory.textAnchor("top"),
                        PropertyFactory.textAllowOverlap(true),
                        PropertyFactory.textColor(0xFF111418.toInt()),
                        PropertyFactory.textHaloColor(0xFFFFFFFF.toInt()),
                        PropertyFactory.textHaloWidth(2f)))
                    style = s
                }
            }
        }
    }

    DisposableEffect(lifecycle) {
        val obs = LifecycleEventObserver { _, e ->
            when (e) {
                Lifecycle.Event.ON_START -> view.onStart()
                Lifecycle.Event.ON_RESUME -> view.onResume()
                Lifecycle.Event.ON_PAUSE -> view.onPause()
                Lifecycle.Event.ON_STOP -> view.onStop()
                else -> {}
            }
        }
        lifecycle.addObserver(obs)
        if (lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) view.onStart()
        if (lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) view.onResume()
        onDispose {
            lifecycle.removeObserver(obs)
            view.onPause(); view.onStop(); view.onDestroy()
        }
    }

    // New positions: move the dots; fit everyone in view the first time.
    LaunchedEffect(dots, style, fitAgain) {
        val s = style ?: return@LaunchedEffect
        val m = map ?: return@LaunchedEffect
        s.getSourceAs<GeoJsonSource>(SOURCE)?.setGeoJson(FeatureCollection.fromFeatures(dots.map { d ->
            Feature.fromGeometry(Point.fromLngLat(d.lon, d.lat)).apply {
                addStringProperty("label", d.label)
                addBooleanProperty("me", d.me)
            }
        }))
        if (dots.isEmpty() || (fitted && fitAgain == 0)) return@LaunchedEffect
        if (dots.size == 1) m.moveCamera(CameraUpdateFactory.newLatLngZoom(LatLng(dots[0].lat, dots[0].lon), 13.0))
        else m.moveCamera(CameraUpdateFactory.newLatLngBounds(
            LatLngBounds.Builder().includes(dots.map { LatLng(it.lat, it.lon) }).build(), 120))
        fitted = true
        fitAgain = 0
    }

    Box(modifier) {
        AndroidView({ view }, Modifier.fillMaxSize())
        if (dots.size > 1) Button({ fitAgain++ }, Modifier.align(Alignment.TopEnd).padding(8.dp),
            colors = ButtonDefaults.buttonColors(containerColor = Color(0xE6111418), contentColor = Color.White)) {
            Text("Show everyone")
        }
    }
}
