test_options=(--permissions grant)

start --fresh --permissions grant
shown 'TOKEN '
token="$(drive 'fcm token' | sed 's/.*-> //')"
[[ -n "$token" && "$token" != none ]] || fail 'no token'
drive 'fcm {"message":{"data":{"a":"hello world"},"android":{"priority":"high"}}}' >/dev/null
shown 'MESSAGE {a=hello world}'
drive 'fcm {"notification":{"title":"In front"},"data":{"b":"1"}}' >/dev/null
shown 'MESSAGE {b=1}'
! drive notifications | grep -q 'In front' || fail 'a notification for the app in front'
drive home 'fcm {"notification":{"title":"Behind","body":"home"}}' >/dev/null
for _ in $(seq 1 20); do
  said="$(drive notifications)"
  grep -q Behind <<<"$said" && break
  sleep 0.25
done
grep -q Behind <<<"$said" || fail "no notification behind the home screen: $said"
stop
start --permissions grant
shown "TOKEN $token"
