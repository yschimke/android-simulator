# What each part answers

How the parts of the plugin work, what was guessed, and what is not there. Commands are apksim control commands; `android-simulator`'s own
(`billing`, `maps`, `cast` ...) are made of them (`AgloseGoogle.kt`).

## Location

`play-services-location`, on the device's simulated location.

- **Scope:** the last and the current location, updates (to a listener, a callback or a PendingIntent),
  availability, flush, geofences, the detected activity and the location settings check, on apksim's
  `location`. With only `ACCESS_COARSE_LOCATION`, coordinates are coarsened to a ~2000 m grid (accuracy `>=
  2000 m`, latitude clamped to `[-90, 90]`, longitude wrapped to `[-180, 180]`, fine-only fields stripped).
- **Updates (`LocationUpdates`):** the simulated device has one fix a second, so an app gets at most that. The
  request's interval, smallest distance, number of updates, duration, oldest first fix and granularity decide
  which fixes it is given. Its smallest interval does not: it is for fixes that another app's request makes
  come sooner. A callback that throws (the app shut its executor down) ends its request with a line in the
  log. Asking again with the same listener, callback or PendingIntent replaces the first request: a client
  then comes with a new binder and names the old one. The app's requests are changed and answered on the main
  thread, where fixes arrive. A permission taken away stops the fixes without an error, as the app would be
  restarted on a device.
- **The settings check** says yes while the device's location is on, else `RESOLUTION_REQUIRED` (6) with the
  location settings intent as its resolution. Play services shows a dialog of its own there, which is not
  drawn, and there is no location settings screen in apksim. While it is off (`settings put secure
  location_mode 0`) there is no last location either; the next simulated fix switches it on again, so switch
  it off after `location none`.
- **Geofences (`Geofences`):** judged at each fix, so a crossing is told within a second, where a device takes
  up to minutes. Entering, leaving, dwelling, the initial trigger, expiry and the limits (100 geofences, 5
  PendingIntents) are answered; those crossed at one fix come in one event per PendingIntent and transition.
  Status 1004 without the exact location, or without the location in the background for an app that targets
  Android 10. They end with the process, where a device keeps them until it is restarted. Switching the
  location off leaves them in place, where Play services removes them and sends an error event.
- **The detected activity (`DetectedActivities`)** is told from the speed of the simulated location: still at
  a fixed place or with none, walking, running (both on foot too), on a bicycle, in a vehicle. `location
  walk|run|bike|drive` or a GPX track changes it, always with confidence 100. Results come with the fixes, so
  with no location only the first one does. An app that asks for transitions is first told that the present
  activity began (a guess: not compared with a device).
- **The `gms-location` command (`LocationCommand`)** answers with the last location and what the app asked
  for: `location=51.5,-0.13 updates=1 activity=still confidence=100 from=speed activity-updates=0
  transitions=1 geofences=[home @51.5,-0.12 r=200.0 outside]`. `gms-location activity NAME|auto [CONFIDENCE]`
  says what the person does whatever the speed, until `auto` or the next test's setup; the app is told at
  once, also with no location. `gms-location geofence ID enter|exit|dwell` crosses one without moving the
  device, if the app asked for that crossing: only that event is sent, so a `dwell` comes without the `enter`
  before it on a device. With no location the event names the geofence's middle, or for `exit` a point just
  outside. The geofence then stays inside or outside until the device's place changes, as the fix a second at
  the same place would cross it back.
