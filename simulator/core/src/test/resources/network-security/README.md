Test certificates for `CleartextGate`/`TrustGate` tests (not secrets: generated for tests only, valid 100 years).

- `ca.pem` / `ca.der`: "Simulator Test CA", which issued the server certificate.
- `other-ca.pem`: "Other Test CA", which issued nothing here.
- `server.p12` (password `changeit`): `CN=localhost`, SAN `localhost` and `127.0.0.1`, with its chain.

Regenerate with openssl: a self-signed CA, a server key and CSR signed by it with
`subjectAltName=DNS:localhost,IP:127.0.0.1` and `extendedKeyUsage=serverAuth`, exported to PKCS12.

`ca.pem` is also `samples/network/src/main/res/raw/simulator_test_ca.pem`, the network sample's
`@raw` trust anchor. Regenerating it means copying it there too.

`cross/`: a cross-signed path. `intA.pem` and `intB.pem` are one intermediate ("Cross
Intermediate", one key) signed by `rootA.pem` and `rootB.pem`; `leaf.pem` (`cross.example`) is
signed by that intermediate's key, so either can issue it. `intBExpired.pem` is the same
intermediate signed by `rootB.pem` but valid only during 2020 (made with `openssl ca -startdate
-enddate`). Generated the same way, keys discarded.
