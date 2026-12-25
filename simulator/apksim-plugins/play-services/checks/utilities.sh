test_options=(--start-activities)

start --fresh --jvm -Dapksim.play.referrer=utm_source=news
shown ready
tap Referrer 'referrer utm_source=news'
tap Ads 'ads '
ids="$(drive adid)"
tap Keep 'stored 6'
stop
start
shown ready
[[ "$(drive adid)" == "$ids" ]] || fail "other ids after another launch: $ids, then $(drive adid)"
tap Kept 'kept [token=secret]'
tap 'Scan code' "The code's text"
drive "tap-text The code's text" 'wait 300' 'type typed' 'wait 300' >/dev/null
tap SCAN 'scanned 256 7 typed'
tap 'Scan code' "The code's text"
drive rotate 'wait 500' >/dev/null
shown "The code's text"
[[ "$(drive nodes | grep -o 'Scan a code for' | wc -l)" == 1 ]] || fail 'two screens after a rotation'
drive 'scan code https://example.com' >/dev/null
shown 'scanned 256 8 https://example.com'
drive rotate 'wait 500' >/dev/null
tap 'Ask for SMS' 'waiting to ask'
drive 'sms 555 Your code is 1234' >/dev/null
shown 'to read this message?'
tap ALLOW 'consent Your code is 1234'
