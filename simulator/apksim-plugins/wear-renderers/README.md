# The wear-renderers plugin

android-simulator's own renderers for Wear tiles and widgets, in place of apksim's: what `tile show COMPONENT` puts on
the watch is drawn by the same code that draws it in the simulator itself.

```bash
android-simulator APP.apk --backend aglose --launcher --wear-renderers   # it is in the distribution
./gradlew :simulator-apksim-plugin-wear-renderers:jar
apksim --device watch --plugin simulator/apksim-plugins/wear-renderers/build/libs/wear-renderers.jar APP.apk
```

`tile` then answers `shown by android-simulator requests=N`. Without the plugin, or for what it does not take, apksim
draws as it always does.

**How it works.** `WearRenderersPlugin` gives apksim a `TileRenderer` (`dev.apksim.plugin`), and a tile or a widget
that is shown is a `TilePage` or a `WidgetPage`. These hold `:simulator-wear`'s `TileClient` and `WidgetClient`, whose
classes the jar has as they are: `RendererHost` is what they ask of the runtime they are in, and `RendererPage` answers
it here. The jar also has its own copies of the AndroidX libraries that draw, so only parcels cross to the app, and an
app that R8 shrank is drawn too. It has no renderer of Google's.

**What is not done**
- Health values in a tile or widget are the simulator's defaults. apksim's `heart-rate` and `steps` do not reach them.
- A widget is not told that it was added or removed, so one that waits for that shows nothing.
- An image that a widget names by its address is not fetched.
- A widget with an operation that AndroidX's player does not offer is refused, as in the simulator itself; `tile` says which.
- Watch faces. `watchface` of apksim takes a runtime for the Watch Face Format from any package, a plugin's too.

`check.sh OUT_DIR` draws the tile and the widgets of `samples/wearsysui`, and presses the tile's button.
