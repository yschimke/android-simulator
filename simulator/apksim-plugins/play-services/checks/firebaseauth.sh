# With the firebase-auth plugin (../../firebase-auth), which PLUGIN_AUTH names another build of.
auth=(--plugin "${PLUGIN_AUTH:-$here/../firebase-auth/build/libs/firebase-auth.jar}")
test_options=("${auth[@]}")

start --fresh "${auth[@]}"
shown 'start anonymous' # from Application.onCreate
drive 'google choose first' >/dev/null
tap Google 'google test.user@example.com Test User'
tap Token 'token aud=demo-fixture by=google.com signed=false'
says '"on":true,"wiring":"wired","projectId":"demo-fixture"' firebase-auth
says '"signedIn":"' firebase-auth
stop
start "${auth[@]}"
shown 'start test.user@example.com Test User'
tap Token 'token aud=demo-fixture by=google.com' # the account is kept too
tap Register 'registered grace@example.com'
tap 'Wrong password' 'failed FirebaseAuthInvalidCredentialsException'
drive 'firebase-auth off' >/dev/null
tap Password 'failed'
stop
start "${auth[@]}"
says '"on":false,"wiring":"wired"' firebase-auth
drive 'firebase-auth on' >/dev/null
tap Password 'password grace@example.com'
tap 'Sign out' 'signed out'
says '"signedIn":null' firebase-auth
stop
start --fresh "${auth[@]}" --plugin-opt firebase-auth.on=false
says '"on":false,"wiring":"off"' firebase-auth
says '"on":true,"wiring":"wired"' 'firebase-auth on'