- **Calls (`LocationService`):** the client picks its calls by the features the service lists in the broker's
  answer. The ones listed make 21.x use the calls with a status callback; 18.0.0 uses the older ones
  (`LocationRequestUpdateData`, call 59). A call that is not answered is named in the log ("Play services: no
  answer to call N").
- **Not done:** mock mode, sleep segments, batched fixes (`setMaxUpdateDelayMillis` is read as none) and the
  priority, which changes nothing here.

## Firebase Cloud Messaging

The registration token, and messages. Nothing goes to Google.

- **Scope:** the registration token. `FirebaseMessaging.getToken`, `deleteToken` and `onNewToken` work, and
  topics with the clients that ask Play services for them.
- **Messages:** `fcm key=value...`, or `fcm {json}` with the JSON of the server's send call, with or without
  its outer `message`: `data`, `notification`, `topic` (what `RemoteMessage.getFrom` answers) and `android`
  (`notification`, `data`, `priority`, `collapse_key`, `ttl`). An object with none of these names is the data.
  Times, lights and the words for a priority or visibility become what the server makes of them for the device.
  The other targets and `fcm_options` are ignored. The app gets it by the broadcast Play services sends, in a
  test run too (`executeShellCommand("apksim fcm '{...}'")`). In front the app's service is told of a
  notification message; behind the home or lock screen the client shows it. `fcm token` prints the token the
  client keeps in the app's data, or `none`.
- **apksim's own `push`** is there without this plugin, and simpler: `data`, a few fields of a `notification`,
  and no token.
- **The token** has a real one's form (the app's installation id, then `:APA91b...`) and is made up: a server
  cannot send to it. The app keeps it with its data, and asking again gives the same one until it is deleted.
- **How the client asks:** not through the broker. It binds `com.google.android.c2dm.intent.REGISTER` and
  sends that Messenger a Message (`what` 1: a token, its deletion or a topic; 3 and 4 are one way; 5:
  notifications Play services showed for the app, always none), answered to its `replyTo` with the same
  `arg1`. It takes Play services to be there only when that package holds
  `com.google.android.c2dm.permission.SEND`.
- **The installation id as the registration** (`firebase_messaging_installation_id_enabled` in the manifest,
  Firebase 25 on) goes through `ICloudMessagingService`, which is answered. The client first wants a token
  from Firebase Installations, a server, so offline or for a made-up project that way fails before it gets
  here.
- **Test runs:** `onNewToken` was not called there with client 20.3.0; it is with 23.4.1 and 26.0.3. Probably
  the old one starts a service for it, which a test run records and does not run.
- **Not done:** topics in clients that ask the server themselves, upstream messages, notifications shown by
  Play services for the app (delegation).

## Sign-in, passkeys and credentials

Every answer is made up here; nothing goes to Google.

- **Accounts:** `--jvm "-Dapksim.google.accounts=ada.lovelace@example.com grace@example.com"`, by default
  `test.user@example.com`, and `none` for a device without one. The name comes from the address, and the id is
  the same each time.
- **ID tokens** have the claims of Google's (`aud` the server client id asked for, `nonce`, `sub`, `email`,
  name) and a signature that is noise: an app or a server that verifies it refuses it.
- **Scope:** `GoogleSignIn` (sign-in, silent sign-in, sign-out, revoke), `Identity`'s sign-in client (One Tap,
  the button), its authorization client (every scope is granted without asking; the access token is made up)
  and credential saving, and Credential Manager: Google's two options, passwords and passkeys.
- **Credential Manager** does not go through Play services from Android 14 on: AndroidX asks the system's
  `credential` service, which `CredentialService` stands in for. Only restore keys still go to Play services.
- **The chooser** (`AccountChooser`) is a dialog over the app, not Google's sheet; a rotation brings it back
  over the new activity. A test run has nobody to choose, so the first account is taken there.
- **The `google` command** says which accounts the device has and who is signed in to the app. `google
  accounts EMAIL...` (or `none`) replaces them, until the app ends; an app signed in with one that is gone is
  signed out. `google choose first`, `cancel` or an EMAIL answers the chooser without showing it, from the
  next one on; an account that is not offered cancels it. `google choose ask` shows it, in a test run too. A
  test starts again from the launch's accounts.
- **Passkeys** (`Passkeys`, `WebAuthn`) are real P-256 keys, so the app's server verifies a registration and a
  sign-in. The answers and errors are as Google Password Manager's (Play services 26.48): `none` attestation,
  its AAGUID, both flags of a backup, a counter of 0. A passkey belongs to the first Google account of the
  device and is offered while that account is the first. `google passkeys` lists them, `google passkeys clear`
  removes them, and `google passkeys add RP_ID USER [USER_ID]` makes one as another phone would and gives its
  public key. **Not checked:** the site's `assetlinks.json`, without which a device refuses (said once on
  stderr for each site). There is no screen lock and no other phone by QR code. With nothing to offer the app
  hears that the user closed the sheet for another device, as on a device, or `NoCredentialException` when it
  prefers what is immediately available. `google choose` answers the sheet for a new one too: `cancel`
  refuses, anything else but `ask` agrees, as a test run does.
