package ee.schimke.composeai.samples.maps

import android.app.Activity
import android.graphics.Color
import android.os.Bundle
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowInsets
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import com.google.android.gms.maps.CameraUpdateFactory
import com.google.android.gms.maps.GoogleMap
import com.google.android.gms.maps.MapView
import com.google.android.gms.maps.MapsInitializer
import com.google.android.gms.maps.model.CameraPosition
import com.google.android.gms.maps.model.CircleOptions
import com.google.android.gms.maps.model.LatLng
import com.google.android.gms.maps.model.LatLngBounds
import com.google.android.gms.maps.model.MarkerOptions
import com.google.android.gms.maps.model.PolylineOptions

/**
 * A `MapView` of conference venues in London: a marker per venue, the walk between them as a
 * polyline, and a circle around the main hall. The buttons move the camera (zoom, rotate by 45°,
 * fit the venues), and a tapped marker's title shows in the status line.
 */
class VenuesMapActivity : Activity() {

  private lateinit var mapView: MapView
  private lateinit var status: TextView
  private var map: GoogleMap? = null

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    MapsInitializer.initialize(applicationContext)
    status = TextView(this).apply { text = "Loading map" }
    mapView = MapView(this)
    mapView.onCreate(savedInstanceState)

    val buttons =
      LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        addView(button("Zoom in") { it.animateCamera(CameraUpdateFactory.zoomIn()) })
        addView(button("Zoom out") { it.animateCamera(CameraUpdateFactory.zoomOut()) })
        addView(
          button("Rotate") {
            val camera = it.cameraPosition
            it.moveCamera(
              CameraUpdateFactory.newCameraPosition(
                CameraPosition.Builder(camera).bearing((camera.bearing + 45f) % 360f).build(),
              ),
            )
          },
        )
        addView(button("Fit") { fit(it) })
      }
    setContentView(
      LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        // Edge to edge (targetSdk 36): keep the buttons clear of the status and navigation bars.
        setOnApplyWindowInsetsListener { view, insets ->
          val bars = insets.getInsets(WindowInsets.Type.systemBars())
          view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
          insets
        }
        addView(buttons, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        addView(status, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        addView(mapView, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
      },
    )

    mapView.getMapAsync { googleMap ->
      map = googleMap
      for (venue in VENUES) {
        googleMap.addMarker(MarkerOptions().position(venue.position).title(venue.name))
      }
      googleMap.addPolyline(
        PolylineOptions().addAll(VENUES.map { it.position }).color(Color.BLUE).width(8f),
      )
      googleMap.addCircle(
        CircleOptions()
          .center(VENUES.first().position)
          .radius(400.0)
          .strokeColor(Color.RED)
          .fillColor(0x33FF0000),
      )
      googleMap.setOnMarkerClickListener { marker ->
        status.text = "Selected ${marker.title}"
        false
      }
      googleMap.moveCamera(CameraUpdateFactory.newLatLngZoom(VENUES.first().position, 13f))
      status.text = "${VENUES.size} venues"
    }
  }

  private fun button(label: String, action: (GoogleMap) -> Unit) =
    Button(this).apply {
      text = label
      isAllCaps = false
      setOnClickListener { map?.let(action) }
    }

  private fun fit(map: GoogleMap) {
    val bounds = LatLngBounds.builder().apply { VENUES.forEach { include(it.position) } }.build()
    map.moveCamera(CameraUpdateFactory.newLatLngBounds(bounds, 64))
  }

  override fun onStart() {
    super.onStart()
    mapView.onStart()
  }

  override fun onResume() {
    super.onResume()
    mapView.onResume()
  }

  override fun onPause() {
    mapView.onPause()
    super.onPause()
  }

  override fun onStop() {
    mapView.onStop()
    super.onStop()
  }

  override fun onDestroy() {
    mapView.onDestroy()
    super.onDestroy()
  }

  override fun onSaveInstanceState(outState: Bundle) {
    super.onSaveInstanceState(outState)
    mapView.onSaveInstanceState(outState)
  }

  private class Venue(val name: String, val position: LatLng)

  private companion object {
    val VENUES =
      listOf(
        Venue("Business Design Centre", LatLng(51.5365, -0.1061)),
        Venue("King's Cross", LatLng(51.5308, -0.1238)),
        Venue("British Library", LatLng(51.5299, -0.1277)),
        Venue("Barbican", LatLng(51.5202, -0.0938)),
      )
  }
}
