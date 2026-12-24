package ee.schimke.composeai.samples.car

import android.content.Intent
import android.text.SpannableString
import android.text.Spanned
import androidx.car.app.CarAppService
import androidx.car.app.CarContext
import androidx.car.app.CarToast
import androidx.car.app.Screen
import androidx.car.app.Session
import androidx.car.app.model.Action
import androidx.car.app.model.ActionStrip
import androidx.car.app.model.CarColor
import androidx.car.app.model.CarIcon
import androidx.car.app.model.CarLocation
import androidx.car.app.model.Distance
import androidx.car.app.model.DistanceSpan
import androidx.car.app.model.ForegroundCarColorSpan
import androidx.car.app.model.GridItem
import androidx.car.app.model.GridTemplate
import androidx.car.app.model.Header
import androidx.car.app.model.ItemList
import androidx.car.app.model.ListTemplate
import androidx.car.app.model.Pane
import androidx.car.app.model.PaneTemplate
import androidx.car.app.model.Place
import androidx.car.app.model.PlaceListMapTemplate
import androidx.car.app.model.Row
import androidx.car.app.model.Template
import androidx.car.app.model.Toggle
import androidx.car.app.validation.HostValidator

/** The car app: one session, which opens on [RoomsScreen]. */
class RoomsCarAppService : CarAppService() {
  // Any host: the simulator's car host is not a known Android Auto or AAOS host.
  override fun createHostValidator(): HostValidator = HostValidator.ALLOW_ALL_HOSTS_VALIDATOR

  override fun onCreateSession(): Session =
    object : Session() {
      override fun onCreateScreen(intent: Intent): Screen = RoomsScreen(carContext)
    }
}

/** The house, shared by the screens. */
object House {
  val lights = linkedMapOf("Living room" to true, "Kitchen" to false, "Bedroom" to false)
  var away = false
  val modes = listOf("Home", "Night", "Vacation")
  var mode = 0
}

/** A [ListTemplate] of rooms, a "Mode" row, an "Away" toggle row, and "Scenes" in the strip. */
class RoomsScreen(carContext: CarContext) : Screen(carContext) {
  override fun onGetTemplate(): Template {
    val list = ItemList.Builder()
    for ((room, on) in House.lights) {
      list.addItem(
        Row.Builder()
          .setTitle(room)
          .addText(if (on) "Lights on" else "Lights off")
          .setOnClickListener { screenManager.push(RoomScreen(carContext, room)) }
          .build(),
      )
    }
    list.addItem(
      Row.Builder()
        .setTitle("Mode")
        .addText(House.modes[House.mode])
        .setOnClickListener { screenManager.push(ModeScreen(carContext)) }
        .build(),
    )
    list.addItem(
      Row.Builder()
        .setTitle("Places")
        .setBrowsable(true)
        .setOnClickListener { screenManager.push(PlacesScreen(carContext)) }
        .build(),
    )
    list.addItem(
      Row.Builder()
        .setTitle("Away")
        .setToggle(
          Toggle.Builder { checked ->
              House.away = checked
              invalidate()
            }
            .setChecked(House.away)
            .build(),
        )
        .build(),
    )
    return ListTemplate.Builder()
      .setHeader(Header.Builder().setTitle("Rooms").setStartHeaderAction(Action.APP_ICON).build())
      .setSingleList(list.build())
      .setActionStrip(
        ActionStrip.Builder()
          .addAction(
            Action.Builder()
              .setTitle("Scenes")
              .setOnClickListener { screenManager.push(ScenesScreen(carContext)) }
              .build(),
          )
          .build(),
      )
      .build()
  }
}

/**
 * A [PaneTemplate] for one room, with a picture, an action that switches its lights and one that is
 * off while they are.
 */
