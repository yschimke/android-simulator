# Interop pair

Two phone apps that call each other across their simulators, as two apps on a device call each
other across their processes:

| Module | Package | Has |
| --- | --- | --- |
| `:samples:interop-vault` | `com.example.vault` | an exported `NotesProvider` (SQLite, a write permission, `call`, `openFile`), a non-exported `SecretsProvider` reached through URI grants, an AIDL `VaultService` (with callbacks), a `Messenger` service, a started `JournalService`, `PickSecretActivity` and `EchoActivity` that return results, and services and an activity it does not export |
| `:samples:interop-client` | `com.example.client` | one button per group of checks against the vault and the device's shared storage |

Each check logs `PASS <name>` or `FAIL <name>: <why>` under the tag `Interop`, and each group ends
with `DONE <group> <passed>/<total>`:

| Button | Group | Checks |
| --- | --- | --- |
| Providers | `providers` | query (typed columns), insert, update, delete, `getType`, `call` and `getCallingPackage()`, `openFile` both ways, its exceptions, a provider not exported, `ContentObserver`s |
| Services | `services` | AIDL by action, `Bundle`s, `Binder.getCallingUid()`, a oneway callback, a callback while the caller waits, `RemoteCallbackList`, a `Messenger` and its `replyTo`, `startService` with a `Messenger` extra, `stopService`, what is not exported or needs a permission, package visibility, uids |
| Echo | `echo` | a result with typed extras, `getCallingPackage()` and `getCallingActivity()` in the vault |
| Pick secret | `pick` | a result the person gives in the vault, its URI read through the grant; or `RESULT_CANCELED` |
| Storage | `storage` | app-specific files, `MediaStore.Downloads`, the vault's picture in `MediaStore.Images` (same id, read-only to the client), the vault's download hidden from it, a move by `RELATIVE_PATH` |
| Open document, Create document, Open tree | `open`, `create`, `tree` | the storage access framework, answered with the `pick` command |
| Remote app | `remote` | with `samples/multiprocess` installed as a third app: its exported service and provider in its `:remote` process, the caller uid, pid and package they see, a signature permission refused to it (another signer), a broadcast and an ordered one to its package reaching `:remote`'s runtime receiver, and `:remote`'s PendingIntents as this app's notification's content and action and as its alarms (the e2e run taps and fires them) |

The services group also checks file descriptors across the apps: a file each way, a pipe written
while it is read (in the client, a provider's `openPipeHelper` stream, a pipe's read end the vault
returns while it writes, its write end the vault returns while it reads), a pipe's writer failing
once its reader is gone, and a pipe the vault writes into. The providers group checks package
visibility from the vault, which has no `<queries>`.

They are the fixtures for `AppSimulatorLauncherTest`'s interop run. Build them and point the test at
them:

```
./gradlew :samples:interop-vault:assembleDebug :samples:interop-client:assembleDebug
cp samples/interop/client/build/outputs/apk/debug/interop-client-debug.apk "$APP_SIMULATOR_E2E_DIR/interop-client.apk"
cp samples/interop/vault/build/outputs/apk/debug/interop-vault-debug.apk "$APP_SIMULATOR_E2E_DIR/interop-vault.apk"
```

Or run the pair directly and drive it:

```
android-simulator samples/interop/client/build/outputs/apk/debug/interop-client-debug.apk \
  --install samples/interop/vault/build/outputs/apk/debug/interop-vault-debug.apk --control stdio
→ {"id":1,"cmd":"tap","text":"Providers"}
→ {"id":2,"cmd":"logcat","op":"dump","filters":{"Interop":"V"},"default":"S"}
→ {"id":3,"cmd":"tap","text":"Pick secret"}
→ {"id":4,"device":"phone/com.example.vault","cmd":"tap","text":"Share secret"}
```

The client's theme has no action bar: at `targetSdk` 36 its content is laid out from the top of
the window, and the framework's action bar would cover its first button.
