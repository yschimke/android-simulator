test_options=(--start-activities)

# Purchases: on the screen, after another launch, from outside, and products from a file.
start --fresh
shown 'connected 0'
tap Coin 'Nothing is paid.'
tap CANCEL 'updated 1 []'
tap Coin 'Nothing is paid.'
drive rotate 'wait 500' >/dev/null
shown 'Nothing is paid.'
tap 'PAY LATER' 'updated 0 [coin pending]'
drive 'billing complete coin' >/dev/null
shown 'updated 0 [coin purchased order]'
stop
start
shown 'connected 0'
tap Owned 'owned 0 [coin purchased order]'
drive 'billing grant pro subs' >/dev/null
shown 'updated 0 [pro purchased renewing order]'
says 'already bought' 'billing grant pro subs'
stop
echo '[{"id":"pro","type":"subs","title":"Everything","price":"$2.50"}]' >"$out/products.json"
start --fresh --jvm "-Dapksim.play.products=$out/products.json"
shown 'connected 0'
tap Coin 'details 0 none'
tap Subscribe Everything
tap BUY 'updated 0 [pro purchased renewing order]'
stop

# An update: kept, turned down, downloaded, and made at once.
start --fresh
shown 'connected 0'
drive 'update available 5 staleness=3' >/dev/null
stop
start
shown 'connected 0'
tap 'Look for update' 'update 2 version=5 status=0 staleness=3'
tap 'Update meanwhile' 'Nothing is installed.'
tap 'NO THANKS' 'flow 0'
tap 'Look for update' 'update 2 version=5'
tap 'Update meanwhile' 'Nothing is installed.'
drive rotate 'wait 500' >/dev/null
shown 'Nothing is installed.'
tap UPDATE 'install 11'
drive rotate 'wait 500' >/dev/null
tap Restart 'install 4'
drive 'update available 6 immediate' >/dev/null
tap 'Look for update' 'update 2 version=6 status=0 staleness=null priority=0 flexible=false immediate=true'
tap 'Update now' 'before going on'
tap UPDATE 'flow -1'
says available=none update
tap Review 'Rate this app'
tap SUBMIT reviewed
says 'launched=1 submitted=1' review
stop

start --fresh
shown 'connected 0'
tap Integrity 'token apksim-test-integrity.'
tap 'Put right' 'Fix a problem with this device.'
tap 'NOT NOW' 'dialog 2'
tap Integrity 'token apksim-test-integrity.'
tap 'Put right' 'Fix a problem with this device.'
tap FIX 'dialog 3'
says 'device=strong app=recognized license=licensed' integrity
drive 'integrity fail TOO_MANY_REQUESTS' >/dev/null
tap Integrity 'integrity -8'
