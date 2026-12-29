# The model as a device's state has it before the app's first line, and then as commands do.
genai() { drive "genai $(printf %s "$1" | base64 -w0)"; }

cat >"$out/state.json" <<'EOF'
{"genai": {"status": "downloadable", "modelName": "nano-v3", "tokenLimit": 1234, "tokensPerSecond": 0, "rules": [
  {"match": "weather in (\\w+)", "reply": {"functionCalls": [{"name": "weather", "arguments": {"city": "$1", "days": 1}}]}},
  {"after": "weather", "reply": {"text": "It is ${degrees} in ${city}."}},
  {"match": "^Hello", "reply": {"text": "Hi there"}}]}}
EOF
start --fresh --plugin-opt "play-services.state=$out/state.json"
shown 'status 1'
tap Download 'download [started, completed]'
tap Status 'status 3'
tap About 'about [nano-v3, 1234, true]'
tap Count 'tokens 2'
tap Hello 'said Hi there'
tap Weather 'weather It is -3 in Tallinn.'
genai '{"rules": [], "replies": [{"text": "Once upon a time there was a phone"}], "tokensPerSecond": 40}' >"$out/set.txt"
! grep -qi error "$out/set.txt" || fail "refused: $(cat "$out/set.txt")"
tap Stream 'streamed Once upon a time there was a phone'
# A prompt with no canned answer waits for a `respond`, and is told of on stderr.
drive 'tap-text Hello' >/dev/null
for _ in $(seq 1 40); do
  grep -q '^\[genai\] .*"op":"request"' "$out/runtime-1.log" && break
  sleep 0.25
done
id="$(grep '^\[genai\] .*"op":"request"' "$out/runtime-1.log" | tail -1 | grep -o '"promptId":[0-9]*' | cut -d: -f2)"
[[ -n "$id" ]] || fail 'no event of a prompt that waits'
genai "{\"op\": \"respond\", \"promptId\": $id, \"text\": \"From outside\"}" >/dev/null
shown 'said From outside'
genai '{"status": "unavailable"}' >/dev/null
tap Status 'status 0'
[[ "$(genai '{"status": "maybe"}')" == *'status is one of'* ]] || fail 'a status that is none'
# Its tests begin with this one, each: what the last did to the model is gone.
echo '{"genai": {"status": "available"}}' >"$out/tests.json"
test_options=(--plugin-opt "play-services.state=$out/tests.json")