- **Restore Credentials** (`RestoreKeys`): the one key an app leaves for the user's next phone, with the
  answers of Play services 26.48, `largeBlob` too. `google restore-key` shows it, `google restore-key clear`
  removes it. `google restore-key export` prints it as one word. For an app that starts on a new phone, launch
  with `--fresh --jvm -Dapksim.google.restoreKey=KEY`; `google restore-key import KEY` is for one that runs
  already. A key for the cloud needs a screen lock and end-to-end encrypted backup on a device; here it is
  always made.
- **For a program**, in JSON and with URL-encoded words: `google waiting` has the chooser that waits and its entries,
  `google answer first`, `cancel`, `google` or an entry's id answers it, and `google passwords` lists the saved
  passwords' users, with `save USER PASSWORD` and `clear`. No answer has a password in it.
- **What is kept**, in the app's data (`apksim.google` preferences): the accounts that signed in, the last one
  first, which is what "filter by authorized accounts" and silent sign-in go by, whether it signed out, saved
  passwords and the private keys of passkeys and the restore key in the clear.
- **Test runs:** `GoogleSignIn` starts the client's own `SignInHubActivity` for a result, which a test run
  records and does not open. Starting it with `startActivitySync` works; `Identity` and Credential Manager
  need nothing.
- **Not done:** the old FIDO2 client (`play-services-fido`), passkeys through One Tap, phone number hints,
  account linking, One Tap's automatic sign-in without a tap, `AccountManager`, and apps that use Google's
  servers with the token.

## The Play Store

Nothing is paid and nothing goes to Google.

- **Scope:** in-app updates, reviews and Play Integrity (below), and Play Billing: `IInAppBillingService` of
  `com.android.vending`, for product details (and the older SKU details), the purchase flow with accounts and
  replaced subscriptions, purchases, consuming, acknowledging and the billing country (US).
- **Versions:** it answers calls up to version 20 of the interface, what billing 8 needs to query products. A
  newer client asks for its newest first, hears it is not there and does without: alternative billing, billing
  programs and external offers are absent.
- **Products:** `--jvm -Dapksim.play.products=FILE`, a JSON array such as
  `[{"id":"pro","type":"subs","title":"Pro","price":"$4.99","currency":"USD","period":"P1M","trial":"P7D"}]`,
  where only the id is needed. With none described, whatever the app asks for is sold, under its id, for $1.99
  or $4.99 a month. Once one is, the others are not found.
- **The purchase screen** is a dialog over the app (`Sheet`, shared with the account chooser): buy, pay later
  (a pending purchase) or cancel. A test run buys at once. The billing library opens an activity of its own
  first, so a test run needs `--start-activities`.
- **`billing`** says what is sold and bought. `billing product {JSON}` adds one to sell; `billing grant ID
  [inapp|subs]` (by default the type the app looked it up with), `billing complete ID` (a pending one is paid)
  and `billing revoke ID` are what happens away from the app, and the app's listener hears the first two;
  `billing purchase ask|buy|pending|cancel|decline` is how the screen ends from now on; `billing available
  on|off`.
- **Purchases** are kept in the app's data (`apksim.play` preferences), so they are there after a relaunch and
  gone with `--fresh`. Their signature is made up: an app that checks it with its own key refuses the
  purchase, and so does a server that asks Google.
- **In-app updates** (`AppUpdates`, `IAppUpdateService`): there is none until `update available VERSION_CODE
  [flexible|immediate] [priority=0..5] [staleness=DAYS] [size=BYTES]`, which is kept in the app's data for an
  app that looks only as it starts (`update none` takes it back). The states follow Google's own
  `FakeAppUpdateManager`: an accepted flexible update is pending, half downloaded and downloaded within a
  second, and `completeUpdate` says installing and installed; one under way is
  `DEVELOPER_TRIGGERED_UPDATE_IN_PROGRESS`. Nothing is installed: the update is then gone and the app is not
  restarted. An immediate one is through as soon as it is accepted. `update flow ask|accept|cancel|fail` is
  how the screen ends (a test run accepts), `update download hold` leaves the download to `update status
  pending|downloading [BYTES]|downloaded|installed|failed|canceled`, and `update` says how it stands.
