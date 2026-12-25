start --fresh
tap DISCOVER 'discover 8029'
for permission in NEARBY_WIFI_DEVICES BLUETOOTH_SCAN BLUETOOTH_ADVERTISE ACCESS_COARSE_LOCATION ACCESS_FINE_LOCATION; do
  drive "permission grant android.permission.$permission" >/dev/null
done
drive 'nearby add Alice' >/dev/null
tap DISCOVER 'found Alice ee.schimke.composeai.samples.play.nearby'
tap CONNECT 'result 0'
tap SEND 'transfer 1 5/5'
says '"Alice" connected' nearby
says 'sent=[Alice bytes "hello"]' nearby
drive 'nearby send Alice good day' >/dev/null
shown 'payload 1 good day'
tap ADVERTISE 'advertise 0'
drive 'nearby add Bob' 'nearby connect Bob' >/dev/null
shown 'asked by Bob'
drive 'nearby disconnect Alice' >/dev/null
shown disconnected
says 'advertising=none discovering=none' 'tap-text STOP' 'wait 500' nearby
