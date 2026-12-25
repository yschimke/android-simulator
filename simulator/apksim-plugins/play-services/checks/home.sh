start --fresh
tap 'ADD DEVICE' Lamp
sleep 1 # the sheet comes up
tap CANCEL 'not added 16'
drive 'matter next vendor=0xFFF2 product=0x8001 type=0x10a room=Hall Plug' >/dev/null
tap 'ADD DEVICE' Plug
sleep 1
tap ADD 'added Plug 65522 32769 266 in Hall token null'
drive 'matter screen ok' >/dev/null
tap 'ADD TO MY HOME' 'token token-1'
tap 'SHARE DEVICE' 'shared -1'
says 'shared=[Lamp]' matter
tap 'THREAD NETWORK' none
drive 'thread new HomeNet' >/dev/null
tap 'THREAD NETWORK' HomeNet
sleep 1
tap ALLOW 'network HomeNet'
