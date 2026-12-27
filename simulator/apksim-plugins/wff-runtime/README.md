# Watch Face Format runtime for apksim

Draws faces in the Watch Face Format on apksim's watch with the simulator's own player
(`DwfWatchFaceClient`), so no runtime from a watch image is needed. To apksim it is a package of its
own, as the runtime on a real watch is: `watchface show FACE.apk` finds its service.

```sh
./gradlew :simulator-apksim-plugin-wff-runtime:jar
apksim --device watch --plugin wff-runtime.jar \
  --jvm -Dcomposeai.simulator.dwfDir=COMPILED_DIR --control 7400 APP.apk
# then: watchface show FACE.apk | watchface style themeColor=1 | watchface set 0 battery
```

`COMPILED_DIR` holds what `ApkDwfCompilerMain` made from the face's APK (`compiled-manifest.json` and
the document). Several are separated by `:`.

The watch's side comes from androidx.wear.watchface: styles, complication slots with their default
sources, always-on mode and time. The document draws the slots itself.

Needs an apksim whose plugins share `org.json` and `org.xmlpull` with the runtime.

Not done:

- The compile step is separate, so a face is not compiled when it is shown.
- Faces with analog hands: the compiler writes the image they are drawn into as a PNG, which Android
  decodes read-only, so the player stops. The document must declare that image empty.
- Flavors, taps on parts of the document, and the highlight in a face editor.
- Not in the distribution, and not compared with a watch.