- **In-app reviews** (`Reviews`, `IInAppReviewService`): a card over the app, over at once in a test run. The
  app never hears whether it was shown or sent, on a device neither, so `review` counts what was requested,
  launched and submitted; `review flow quota` is the user who was asked lately: the client starts nothing.
- **Play Integrity** (`Integrity`; `IIntegrityService` for classic requests, `IExpressIntegrityService` for
  standard ones): **the tokens vouch for nothing.** One is `apksim-test-integrity.` and, in base64url without
  padding, the JSON that Google's `decodeIntegrityToken` returns as `tokenPayloadExternal`, neither encrypted
  nor signed and with `testingDetails.isTestingResponse`. A server that asks Google refuses it, and must; a
  test's own server can read it. It says a virtual device, an app that Google Play does not know, and no
  license, until `integrity device none|virtual|basic|device|strong`, `integrity app
  recognized|unrecognized|unevaluated` or `integrity license licensed|unlicensed|unevaluated`. `integrity fail
  ERROR_NAME [remediable]` (as `NETWORK_ERROR`; another name lists them) fails every request until `integrity
  ok`, `integrity expire` ends the token providers an app has (`INTEGRITY_TOKEN_PROVIDER_INVALID`), and
  `integrity` says how it stands and counts the requests. The limits are Google's: a nonce of 16 to 500 bytes
  before base64, as the client's own error says (its `=` padding is written in the token, which Google may not
  do: the client sends the bytes only), a request hash of up to 500 bytes, a cloud project number for a
  standard request. The dialogs for a license and for (strong) integrity show a screen over the app. Accepting
  it makes the app licensed and recognized and, for the latter two, the device good enough and requests
  succeed again, which a token provider already prepared says too, where Google's has to be prepared again;
  `integrity dialog ask|accept|cancel` is how it goes. The dialogs about apps that capture the screen are
  unavailable. So is every one in a test run, which only records the client's start of its screen for a
  result.
- **Not done:** renewals and expiry of subscriptions, quantities above one, in-app messages, price changes,
  `serializedDocid`; installing an update, the reasons an update type is not allowed, asset packs; the
  optional parts of an integrity verdict (recent device activity, device recall, app access risk, Play
  Protect).

## Maps

Nothing goes to Google, and no API key is looked at.

- **How the client gets it:** it makes a context for Play services' package and loads
  `com.google.android.gms.maps.internal.CreatorImpl` from its class loader, which here finds the plugin's
  class of that name. Everything else is a Binder it is handed (`MapsBinder`): the map (`GoogleMapBinder`),
  what the app puts on it (`MapOverlay`), camera updates and icons (`MapsCreator`). Views, bitmaps and points
  cross in an `IObjectWrapper`, which the client opens by reading the only field of the Binder, so
  `MapsBinder.Wrapped` must keep exactly one.
