# The host plugin

What an app asks of the system that a desktop has an answer to: open a link, write a mail, share, pick a file or a place
to save one, and what the app copies. On a device other apps answer; apksim has none, and with no window it only logs a
link or a share. `aglose-bridge --host-events DIR` passes this plugin to apksim, for the window of
`android-simulator --desktop` on apksim.

Each is a line on stderr, `[host] ` and a JSON object in the shape of the simulator's own event, which `AgloseHost` reads:

| Event | When |
| --- | --- |
| `handoff` | `VIEW`, `SENDTO` or `DIAL` of `http`, `https`, `mailto`, `tel`, `sms` or `smsto`, and `SEND`, `SEND_MULTIPLE` or a chooser. It has the `intent`, and what is shared as `text` and `files` |
| `pick` | `OPEN_DOCUMENT`, `GET_CONTENT`, the photo picker, `PICK`, `CREATE_DOCUMENT` and `OPEN_DOCUMENT_TREE`. It has an `id`, and the app waits for the answer |
| `clipboard` | the app copied text |
| `camera` | the app opened (`open`) or closed the camera. The shell then sends the computer's frames as apksim's `camera image` |

An intent that names a component, or that an activity of the app's own takes, is left to apksim. The files of a share are
copied to the folder in the system property `composeai.simulator.hostDir`, since only the app can read its own provider.

**`plugin host pick ID [cancel | BASE64-PATH...]`** answers a picker with files of this computer, which the app then reads as
documents of the device's storage: each is a link in the hidden folder `.picked` there, so nothing is copied. With no path, a picker of a place gets one in the device's Download folder, and the answer has its
document id: the shell copies what the app writes there to where the person chose. **`plugin host clip BASE64`** sets the clipboard,
where apksim's own command takes a single line.

Not done: `IMAGE_CAPTURE` with the computer's camera (apksim answers it), contacts, and a tree other than Download.

It runs on aglose's plugin API (`api=1`), so it needs nothing of the fork. It has no `check.sh`: `samples/desktop/usability/run.sh` on Linux drives every one of these
in the real window.
