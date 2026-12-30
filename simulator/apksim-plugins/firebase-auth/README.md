# The Firebase Auth plugin

Firebase Auth for an app on apksim, answered on this computer: the simulator's own emulator
([what it can do](../../../docs/SIMULATOR.md#sign-in-with-google-into-firebase-auth)), the same classes
(`simulator/firebase-emulator`, in the jar) as on the simulator's other engine. Without it the app asks the real Firebase, which
refuses the made-up Google account of the [Play services plugin](../play-services/README.md): the app stays signed out.
`aglose-bridge` adds it when the app's manifest has Firebase Auth's `GenericIdpActivity`.

- **When:** the app's own `FirebaseAuth` is pointed at the emulator with `useEmulator()`, as soon as `FirebaseInitProvider`
  says that it has made the `FirebaseApp`: `Application.onCreate` can already sign in. The plugin hears of it by
  `Log.i`, a call the app's R8 rules may have taken out; then, and in an app that makes its `FirebaseApp` itself in
  `onCreate`, it is right after `onCreate`. One made later needs `firebase-auth on`.
- **Off:** `--plugin-opt firebase-auth.on=false` leaves the app on the real Firebase; the bridge passes it for `--firebase-live`
  and `--firebase-emulator auth=none`.
- **`firebase-auth`** says in JSON whether it is on, how the app was pointed at it (`wiring`), the project, the accounts
  (without passwords), its address and the uid of the app's current user (`signedIn`: null for none). `firebase-auth on` points the app at it now. `firebase-auth off` refuses new
  sign-ins: Firebase's SDK has no way back to the real one.
- **What is kept**, in the app's data (`apksim.firebase-auth.json`): the accounts, with salted hashes of passwords, and what
  `on` or `off` chose. An app still signed in after a restart finds its account; `--fresh` clears both.
- **Tests** (`--instrument`): each starts without accounts.

**Not there:** a FirebaseAuth that R8 renamed, a `FirebaseApp` other than the default one, and what the emulator does not do
(phone numbers, email links, multi-factor sign-in). Nobody signs the tokens, so an app's own server that verifies them refuses
them. The app's other processes run without plugins, so without this.

## What was checked
`../play-services/check.sh OUT_DIR firebaseauth` drives
[a small app on Google's client](../play-services/testapps/firebaseauth): anonymous from `Application.onCreate`, the Google
account through Credential Manager, an address and a password, a refreshed token, a restart, on and off, and then its tests.
By hand: a real app, shrunk by R8, that signs in with Google.