- **The map** (`MapSurface`) is a plain View in Mercator at Google's scale: a grid of meridians and parallels
  with their degrees, in the map type's color, or tiles from a server with `--jvm
  "-Dapksim.maps.tiles=https://HOST/{z}/{x}/{y}.png"`. Those are kept in the temporary folder or
  `-Dapksim.maps.cache=DIR`, and `-Dapksim.maps.attribution=TEXT` is written over the map (OpenStreetMap's by
  itself).
- **Scope:** `MapView`, the fragments and Compose's `GoogleMap`; markers (pins, bitmaps, views, dragging, info
  windows and their adapter), polylines, polygons with holes, circles, ground and tile overlays, their clicks;
  the camera with its limits, padding, animations and listeners; projection; snapshot; my location, from the
  system's providers or the app's `LocationSource` (`location` moves it), refused without the permission.
  Dragging, pinching, a double tap and the buttons move it. The camera is kept over a rotation.
- **Finding things:** a marker is an accessibility node with its title and snippet as its description, and the
  buttons are "Zoom in", "Zoom out" and "My Location", so UiAutomator, `nodes` and `tap-text` reach them.
  `map` says where the camera and the markers are; `map camera LAT,LNG [ZOOM]`, `map tap LAT,LNG`, `map marker
  TITLE` and `map window TITLE` act on the map shown last.
- **Not done:** tilt and map styles are kept and not drawn; flinging and turning with two fingers; traffic,
  buildings, indoor levels, places (`OnPoiClickListener`), data-driven styling, a picture as a line's end,
  gradients along a line. Street View throws.

## The smaller services

All values are made up and kept with the app's data, so `--fresh` gives new ones.

- **Advertising id and app set id (`DeviceIds`):** the first is zeros, with ads limited, after `adid delete`,
  and for an app that targets 33 or later and does not declare `com.google.android.gms.permission.AD_ID`. The
  app set id's scope is the developer's when the app was installed by the Play Store
  (`setInstallerPackageName`), else the app's.
- **SMS Retriever and User Consent (`SmsCodes`):** each waits five minutes for one message, which `sms SENDER
  TEXT` brings. The retriever's must have the app's hash, for which `{hash}` in the text stands and which
  `sms` prints; the other needs a code of 4 to 10 letters and digits, from the sender the app named, and asks
  the user in a dialog. `sms` says why nobody got a message. The broadcast comes from Play services' package,
  which holds the permission an app's receiver asks of the sender. An app with the SMS permission gets no
  `SMS_RECEIVED`. `SmsCodeRetriever`, for autofill services and browsers, answers `API_NOT_AVAILABLE`.
- **Code scanner (`CodeScanner`):** a dialog in which the code's text is typed. `scan code TEXT` answers it,
  or the next one, without a dialog. Links, Wi-Fi, mail, phone, SMS and places are read into the client's
  objects; contacts, events and driving licences stay text. ML Kit's own detectors need its model from Play
  services and are not there.
- **`ModuleInstall`:** the scanner's module is installed; any other is an unknown one.
- **Block Store (`BlockStore`):** 16 values of 4000 bytes. `blockstore put KEY TEXT` is what came from the
  user's old device. Restore credentials are not answered.
- **Install referrer (`InstallReferrer`):** an organic install, or `--jvm
  "-Dapksim.play.referrer=utm_source=..."` for an app that asks at its first launch, or `referrer TEXT`.
- **`ProviderInstaller`** finds a `ProviderInstallerImpl` that has nothing to do.

## Mobile Ads

Gives an app with an unmodified `play-services-ads` plain test ads. Nothing goes to the network. Without the
plugin the client in the app carries on by itself, with its own copy of Google's ads code, requests and
WebView.

- **How the client gets there:** it takes the newer of its own ads module and that of Play services.
  `ModuleLoader` (shared with Google Pay) makes the provider of Play services' modules known, and as
  `DynamiteLoaderImpl` says that there is a very new `com.google.android.gms.ads.dynamite` and no other
  module, and the client then loads `AdManagerCreatorImpl` and the like by name. The provider is not the
  system's, which makes the client ask the loader and not look for files.
- **Banners** (`AdBanner`) have the size the app asks for, say "Test ad" and the unit, and hear a click. An
  inline adaptive one is at most 250 dp high. **Interstitial, rewarded, rewarded interstitial and app open
  ads** (`AdScreen`) are a dialog over the app, shown once each; the reward is 10 coins, as that of Google's
  test unit.
- **Native ads** (`AdLoaders`, `NativeTestAd`): every part has a value, so an app's layout shows all it has:
  headline, body, icon, one image, call to action, advertiser, store, price and rating. The pictures are drawn
  here, and their address is a file in the app's cache folder, for an app that loads them by it. `loadAds`
  gives up to five. Behind the app's `NativeAdView`, `NativeAdFrame` fills the `MediaView`, writes a small
  "Ad" in the corner (or in the app's `AdChoicesView`), hears clicks on the registered views, and tells of the
  impression in the first frame that has any of the view on the screen (Google counts it later, after a second
  or so). An `AdLoader` that asks only for custom formats or Ad Manager banners ends with "no fill".
- **The `ads` command:** `ads` says whether the app has initialized the client, and what was loaded. `ads load
  ok|no-fill|network|invalid|internal` is how the next loads end. `ads show ask|watch|skip|click|fail` is how
  the next full-screen ads go: `ask` waits for a tap, the rest shows nothing. It is `watch` in a test run.
  `ads click` clicks the banner or native ad shown last.
- **Settings of Play services:** the client reads some in Play services' package, so `GmsPackages` gives that
  a data folder, which is not there.
- **Not done:** native video, custom formats, the old `NativeAdViewHolder`, the AdChoices texts, muting an ad,
  the ad inspector (closed at once), preloading, paid events, mediation. A full-screen ad does not pause the
  app's activity, as Google's `AdActivity` does.

## Google Pay and Wallet

Answers unmodified `play-services-wallet` and `play-services-pay` clients. The card and every token are made
up: nothing is charged, nothing goes to the network, and no gateway takes the token.

- **`PaymentsClient` (`WalletService`, `PayRequests`):** `isReadyToPay` and `loadPaymentData` read the JSON
  request and refuse a wrong one with status 10 and what is wrong with it, which is in the log too. The rules
  are those of Google's reference for the parts every request has, not all of it, and the words after Google's
  first line are ours. A watch refuses every `isReadyToPay`, as android-simulator notes of a Wear OS 6
  emulator.
- **The sheet (`Payment`):** `loadPaymentData` ends in `RESOLUTION_REQUIRED`, and starting that shows a dialog
  with the merchant, the items, the total and the card. The `PaymentData` has what was asked for and no more:
  card network and digits, email, shipping and billing addresses, `assuranceDetails`, the default shipping
  option. A card the app does not take becomes one of the first network it does. The token is Google's
  `examplePaymentMethodToken` for the gateway `example`, `apksim-test-payment-token` for another, and an
  unsigned JSON message for `DIRECT`.
- **Callbacks (`PayCallbacks`):** with `callbackIntents` the app's `BasePaymentDataCallbacksService` is bound
  and told of the address and the shipping option when the sheet opens (`INITIALIZE`), whose new price and
  options the sheet takes, and asked before a payment is final (`PAYMENT_AUTHORIZATION`). A refusal shows the
  app's message and leaves the sheet, also over an activity made again meanwhile; without a sheet it is a
  cancel. An app that does not answer in 30 seconds has failed.
- **`PayButton` (`PayButtons`):** plain text on a black or white button, in the `wallet_dynamite` module that
  `ModuleLoader` offers beside that of the ads.
- **Card recognition:** the scanner sees 4111 1111 1111 1111, 12/2030.
- **`PayClient` (`WalletPasses`):** passes can be saved, from JSON or a JWT whose signature is not looked at,
  after a dialog. The product is Google Wallet.
- **The `pay` command:** `pay` says how things stand, what was paid and which passes were saved. `pay ready
  on|off`; `pay sheet ask|ok|cancel|error [CODE]` is how the sheet and the scanner go, `ok` in a test run;
  `pay card NETWORK [LAST4]`; `pay token TEXT|default`; `pay passes on|off|ask|ok|cancel|error`.
- **Not done:** requests without JSON, payment methods other than cards, choosing another address, card or
  shipping option on the sheet, payment metadata, e-money cards, the wallet on a watch, old wallet objects.

## Cast

Puts made-up Chromecasts on the network of an app with an unmodified `play-services-cast-framework`: one,
"Living Room TV", to begin with. Nothing goes to the network, except the pictures the app names for its
notification and players, which the framework has Play services fetch.

- **Routes (`CastRoutes`):** Play services' `MediaRouteProviderService`, in androidx's messages. The app's
  `MediaRouter` binds it once the app looks for a Cast category, so the Cast button, its dialogs and an app's
  own list have the receivers. Each runs every receiver app that is asked for. The volume of the route is the
  receiver's.
- **The framework's module (`CastModule`, `CastSessions`, `CastSession`):** `CastContext` loads
  `com.google.android.gms.cast.framework.dynamite` from Play services through `ModuleLoader`. A selected route
  starts a session, an unselected one ends it, and a session that ends otherwise goes back to the default
  route. The listeners and the cast state follow from that. The client itself has the media session and the
  notification.
- **The connection (`CastController`, `CastReceiver`):** `ICastDeviceController`, one Binder for each client
  (`GmsBinder.service`): launch, join and stop the receiver app, volume, and messages by namespace. The media
  namespace goes to `CastPlayer`; other messages are kept for the command to tell, and nothing answers them.
- **The player (`CastPlayer`):** the JSON messages of `RemoteMediaClient`: load, play, pause, seek, stop,
  rate, tracks, and queues with repeat and shuffle. It keeps time by the app's clock, fetches nothing, and so
  plays a wrong address too. Media whose length the app does not give is 10 minutes long, as a real receiver
  would find one out.
- **The `cast` command:** `cast` says how things stand. `cast add|remove NAME`; `cast connect [NAME]` is the
  user choosing it, `cast disconnect` the end; `cast suspend` and `resume` are the network going and coming;
  `cast launch CODE` refuses the next sessions with a code of `CastStatusCodes`, `cast load fail` what is
  loaded, and `ok` ends each; `cast play|pause|stop|next|error`, `cast seek SECONDS`, `cast volume 0-100` and
  `cast mute on|off` are done at the receiver; `cast message NAMESPACE TEXT` is its app's message to a
  listener of this one.
- **Not done:** taking a session up again when the app is started again, speaker groups, choosing between
  several session providers of the app's own, moving a session to or from another device (output switcher), ad
  breaks, Cast Connect, the old `Cast.CastApi` and remote display clients, and the codes of
  `getCastReasonCodeForCastStatusCode`. Android 17's local network permission does not hide the receivers.

## Nearby Connections

Answers `Nearby.getConnectionsClient` of an unmodified `play-services-nearby`. No radio and no network is
used: who is near is what the `nearby` command says, nobody to begin with.

- **The service (`NearbyConnections`):** `INearbyConnectionService`, calls 2001 to 2012: advertising,
  discovery, asking for a connection, accepting and rejecting it, payloads, their cancelling, disconnecting.
  One for the app, whose client is one too. The app hears nothing back of what it ends itself.
- **What starts:** advertising and discovery fail with the code of the first permission that is missing, in
  the order an Android 17 emulator was seen to ask: `ACCESS_WIFI_STATE` 8032, `CHANGE_WIFI_STATE` 8033, then
  `BLUETOOTH_ADVERTISE` 8038 to advertise, or `NEARBY_WIFI_DEVICES` 8029, `BLUETOOTH_SCAN` 8037, coarse (8034)
  and fine location (8036) to discover. Starting twice is 8001 and 8002, another strategy beside an active one
  8008.
- **The phones (`NearbyPhone`):** `nearby add NAME` brings one near, which is found if it advertises what the
  app looks for (`service=ID` limits it to one, `id=ID` gives it that endpoint id); `nearby connect PHONE` has
  it ask the app, which must advertise. A connection is there when both sides have accepted: the phones do at
  once, or `nearby answer reject`, or `ask`, which leaves it to `nearby accept|reject PHONE`.
- **Payloads (`NearbyPayloads`):** what the app sends is read to its end by a thread, with its progress, and a
  line of it is in what `nearby` says. `nearby send PHONE TEXT`, `send-bytes` (base64), `send-stream` and
  `send-file PHONE PATH` are the phone's (a stream longer than a pipe holds is there once the app has read it,
  and fails when it closes it before); a file comes into Download/Nearby and has a path, a uri and a
  descriptor. `nearby transfer fail` breaks all that the app sends, `nearby fail CODE` refuses what it starts
  or asks for. A stream of the app's that neither ends nor has more to read keeps its thread after it is
  cancelled, until the app closes it.
- **Guessed, not seen on a device:** the code for accepting what nobody asked (8011) or twice (8009), and that
  a received file has a path as well (on Android 11 and later a device may leave it out), and that what is on
  its way fails when the app disconnects.
- **Not done:** two instances that find each other, the limits of the star and point-to-point strategies,
  location or Bluetooth switched off, a file's progress in more than two steps, the Bluetooth permissions that
  a device gives an app targeting 30 or lower unasked, the older `Nearby.Connections` of `GoogleApiClient`,
  Nearby Messages (which Google has ended), Fast Pair and UWB.

## Google Home and Thread

Answers the Matter clients of an unmodified `play-services-home` (`Matter.getCommissioningClient` and
`getDiscoveryClient`) and `ThreadNetwork.getClient` of `play-services-threadnetwork`. No radio and no network
is used: what is there is what the `matter` and `thread` commands say.

- **Adding, sharing and listing (`MatterService`):** `IChipService`, whose calls 2, 3 and 6 answer with the
  IntentSender of a screen. By hand it is a dialog; in a test run it says yes at once; `matter screen
  ask|ok|cancel|error CODE` chooses. The device added is the one the request describes, by its onboarding
  payload (`MatterCode` reads `MT:` codes and the 11 and 21 digit ones) or its `DeviceInfo`, or `matter next
  [vendor=ID] [product=ID] [type=ID] [room=ROOM] NAME` for the next one. `matter` lists what was added (one of
  the same name takes the older one's place) and shared, and `matter add`, `remove` and `clear` change it.
- **The app's own fabric (`MatterServices`):** for a request with a `CommissioningService`, the app's service
  is bound and told of the device, at 192.0.2.10 port 5540, an address nobody has. Its
  `sendCommissioningComplete` gives the result its name, room and token, its `sendCommissioningError` the
  error; 60 seconds without either are error 8. The service hears only Play services, so it is called with
  that package's uid, and the module by which the client knows Google's signatures is there
  (`GoogleCertificates`).
- **Discovery:** `matter service INSTANCE ADDRESS PORT [KEY=VALUE...]` is what `resolveService` finds; another
  instance is a timeout (15).
- **Thread (`ThreadNetworks`, `ThreadService`):** credentials by border router. `thread add [id=HEX] [own]
  DATASET` takes a dataset in hex, `thread new NAME` makes one up, `thread prefer ID|none` says which are
  preferred, the first ones otherwise. The app reads what it added itself without asking, and others' on a
  screen, `thread screen ask|ok|cancel`. `thread fail CODE` fails every call.
- **Guessed, not seen on a device:** the codes 8 and 15 above, 44004 for credentials that are not there, that
  the first credentials become the preferred ones, and what a request without a device's description adds.
- **Not done:** a Matter device that answers (an app's own controller finds nobody at the address), the Home
  APIs (structures and automations, another library), the half sheet that offers a device found nearby, an
  instance's DNS-SD services seen by `NsdManager`.

## The on-device model (AICore)

`com.google.mlkit:genai-prompt`, and `genai-agent` on top of it, with the simulator's own model
(`simulator/mlkit-genai`) behind AICore's service. What a prompt is answered with is in
[docs/SIMULATOR.md](../../../docs/SIMULATOR.md#on-device-model-gemini-nano).

- **Scope:** the feature's status and download, the model's name and token limit, counting tokens, and answers whole
  or in pieces, with system prompts, pictures, function calls and their results. Both clients work, the one with
  coroutines and the one with futures.
- **The `genai` command** takes the arguments of `android-simulator`'s own, as JSON in Base64 (a control command is
  one line), and answers with its result. A prompt that waits for an answer, and one the app gave up on, is a line on
  apksim's output that begins with `[genai] `.
- **From the first line:** an app may ask once, as it starts. `--plugin-opt play-services.state=FILE` names a
  `--state` document, whose `genai` section is in place before the app is. Each test of a run starts from it.
- **Read from the client:** the numbers of the calls and the fields are genai-prompt 1.0.0's. Two are guesses at what
  a real AICore says: its package's version code (500000; the client wants 457627 for system prompts) and its services'
  interface version (100). The Agent API also asks `IAICoreService` call 39, which is not answered; it goes on without.
- **Not done:** structured output, context caches, thinking, and ML Kit's other GenAI APIs (summarization and so on).
