# Venues map

A Google Maps app (`play-services-maps`) for the simulator's maps (see
[docs/SIMULATOR.md, "Map tiles"](../../docs/SIMULATOR.md#map-tiles)). Play services does not run
in the simulator: its `MapView` is shadowed, and the simulator draws the `GoogleMap` the app builds.

| Part | Exercises |
| --- | --- |
| `MapView` with `onCreate` … `onDestroy` and `getMapAsync` | the `MapView` shadow, which mounts the simulator's map and hands the app a `GoogleMap` |
| four venues in London | `addMarker` with titles, and `setOnMarkerClickListener` (the status line shows "Selected <title>") |
| the walk between them | `addPolyline` |
| the main hall | `addCircle` with a stroke and fill, 400 m |
| Zoom in / Zoom out / Rotate / Fit | `CameraUpdateFactory.zoomIn`, `zoomOut`, `newCameraPosition` with a bearing, `newLatLngBounds` |

```
./gradlew :simulator-cli:installDist :samples:maps:assembleDebug
simulator/cli/build/install/android-simulator/bin/android-simulator \
    samples/maps/build/outputs/apk/debug/maps-debug.apk --map-tiles osm
```

Without `--map-tiles` the map is a grid; with `--map-tiles osm` the venues sit on OpenStreetMap's
tiles, which turn with the camera's bearing. Driven over the control channel (`--control stdio`),
`{"cmd":"tap","text":"Rotate"}` turns the map 45°, `{"cmd":"maps","action":"state"}` reports the
camera and overlays, and `{"cmd":"maps","action":"tapMarker","markerId":"m4"}` taps the Barbican's
marker.
