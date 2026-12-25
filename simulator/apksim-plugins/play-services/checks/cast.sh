start --fresh
shown 'Cast. Disconnected'
shown 'state 2'
drive 'permission grant android.permission.POST_NOTIFICATIONS' 'tap 60 96' >/dev/null
shown 'Living Room TV'
sleep 1 # the dialog comes up
tap 'Living Room TV' 'Cast. Connected'
tap LOAD 'playing One'
says 'One — Casting to Living Room TV' notifications
tap PAUSE 'paused One'
drive 'cast play' >/dev/null
shown 'playing One'
says 'session=connected on="Living Room TV" app=CC1AD845 volume=50 media=playing' cast
drive 'tap 60 96' >/dev/null
shown 'STOP CASTING'
sleep 1
tap 'STOP CASTING' 'ended 0'
says 'session=none' cast
