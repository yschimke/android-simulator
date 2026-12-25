start --fresh
shown 'ready true'
tap 'Buy with Google Pay' 'Total  12.00 USD'
shown 'Nothing is charged.'
tap PAY examplePaymentMethodToken
tap 'Buy with Google Pay' 'Nothing is charged.'
tap CANCEL 'pay canceled'
tap 'REFUSED ONCE' 'Total  15.00 USD'
drive 'rotate right' 'wait 1000' >/dev/null
shown 'Total  15.00 USD'
tap CONTINUE 'Try another card'
tap CONTINUE shippingOptionData
tap 'SAVE PASS' 'genericObjects 1234.ticket'
tap ADD 'saved -1'
tap 'SCAN CARD' '12/2030'
tap 'USE THIS CARD' 'scanned 4111111111111111'
says 'paid=2 passes=ask saved=[genericObjects 1234.ticket]' pay
