accounts=(--jvm '-Dapksim.google.accounts=ada.lovelace@example.com grace@example.com')
test_options=("${accounts[@]}")

start --fresh "${accounts[@]}"
tap Legacy 'ada.lovelace@example.com'
drive rotate 'wait 1000' >/dev/null
shown 'Choose an account'
tap Grace 'legacy grace@example.com Grace id=true code=true aud=fixture.apps.googleusercontent.com'
stop
start "${accounts[@]}"
tap Silent 'legacy grace@example.com'
tap 'One Tap' 'Choose an account'
tap CANCEL 'failed 16'
tap 'Credential button' 'Choose an account'
tap 'Ada Lovelace' 'credential ada.lovelace@example.com Ada Lovelace aud=fixture.apps.googleusercontent.com nonce=n3'
tap 'Create passkey' 'Create a passkey for'
tap CREATE 'registered {'
stop
start "${accounts[@]}"
tap 'Use passkey' Passkey
tap Passkey 'signed {'
tap 'Leave restore key' 'left {'
key="$(drive 'google restore-key export' | grep -oE '[A-Za-z0-9_-]{100,}')" || fail 'no restore key'
stop
start --fresh "${accounts[@]}" --jvm "-Dapksim.google.restoreKey=$key"
tap Restore 'restored {'
stop
start --fresh
drive 'google accounts ada.lovelace@example.com grace@example.com' 'google choose grace@example.com' >/dev/null
tap Legacy 'legacy grace@example.com'
says 'accounts=[ada.lovelace@example.com, grace@example.com] choose=grace@example.com signed-in=grace@example.com' google
drive 'google choose cancel' >/dev/null
tap 'One Tap' 'failed 16'
says usage 'google choose nobody'
stop
start --jvm -Dapksim.google.accounts=none
tap 'Credential button' 'failed NoCredentialException'
tap Legacy 'failed 12501' # SIGN_IN_CANCELLED
