# Network sample

One screen: a URL field, **Get** and **Post** buttons, and the response below them. It fetches with
OkHttp 5 (`okhttp-android`, as the Home Assistant app does), so it is the app to try the network
inspector on ([`docs/SIMULATOR.md`](../../docs/SIMULATOR.md#inspecting-traffic)).

```sh
./gradlew :samples:network:assembleDebug :simulator-cli:installDist
python3 -m http.server 8765 &   # anything answering on the default URL, http://127.0.0.1:8765/hello
simulator/cli/build/install/android-simulator/bin/android-simulator \
  samples/network/build/outputs/apk/debug/network-debug.apk --inspect-network
```

In the window, Tools → Network Inspector lists each exchange; Save HAR writes one for Chrome
DevTools. Over the control channel (`--control stdio`), tap `GET`, then send
`{"id":1,"cmd":"http"}` and `{"id":2,"cmd":"http","exchange":1}`.

For Wireshark, add `--pcap build/network.pcapng` (or send `{"id":3,"cmd":"pcap","path":"…"}`) and
open the file once the app has fetched.
