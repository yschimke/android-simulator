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

## Network security config

[`network_security_config.xml`](src/main/res/xml/network_security_config.xml) permits cleartext
only to `127.0.0.1`, `localhost` and `10.0.2.2`. The same hosts also trust a private CA,
[`res/raw/simulator_test_ca.pem`](src/main/res/raw/simulator_test_ca.pem), the way an app trusts its
staging server's. That CA is the simulator's test CA, so the test server certificate it issued (CN
`localhost`, SAN `localhost` and `127.0.0.1`) gives you a TLS server to try it on:

```sh
R=simulator/core/src/test/resources/network-security
openssl pkcs12 -in $R/server.p12 -passin pass:changeit -nodes -out build/server.pem
openssl s_server -accept 8443 -cert build/server.pem -www &
```

Fetching `https://localhost:8443/` answers 200, because the config trusts the CA for `localhost`.
`https://127.0.0.2:8443/` falls back to the base config, where only the system CAs count. It fails
as it would on a phone: `CertPathValidatorException: Trust anchor for certification path not
found.` `{"id":1,"cmd":"networkSecurity","host":"localhost"}` shows the config each host gets,
including the CA's subject and any refused handshakes
([`docs/SIMULATOR.md`](../../docs/SIMULATOR.md#network-security-config)).