class RoomScreen(carContext: CarContext, private val room: String) : Screen(carContext) {
  override fun onGetTemplate(): Template {
    val on = House.lights.getValue(room)
    val pane =
      Pane.Builder()
        .addRow(Row.Builder().setTitle("Lights").addText(if (on) "On" else "Off").build())
        .setImage(CarIcon.APP_ICON)
        .addAction(
          Action.Builder()
            .setTitle(if (on) "Turn off" else "Turn on")
            .setOnClickListener {
              House.lights[room] = !on
              invalidate()
            }
            .build(),
        )
        .addAction(
          Action.Builder()
            .setTitle("Dim")
            .setEnabled(on)
            .setOnClickListener {
              CarToast.makeText(carContext, "$room dimmed", CarToast.LENGTH_SHORT).show()
            }
            .build(),
        )
        .build()
    return PaneTemplate.Builder(pane)
      .setHeader(Header.Builder().setTitle(room).setStartHeaderAction(Action.BACK).build())
      .build()
  }
}

/** A [GridTemplate] of scenes; picking one shows a toast. */
class ScenesScreen(carContext: CarContext) : Screen(carContext) {
  override fun onGetTemplate(): Template {
    val list = ItemList.Builder()
    for (scene in listOf("Arrive home", "Movie night", "Good night")) {
      list.addItem(
        GridItem.Builder()
          .setTitle(scene)
          .setImage(CarIcon.APP_ICON)
          .setOnClickListener {
            CarToast.makeText(carContext, "$scene started", CarToast.LENGTH_SHORT).show()
          }
          .build(),
      )
    }
    list.addItem(GridItem.Builder().setTitle("Away").setLoading(true).build())
    return GridTemplate.Builder()
      .setHeader(Header.Builder().setTitle("Scenes").setStartHeaderAction(Action.BACK).build())
      .setSingleList(list.build())
      .build()
  }
}

/** A selectable [ListTemplate]: its rows have no clicks, the list's selection listener picks. */
class ModeScreen(carContext: CarContext) : Screen(carContext) {
  override fun onGetTemplate(): Template {
    val list =
      ItemList.Builder()
        .setOnSelectedListener { index ->
          House.mode = index
          invalidate()
        }
        .setSelectedIndex(House.mode)
    for (mode in House.modes) list.addItem(Row.Builder().setTitle(mode).build())
    return ListTemplate.Builder()
      .setHeader(Header.Builder().setTitle("Mode").setStartHeaderAction(Action.BACK).build())
      .setSingleList(list.build())
      .build()
  }
}

/**
 * A [PlaceListMapTemplate] whose rows have spanned text — a [DistanceSpan] and a
 * [ForegroundCarColorSpan], as a point-of-interest app writes them — and a place each, which the
 * host's map shows beside the anchor. Picking a place navigates to it ([CarContext.startCarApp]
 * with [CarContext.ACTION_NAVIGATE]), which the car's navigation app answers.
 */
class PlacesScreen(carContext: CarContext) : Screen(carContext) {
  override fun onGetTemplate(): Template {
    val list = ItemList.Builder()
    val halls = listOf(Triple("Hall A", 1.0, 51.51 to -0.09), Triple("Hall B", 2.5, 51.49 to -0.12))
    for ((name, km, at) in halls) {
      val detail = SpannableString("  \u00b7 $name")
      detail.setSpan(
        DistanceSpan.create(Distance.create(km, Distance.UNIT_KILOMETERS)),
        0,
        1,
        Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
      )
      detail.setSpan(
        ForegroundCarColorSpan.create(CarColor.BLUE),
        0,
        1,
        Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
      )
      list.addItem(
        Row.Builder()
          .setTitle(name)
          .addText(detail)
          .setMetadata(
            androidx.car.app.model.Metadata.Builder()
              .setPlace(Place.Builder(CarLocation.create(at.first, at.second)).build())
              .build(),
          )
          .setOnClickListener {
            carContext.startCarApp(
              Intent(
                CarContext.ACTION_NAVIGATE,
                android.net.Uri.parse("geo:0,0?q=${at.first},${at.second}"),
              ),
            )
          }
          .build(),
      )
    }
    return PlaceListMapTemplate.Builder()
      .setTitle("Places")
      .setHeaderAction(Action.BACK)
      .setAnchor(Place.Builder(CarLocation.create(51.5, -0.1)).build())
      .setItemList(list.build())
      .build()
  }
}
