start --fresh
shown 'initialized [READY]'
tap BANNER 'banner impression'
shown 'Test ad\nca-app-pub-3940256099942544/9214589741'
drive 'tap 411 1000' >/dev/null
shown 'banner clicked'
tap 'LOAD REWARDED' 'rewarded loaded 10 coins'
tap 'SHOW REWARDED' WATCH
tap WATCH 'rewarded dismissed'
tap 'LOAD INTERSTITIAL' 'interstitial loaded'
tap 'SHOW INTERSTITIAL' CLOSE
tap CLOSE 'interstitial dismissed'
tap 'LOAD NATIVE' 'native listener loaded'
tap 'SHOW NATIVE' 'native impression'
tap INSTALL 'native clicked'
