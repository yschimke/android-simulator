# Running it yourself

| You want | Use | Needs |
|---|---|---|
| Your own app, on your own machine | [`android-simulator`](#just-for-you), with no server | Java 21, an Android SDK platform |
| The pages of sim.coo.ee, for you or a team | [Docker Compose](#the-web-service) | Docker on x64 Linux, 8 GB of memory, 6 GB of disk |
| The same without Docker | [the release archives](#without-docker) | Linux, bubblewrap, Java 21, an Android SDK platform |

Nothing here talks to sim.coo.ee, and no APK leaves your machine.

## Just for you

```sh
curl -fsSL https://raw.githubusercontent.com/yschimke/android-simulator/main/scripts/install.sh | bash
android-simulator --desktop app-debug.apk        # a window
android-simulator start app-debug.apk            # headless, driven with `android-simulator cmd`
```

The rest of [SIMULATOR.md](SIMULATOR.md) is about this. The web service below adds a page anyone with
a browser can open, a list of apps, and sessions shared with an agent.

## The web service

```sh
mkdir android-simulator && cd android-simulator
curl -fsSLO https://raw.githubusercontent.com/yschimke/android-simulator/main/simulator/service/compose/compose.yaml
printf 'SIM_ADMIN_TOKEN=%s\nSIM_SIGN_IN_TOKEN=%s\n' "$(openssl rand -hex 32)" "$(openssl rand -hex 32)" > .env
docker compose up -d --build
```

The first build downloads about 2 GB and takes a few minutes. The image is built on your machine
because the Android SDK's licence does not allow publishing one with its `android.jar` inside.

**Add an app** with the admin token. `watch`, `tv`, `car`, `glimmer`, `xr` and `quest` take an APK
the same way as `phone`:

```sh
. ./.env
curl -X PUT -H "X-Simulator-Admin-Token: $SIM_ADMIN_TOKEN" -H 'Content-Type: application/json' \
  -d '{"label": "My app", "access": "signed-in"}' http://localhost:8080/admin/simulator/apps/myapp
curl -X PUT -H "X-Simulator-Admin-Token: $SIM_ADMIN_TOKEN" --data-binary @app-debug.apk \
  http://localhost:8080/admin/simulator/apps/myapp/apks/phone
```

**Open it.** This prints a link that signs you in for a week:

```sh
echo "http://localhost:8080/auth/token#$SIM_SIGN_IN_TOKEN"
```

The app's page also offers [apksim](SIMULATOR_SERVICE.md#other-backends), another engine to run the app
on, which the image includes.

An app's config can also [follow a GitHub repository's releases](SIMULATOR_SERVICE.md#apps-from-github-releases)
instead of taking uploads. From the command line, the sign-in token works as it is:

```sh
export ANDROID_SIMULATOR_SERVER=http://localhost:8080 ANDROID_SIMULATOR_TOKEN=$SIM_SIGN_IN_TOKEN
android-simulator remote run myapp --window
```

Update with a newer `compose.yaml` and `docker compose up -d --build`; apps are kept in the `web`
volume. `docker compose down -v` deletes everything.

### For a team

It listens on this machine only until `.env` says otherwise. To open it to others, put an HTTPS
proxy in front (Caddy, nginx, a load balancer), since tokens and cookies otherwise cross the
network in the clear, and add:

```sh
SIM_PUBLIC_URL=https://sim.example.com
SIM_TRUST_FORWARDED=1        # the proxy appends X-Forwarded-For
```

`SIM_LISTEN=0.0.0.0` listens on every address, for a proxy on another machine or a network you
trust. The pages work over plain HTTP there, but `android-simulator remote` refuses anything but
HTTPS to another machine.

**Who gets in.** One of:

- `SIM_SIGN_IN_TOKEN`: whoever has the link. Each browser counts as a person of its own. To lock
  everyone out, change it and run `docker compose up -d`.
- A GitHub App or OAuth App of your own, with callback
  `https://sim.example.com/auth/github/callback`: set `SIM_GITHUB_CLIENT_ID`,
  `SIM_GITHUB_CLIENT_SECRET`, a random `SIM_GITHUB_COOKIE_SECRET`, `SIM_PUBLIC_URL`, and
  `SIM_GITHUB_ALLOWED_USERS` or `SIM_GITHUB_ALLOWED_ORGS`, and remove `SIM_SIGN_IN_TOKEN`.

Keep `SIM_ADMIN_TOKEN` to whoever registers apps: it runs any APK it is given.

**Size.** The service takes about 1 GB idle, for the simulators it keeps ready, and each session
about 1 GB more. `SIM_MAX_SESSIONS` caps them.

**Kept app data.** Someone signed in can keep an app's data, such as a sign-in in it, for their next
session ([how](SIMULATOR_SERVICE.md#app-data-kept-between-sessions)). It is on the state volume, not
encrypted, for `SIM_KEEP_DATA_DAYS` (14) after its last use, and at most `SIM_KEEP_DATA_MB` (1024) in
all. `SIM_KEEP_DATA_DAYS=0` keeps none.

**What runs the apps.** `SIM_DEFAULT_BACKEND=aglose` starts apps on the image's
[apksim](SIMULATOR_SERVICE.md#other-backends) and leaves what that cannot do to the usual simulator;
`"backend"` in an app's config does so for that app alone. Neither is set.

### Apps that need the network

Apps are offline unless you name their hosts twice: in `.env`, what any app may reach, and in the
app's config, what that app may.

```sh
COMPOSE_PROFILES=internet
SIM_EGRESS_HOSTS=api.example.com,fonts.googleapis.com,fonts.gstatic.com
```

```json
{"label": "My app", "access": "signed-in", "network": "wifi", "allowHosts": ["api.example.com"]}
```

Only ports 80 and 443 of public addresses can be reached. A backend on a private address (`10.x`,
`192.168.x`, a name that resolves to one) is refused, and there is no setting for it yet.

### What contains an app

Each app runs in a bubblewrap jail, inside a `runner` container with no network, no token and a user
of its own; `web` holds the tokens and runs no app code. bubblewrap needs three of Docker's
restrictions lifted for that one container (`seccomp`, `apparmor`, `systempaths`). sim.coo.ee adds a
virtual machine around it, because it runs strangers' apps. Do the same before you let people you do
not trust upload them.

## Without Docker

With bubblewrap installed (`apt install bubblewrap`), from a release's `simulator-service` and
`android-simulator` archives, unpacked:

```sh
export SIM_ADMIN_TOKEN=$(openssl rand -hex 32) SIM_SIGN_IN_TOKEN=$(openssl rand -hex 32)
export SIM_HOST=127.0.0.1 SIM_SIMULATOR_HOME=$PWD/android-simulator-<version>
simulator-service-<version>/bin/simulator-service
```

It runs as one process, on the Java in `JAVA_HOME` (21 or newer) and the SDK in `ANDROID_HOME`, and
the first start downloads Robolectric's `android-all` jar (about 250 MB). Apps with native code also
need [`SIM_HOST_NATIVES_DIR`](SIMULATOR_SERVICE.md#apps-with-native-code).

## When it does not work

`curl localhost:8080/api/simulator/v1/status` says `"available": true`, or why not, and
`docker compose logs runner` has the rest.

- **`the sandbox cannot run here`**: the kernel refuses unprivileged user namespaces. Ubuntu 23.10
  and newer do by default: `sudo sysctl -w kernel.apparmor_restrict_unprivileged_userns=0`, and in
  `/etc/sysctl.d/` to keep it.
- **`SIM_ADMIN_TOKEN … required`**: `.env` is not beside `compose.yaml`.
- **An ARM machine**, a Mac included: the image has only been run on x64 Linux. Use
  [`android-simulator`](#just-for-you), which runs on Apple silicon.
