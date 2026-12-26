# Publishing app builds to a simulator host

**Status:** Lane 1 (PR build publishing via `.github/workflows/sim-publish.yml`, OIDC token exchange, `/api/sim/v1/builds`, `/b/{id}`, project registry, and `pull_request.closed` webhook/sweep) is implemented in `simulator/service/`. Lanes 2 and 3 (local/agent `android-simulator publish` with device-code grants) are still planned.

## Decision

A **build** is an app that someone publishes for a short time to a dedicated simulator host,
`sim.coo.ee`, so that a small, named set of people can run it in the browser. A build arrives in
one of two ways:

1. **From a pull request, on a maintainer's request.** A maintainer asks for it, by running a
   workflow or commenting `/sim publish`. Workflows on the repository's default branch then build
   the PR's debug APK, pack it into a `.simbuild` archive and publish it. The workflow then
   posts (or updates) a PR comment with the build's link. Nothing publishes because a PR was opened
   or pushed to: **publishing is off unless asked for, and only a maintainer can ask.**
2. **From a developer's or agent's machine.** Running `android-simulator publish` against a local
   build publishes it under a scoped, short-lived grant that a maintainer approved in their browser.

A build expires on its own. A PR build ends **1 hour after its PR merges or closes**, and every
build has a hard ceiling whatever happens on GitHub.

The host reuses this server's simulator feature ([SIMULATOR_SERVICE.md](../SIMULATOR_SERVICE.md)): the session pool,
the viewer, the command allowlist and agent grants. To that it adds **builds**, a registry of
ephemeral, owned, expiring apps, beside the operator-registered apps that exist today.

The rest of this document covers the two directions security has to hold in: **who may publish**,
and **who may run or see** a build. Behind both sits a third question, **what a build's code can
reach**. Every build runs code that someone other than the operator wrote.

## The threat this design starts from

[SIMULATOR_SERVICE.md](../SIMULATOR_SERVICE.md#security-model) is explicit: *Robolectric is not a sandbox*. A build's
`classes.jar` is ordinary JVM bytecode, and it runs with whatever the simulator JVM can reach. Today
that is acceptable because only the operator registers APKs. Publishing removes the operator from
the loop. So a build must be treated as **hostile code from a semi-trusted source**. Several things
can make it hostile:

- a compromised dependency in the PR (a Renovate bump, a typo-squatted artifact);
- a compromised maintainer account or token;
- an agent that was talked into building something it should not have.

Robolectric is only the runtime; the server owns the isolation, and every other control in this
document assumes it.

Three consequences shape everything below:

- **What runs builds holds no secret that matters.** preview.coo.ee runs on one VPS with the
  watch-face signing key, the GitHub OAuth client secret and cookie secret, the deploy key, and the
  admin tokens of every other service. There is only that one box, so builds run in **a guest VM on
  it** ([Where it runs](#where-it-runs-one-box-a-guest-vm-on-it)), with a kernel of its own, no
  network card and no secret at all. The service that signs people in (`sim-web`, on the host) has
  its own GitHub App, cookie secret and admin token, and no Docker network, volume or credential
  shared with preview.coo.ee.
- **Every simulator JVM runs in a jail, with no exceptions.** See
  [The jail](#the-jail-the-bubblewrap-sandbox-moved-into-the-launcher).
- **A publish credential is a code-execution credential.** It is scoped, short-lived and attributed
  as such, never a long-lived shared token.

## The artifact: `.simbuild`

A `.simapp` ([`docs/SIMULATOR.md`, "Prebuilt bundles"](../SIMULATOR.md))
is a **directory** holding `bundle.json`, `app.apk` (with its dex removed) and `classes.jar` (the
dex already converted). A directory cannot be uploaded, and a phone and watch pair is two of them.
So the transport is a new archive:

```
app.simbuild            (a zip; STORED or DEFLATE only)
├── simbuild.json       {"format":1, "devices":{"phone":"phone/","watch":"watch/"}}
├── phone/              a .simapp: bundle.json, app.apk, classes.jar
└── watch/              optional, for a paired build
```

`android-simulator bundle app.apk [--pair watch.apk] --archive -o app.simbuild` writes it.
`publish` accepts either an archive or an APK, and builds the archive when given an APK.

**Why preprocess on the publisher's side.** Converting dex2jar is the one step that parses
untrusted bytecode with a large, old parser, and it takes up to about 40 s for a large app. Moving
it to CI takes that attack surface and that CPU off the shared host. The server still never trusts
the archive's own claims:

- **Unpacking is defensive.**
  - It accepts only the listed paths, refuses `..`, absolute paths and links, and caps the entry
    count.
  - It checks each entry's uncompressed size against its declared size and a total cap (default
    512 MB, the existing `MAX_APK_BYTES`).
  - It refuses a compression ratio over 100:1.
- **Identity comes from the bytes, not from `bundle.json`.**
  - The server reads the package name and form factor again from `app.apk`'s binary manifest, as
    `inspectApk` does today.
  - It refuses a watch app in the phone slot, and the reverse.
  - It computes the SHA-256 of every entry and of the whole archive. The build record stores these,
    and the PR comment shows them.
- **The version stamps must match.** A bundle carries the `converter` and `relocation` stamps of
  the simulator release that made it, and refuses to run on any other. So the server advertises its
  own stamps:

  ```
  GET /api/sim/v1/info
  → {simulatorVersion, converterStamp, relocationStamp, maxBytes, oidcAudience}
  ```

  `publish` reads this first and bundles with exactly the advertised simulator release. The
  reusable action installs that release. A stale archive is refused with the release to rebuild
  with.

**Open question: server upgrades.** A simulator upgrade on the host invalidates every live build,
because the dex is gone from `app.apk`. There are two options:

- **(a)** Accept it. The host shows "built for 0.3.0, this host runs 0.4.0; ask for a new build",
  and a maintainer re-runs the publish.
- **(b)** Also carry the original APK in the archive (about twice the size), so the host can
  reconvert inside the jail when the stamps change.

**Recommendation:** (a) for now. Builds live for hours to days, and upgrades are rare and
announced.

## Who may publish

There are three lanes. All of them end at the same `POST /api/sim/v1/builds`, with a credential
scoped to **one project** (a registered repository), and none of them is a static secret held in
CI.

### Projects

A project is registered by the operator, and only the operator (admin token):

```
PUT /admin/sim/projects/{owner}/{repo}
{
  "repositoryId": 123456789,        // numeric: a renamed or re-created repo is not the same project
  "ownerId": 987654,
  "publishWorkflow": ".github/workflows/sim-publish.yml",
  "publishEnvironment": "sim-publish",
  "publishers": "maintain",         // minimum repository role: "maintain" (default), "admin" or "write"
  "viewers": "write",               // default visibility ceiling; see "Who may run or see a build"
  "maxLiveBuilds": 10,
  "maxBuildBytes": 536870912,
  "localBuildTtlHours": 24,         // default; at most 168
  "hardTtlDays": 14,
  "network": {"mode": "offline"},   // or {"mode":"proxy","allowHosts":["api.example.com"]}
  "branches": ["main"],             // branch builds: exact names, or a prefix ending in *
  "branchTtlDays": 30,              // a branch build's life without a newer push; at most 90
  "branchPublishEnvironment": "sim-branch"  // default: publishEnvironment
}
```

Pinning `repositoryId` and `ownerId` matters. The OIDC token carries both, so a deleted-and-recreated
`owner/repo` with the same name, or a transfer, does not inherit publishing rights.

An operator may also accept a whole account (`PUT /admin/sim/owners/{owner}`). That pins `ownerId`
only: a repository recreated or transferred into the account is covered, one transferred out is not.
The token's `workflow_ref` still ties each publish to the repository it names. A project's own
registration replaces the owner's default whole.

### Lane 1: a pull request, when a maintainer asks

The default is **off**. Opening or pushing to a PR publishes nothing. Two triggers start a publish,
and both run the workflow **as defined on the default branch**, never the PR's copy of it:

- `workflow_dispatch` with a `pr` input, from the Actions tab or `gh workflow run`;
- an `issue_comment` saying `/sim publish` on the PR, or `/sim publish <commit>` to publish only
  that commit. A PR from someone else's fork must name the commit.

The workflow is two jobs, because the build step runs the PR's code:

```
build     (permissions: contents: read; cache-mode: read; no id-token, no secrets)
            checkout the PR head SHA → ./gradlew assembleDebug
            → android-simulator bundle --archive (the release /info names)
            → upload-artifact app.simbuild + head SHA
publish   (needs: build; environment: sim-publish; permissions: id-token: write, pull-requests: write)
            no checkout of PR code; only pinned actions
            download-artifact → android-simulator publish (OIDC) → sticky PR comment
```

The split is what lets the build job stay untrusted. Gradle runs the PR's build scripts. If the
token permission were in that job, those scripts could read `ACTIONS_ID_TOKEN_REQUEST_TOKEN` and
mint an OIDC token of their own. In the split, the job that holds the token runs only the default
branch's steps, which branch protection guards. This also makes **fork PRs safe to publish**. A
fork's code runs only in the build job, which holds nothing, and only after a maintainer asked.

**Maintainer gating happens in three places:**

1. **GitHub.** The `publish` job runs in the `sim-publish` environment. Its required reviewers are
   the maintainers, and its deployment branch rule allows the default branch only. A comment
   trigger from anyone else stops at the environment gate. Even the maintainer's own trigger needs
   a click, which is acceptable for something that runs code on a server.
2. **The workflow.** Before building, it checks with the API that the commenter's
   permission is at least `publishers`, and reacts with a thumbs-down otherwise. This saves a build.
   It is not a security boundary.
3. **The server: the boundary.** It exchanges the OIDC token only when all of these hold:

   | Claim | Must be |
   | --- | --- |
   | `aud` | the advertised `oidcAudience` (`https://sim.coo.ee`) |
   | `repository_id`, `repository_owner_id` | the project's |
   | `event_name` | `workflow_dispatch` or `issue_comment`; **never** `pull_request_target` or `pull_request`, unless the project opts in (below) |
   | `workflow_ref` | `<repo>/<publishWorkflow>@refs/heads/<default branch>` |
   | `job_workflow_ref` | the same, or android-simulator's reusable `sim-publish` workflow at a release tag the host allows; an absent claim is read as `workflow_ref`, whose check stays mandatory |
   | `environment` | the project's `publishEnvironment` |
   | `runner_environment` | `github-hosted` |
   | `actor_id` | a user whose **current** permission on the repo, read live with the host's GitHub App installation token, is at least `publishers` |
   | `run_attempt` | `1` |

   OIDC carries the run's original `actor`, not whoever re-ran it (`github.triggering_actor` is not
   a claim). So the host refuses re-runs. Asking again is a new run, by whoever asks, and that is
   checked afresh.

**What a publish binds to.** The PR number and head SHA come from the workflow input, not from a
claim. So the server verifies them with the App: the PR exists in this repository, and its head SHA
**at exchange time** equals the one the build job recorded. A push after the maintainer asked makes
the publish fail ("head moved from abc123 to def456; ask again"). It never publishes code the
maintainer did not ask for. The build record stores the maintainer who asked, the PR, the head SHA,
the run URL and the archive's SHA-256.

**The exchange.** The OIDC token is never used directly as the upload credential:

```
POST /api/sim/v1/token   Authorization: Bearer <GitHub OIDC JWT>   {"pr":123,"headSha":"abc123"}
→ {"token":"cpsim_…","expiresIn":600,"project":"owner/repo","pr":123}
```

The JWT's signature is checked against GitHub's JWKS (cached, refreshed on an unknown `kid`), along
with `exp`, `nbf` and `iat` (allowing 60 s of skew). Its `jti` is remembered until `exp`, so a token
replays at most once. The bearer that comes back is good for one upload, for that PR, for 10 minutes.

**Opt-in automatic publishing.** A project may set `"autoPublish": {"event":"pull_request",
"authors":"maintain"}`. That publishes on every push to a same-repo PR **whose author** is a
maintainer, still through the two-job split. It is off by default and not recommended for public
repositories. Renovate PRs (author `renovate[bot]`) are never auto-published. Supply-chain updates
are exactly what a maintainer should look at before running.

### Branch builds: long-lived, one link per branch

A project may also publish **branches** it lists in `branches` (`main`, or `release/` followed by
`*`). A branch build is the same `.simbuild` with no PR: it is published on every push to the branch
(or by `workflow_dispatch` with a `branch` input), lives `branchTtlDays` rather than until a PR
closes, and has a **stable link**:

```
https://sim.coo.ee/p/{owner}/{repo}/{branch}[?variant=sduiDebug]
```

which redirects to the branch's newest live build, for anyone who may list it (and to sign-in
first). A README, a bookmark or a design review can keep that link across every push.

- **The token request names `branch` instead of `pr`:** `{"project","branch","headSha"}`. The
  server checks the branch is listed, and with the App that the branch's head **at exchange time** is
  `headSha` (`sim_branch_head_moved` otherwise: the newer push publishes in its place).
- **OIDC:** besides `workflow_dispatch` from the default branch's workflow, a branch build accepts
  `event_name: push` whose `ref` is `refs/heads/{branch}` and whose `workflow_ref` is the project's
  workflow **at that branch**. That runs the branch's copy of the workflow, so list only branches
  that branch protection guards as it guards the default branch. A push never mints a PR build.
- **Environment:** `branchPublishEnvironment` (default `publishEnvironment`). A separate environment
  whose deployment branch rule names the listed branches, without required reviewers, lets each
  push publish without a click; the actor (the pusher) must still hold `publishers`, read live.
- **Replacement:** a new build of a branch and variant replaces the previous one, which ends an
  hour later so open sessions can finish. A replacing build is never refused by `maxLiveBuilds`.
- **End:** `branchTtlDays` after its push, or an hour after the branch is deleted: the App's
  `delete` webhook (subscribe the App to **Delete** events), with an hourly sweep for a missed one.

### Variants

A project that publishes more than one build variant (Confetti's `debug` and `sduiDebug`) names
each with `variant` in the token request: a Gradle-style name, a letter then up to 39 letters,
digits, `_` or `-`. Builds of different variants of one PR or branch live side by side: each
variant keeps its own newest builds (two for a PR, one for a branch), its own stable link
(`?variant=`), and its own label (`owner/repo @main · sduiDebug (abc1234)`). A build with no variant
is the project's default variant. The reusable workflow takes `variant` as an input, so a caller
publishes several with a matrix.

### Lane 2: a person's local build

```
android-simulator publish app/build/outputs/apk/debug/app-debug.apk --server https://sim.coo.ee
```

The project defaults to the git remote's repository. The CLI reuses the
[agent grant](AGENT_ACCESS_GRANTS.md) device-code flow, with a new capability:

- `publish` opens a request for **`sim-publish` on `owner/repo`**, and prints the approval link and
  user code.
- The person signs in to sim.coo.ee with GitHub, checks the code and approves.
- **The approver must hold the project's `publishers` role**, checked live with the App as on lane 1.
- The grant's TTL defaults to 8 h and is capped by `--agent-grant-max-ttl`.
- The CLI stores the grant per server, in the platform keychain where there is one, otherwise in
  `~/.config/android-simulator/grants.json` (mode 0600). It never puts the grant in a URL, and never
  echoes it.

The CLI already has a Ktor/OkHttp client (`SimulatorHostEnvironment.httpClientFactory`). It has no
outbound auth yet, so this adds it.

### Lane 3: an agent

An agent uses exactly lane 2. That is the point of the device-code shape: **an agent can ask, and
only a maintainer can approve**. Approval never happens because the agent's transcript contains a
token.

- **`sim-publish` is a capability, not a scope rung.** It is ticked separately on the approval page
  and worded as what it is: "Run code from this agent's builds of owner/repo on sim.coo.ee".
- **`sim-run` is separate from it.** It lets an agent start sessions of builds it may see, and drive
  them over the operator-tier REST commands, so it can check its own work. Publishing does not imply
  running, and running does not imply publishing.
- **Quotas are per grant:** builds per hour (default 6), and live builds counted against the
  project's `maxLiveBuilds`.
- **Attribution names the approver:** `agent grant 682daf65 (approved by @maintainer)`.
- **Revoking the grant stops further publishing.** It does not delete builds already published.
  `DELETE /api/sim/v1/builds/{id}` does that, as does the approver's builds page.

The operator admin token can also publish, for break-glass use. No CI should hold it.

## Who may run or see a build

A build's page is `https://sim.coo.ee/b/{buildId}`. `buildId` is 128 random bits, but under every
visibility except `link` it is a handle, not a secret. Visibility is chosen when publishing, and is
capped by the project's ceiling:

| Visibility | Who may open it and start a session | Default for |
| --- | --- | --- |
| `private` | the publisher (the approver, for lanes 2 and 3) and the project's `publishers` | local and agent builds |
| `write` | accounts with **write** or above on the repo | PR builds |
| `read` | accounts with explicit read or above (collaborators; on a public repo, *not* everyone) | opt-in |
| `link` | anyone holding the link, which then carries a 128-bit secret | opt-in, not offered by default |

- **Permission is read live and cached briefly.** Opening a build or starting a session checks the
  viewer's permission with the App installation token, cached for 5 minutes. Removing someone from
  the repository removes their access within minutes, not at their cookie's expiry. The viewer's
  OAuth token is never used for this, because reading a private repository's permissions would need
  the `repo` scope. Sign-in stays at no extra scopes.
- **`link` on a public repository is public.** A link posted in a public PR comment is visible to
  the world. The publish workflow refuses `link` for a public repository unless the project sets
  `allowPublicLinks`.
- **Tiers follow roles.** `publishers` get the operator tier of the command allowlist (logcat,
  `startActivity`, permissions, Data Layer). Everyone else gets the viewer tier: input and what is on
  screen. No tier reaches a host path; that is
  [`SimulatorControlPolicy`](SIMULATOR.md#security-model), unchanged.
- **Pages never boot on GET.** The page shows **Run**, as the embed does. A link unfurler or mail
  scanner that fetches it costs nothing and starts nothing.
- **Embedding is off for builds.** A build is not a demo. If that is ever wanted, it can be the
  existing per-app embed policy, opted into per project.
- **A session's own secret stays the capability for its socket and routes**, as today.

### Sign-in

sim.coo.ee signs people in with **its own GitHub App** (user-to-server authorization, no scopes).
The App's installation on a registered repository grants `metadata: read` and
`pull_requests: read`, which covers the permission checks, the head-SHA check and the PR-state
check. The App has **no write permission**: the PR comment is posted by the workflow's own
`GITHUB_TOKEN`.

It does **not** use preview.coo.ee's cross-host sign-in handoff. Trusting a session that the other
host minted would make a compromise of either host a compromise of both.

### The domain

**Decided: `sim.coo.ee`.** It is same-site with `preview.coo.ee` and `ui.coo.ee`. So a script
running on a compromised sim.coo.ee can send requests to them that carry their `SameSite=Lax`
cookies, and can set cookies with `Domain=coo.ee` that they would receive. These rules keep that
acceptable:

- every preview.coo.ee and ui.coo.ee cookie is host-only and, over HTTPS, `__Host-`, which no
  sibling host can set: GitHub sign-in's `__Host-cp_gh_*` (production runs `cookieDomain: none`, and
  ui.coo.ee signs in by handoff from preview.coo.ee), the browse cookie `__Host-cp_browse` and the
  agent-grant cookie `__Host-cp_agent_grant`. Over HTTPS, only the `__Host-` names are read, so a
  planted `cp_agent_grant` cannot make a visitor act under someone else's grant;
- preview.coo.ee's same-host origin check on state-changing requests (`ServeSameOriginRequests`)
  refuses a sim.coo.ee origin;
- sim.coo.ee's cookies are host-only too.

The `cookieDomain` option for `*.preview.coo.ee` sites must never be widened to `coo.ee`: every
`coo.ee` cookie would then reach sim.coo.ee. preview.coo.ee and ui.coo.ee sign in by handoff, which
needs no shared cookie.

A separate registrable domain would remove the same-site relationship entirely. Move to one if
sim.coo.ee ever serves anything but this service's own pages, or if any `*.coo.ee` host needs a
domain-wide cookie.

## The jail: the bubblewrap sandbox, moved into the launcher

android-simulator already has a good jail, but only for `--desktop` (`simulator/cli/…/sandbox/`).
Passing `--sandbox` without `--desktop` fails today. It provides:

- **[bubblewrap](https://github.com/containers/bubblewrap) isolation.** The user, mount, PID, IPC,
  UTS and network namespaces are all unshared, with `--die-with-parent` and `--new-session`. The
  system directories and an allowlist of `/etc` are read-only. `/tmp` is private, and nothing of
  `$HOME` is visible but what the policy names. `--clearenv` keeps a short allowlist of variables
  (`SandboxPolicy.keepsVariable`).
- **The egress proxy** (`SandboxProxy`). The app's only network is an HTTP CONNECT proxy on a Unix
  socket bound into the jail. It enforces `--allow-host`, refuses the host's loopback under every
  name, and reaches host ports only through `10.0.2.2` and `--allow-host-ports`. Its `network`
  report says which hosts the app reached and which were refused.
- **A read-only runtime-asset cache** (`RuntimeAssetCache`). Robolectric's 160 MB of fonts and ICU
  data are warmed once and bound in read-only, so one app cannot change what the next one reads.
- **A converter that runs jailed too**, with no network, writing only its own cache entry.

The hosted server does not use any of this. It starts simulators through `AppSimulatorLauncher` in
`simulator-launch`, which does not know the CLI's sandbox. It offers instead
`simulator.sandbox` = the playground's `PlaygroundSandbox` profiles. Those can bind paths and set
cgroup limits, but have no egress proxy, and
[have not been run end to end](SIMULATOR.md#not-done) on a simulator.

**Proposal:** move `Sandbox`, `Bubblewrap`, `SandboxPolicy`, `SandboxProxy` and `RuntimeAssetCache`
from `simulator/cli` into `simulator/launch`, and let `AppSimulatorLauncher` take a sandbox choice.
Then:

- **One jail serves the desktop and the hosted server.** The jail an APK runs in on a laptop is the
  one it runs in on sim.coo.ee, tested once, in the simulator's own repository.
- **Every device JVM of a build gets its own bwrap jail.** Writable paths are a per-session
  directory and nothing else. The build's `classes.jar` and `app.apk`, the simulator jars, the JDK
  and the warmed runtime-asset cache are read-only. Two builds' sessions share no writable path.
- **Network is the project's `network` policy, through the proxy.** It is off by default; with
  `proxy` and `allowHosts`, the app reaches exactly those hosts. Raw sockets go nowhere. Even with a
  wide allowlist the host never reaches its own loopback, the cloud metadata address
  (`169.254.169.254`) or the private ranges. The proxy must refuse those as it refuses loopback:
  **a gap to close in `SandboxProxy`**.
- **Resource limits are set outside bwrap,** which sets none. On the host, each jail runs under a
  transient `systemd-run --scope` with `MemoryMax`, `TasksMax` and `CPUQuota`. In a container, the
  container's own limits bound the whole pool, and the pool's memory admission bounds each session,
  as today.
- **bwrap in Docker needs user namespaces.** Docker's default seccomp profile refuses
  `unshare(CLONE_NEWUSER)`. The sim container gets a seccomp profile that allows it (not
  `seccomp=unconfined`, and not `--privileged`). It also runs `read_only` with `cap_drop: [ALL]`,
  `no-new-privileges`, `pids_limit` and `mem_limit`. `Bubblewrap.probe()` runs at startup.
  **`features.builds` refuses to start unless the probe passes.** There is no `auto` fallback to
  unsandboxed on this host, unlike the desktop.
- **Host-level backstops:**
  - an nftables egress rule on the VM: the sim container may reach only GitHub (JWKS and the API)
    and the proxy's allowlist resolution, and nothing internal;
  - no SSH agent and no cloud credentials on the VM;
  - the VM itself can be rebuilt from the deploy repository in minutes.

This does not make Robolectric a sandbox, and the design does not pretend it does. A bwrap escape
is a kernel bug. What this design guarantees is that an escape lands on a VM with nothing worth
taking, and that the operator can see in the build record who asked for the code that did it.

## Expiry

| Build | Ends |
| --- | --- |
| PR build | **1 h after the PR merges or closes**; 1 h after a newer build of the same PR replaces it (the newest two commits are kept, and a republish of a commit replaces that commit's earlier build); or at `hardTtlDays` (default 14), whichever comes first |
| Branch build | `branchTtlDays` after its push (default 30, at most 90); 1 h after a newer build of the same branch and variant replaces it; or 1 h after the branch is deleted |

A replaced build is finishing its hour: its own link still opens it, but the app's version menu no
longer lists it. A PR build keeps its PR's title as GitHub gave it when the upload token was issued;
the build's page shows it, with links to the PR, the commit and the workflow run.
| Local or agent build | `localBuildTtlHours` after publishing (default 24, at most 168); the publisher may end it sooner |
| Any build | when the project is deleted, or when the operator or a publisher deletes it |

The host learns that a PR closed in two ways, because webhooks get missed:

1. **The App's `pull_request.closed` webhook** sets `expiresAt = closed_at + 1h`.
2. **An hourly sweep** asks the App for the state of every PR with a live build. A PR found closed
   gets the same `closed_at + 1h`, which may already have passed.

No workflow has to run on close. A `pull_request_target: closed` job could, but it is a trigger
this design otherwise avoids.

**At expiry:**

- the build's sessions end with `ended: {reason: "expired"}`;
- the archive and its unpacked tree are deleted;
- the record shrinks to a **tombstone** holding id, project, PR, publisher, SHA-256 and times, kept
  for 30 days. With it, `/b/{id}` answers "expired at …, ask a maintainer to publish again" instead
  of a 404 that looks like a typo, and the audit trail outlives the code.

The PR comment shows the expiry time, and it is edited to say "expired" the next time the workflow
runs. A merged PR has no next run, so the page itself is the authoritative place.

## The PR comment

The `publish` job posts it, sticky on `<!-- sim-build -->`, editing one comment per PR:

```
**Simulator build** for abc1234 — published by @maintainer
▶ Run on sim.coo.ee: https://sim.coo.ee/b/q3Zk…      phone + watch · 84 MB · sha256 9f2c…
Visible to: accounts with write access to owner/repo
Expires: 1 hour after this PR merges or closes (at the latest 2026-12-13 14:02 UTC)
Ask again: tick the checkbox, or comment `/sim publish`
```

### Opening at the screen a PR changed

A line `Simulator: <link>` in the PR description (for example
`Simulator: cadence://screen/settings`) makes the build open there: the publish job passes it as
`?start=` on upload, and once the app is live the server sends it a `VIEW` intent for that link,
limited to the build's own package. The app needs a deep link for the screen, debug-only is enough.
A `?start=<link>` on the `/b/{id}` URL does the same for one visit and wins over the PR's link.

The link must be an app link with a scheme; `intent:`, `android-app:`, `javascript:`, `file:`,
`content:` and `data:` are refused, so a link cannot name another app's component or read files.
The server checks it before spending the upload token, so the job publishes without the link, with
a warning, when the server refuses it. If the app has nothing for the link, the session still
goes live at the launcher.

## The API, in one place

| Route | Credential | Does |
| --- | --- | --- |
| `GET /api/sim/v1/info` | none | simulator version, stamps, caps, OIDC audience |
| `POST /api/sim/v1/token` | GitHub OIDC JWT | exchanges it for a one-upload `cpsim_` bearer, for a `pr` or a `branch`, and a `variant` |
| `POST /api/sim/v1/builds?visibility=&start=` | `cpsim_` bearer, or a grant with `sim-publish` | uploads a `.simbuild` → `{buildId, url, expiresAt, visibility, sha256, startLink}` |
| `GET /api/sim/v1/builds?project=&branch=&variant=&pr=` | signed in | the builds this account may see |
| `GET /api/sim/v1/builds/{id}/ready` | anyone | `{ready}`: its APKs are converted, so a session boots at once. The publish workflow waits for it (`ready-timeout-minutes`, default 10) before posting the link |
| `DELETE /api/sim/v1/builds/{id}` | the publisher, a project publisher, or the operator | ends it now |
| `POST /api/sim/v1/builds/{id}/sessions` | may-see, plus `sim-run` for a grant | the existing session protocol; `start` overrides the build's start link |
| `GET /b/{id}` | may-see | the viewer page, with **Run** |
| `GET /p/{owner}/{repo}/{branch}?variant=` | may-list | redirects to the branch's newest live build (`?start=` kept) |
| `PUT /admin/sim/projects/{owner}/{repo}` | admin token | registers a project and its policy |
| `PUT /admin/sim/owners/{owner}` | admin token | the policy for every repository of an account that is not registered itself; pins `ownerId` only |
| `POST /github/webhook` | App webhook secret (HMAC) | `pull_request.closed`, branch `delete`, App uninstalls |

Uploads are refused, without reading the body, when the project is at `maxLiveBuilds`, when the
declared length is over `maxBuildBytes`, or when the host's free disk is under a floor.

## Where it runs: one box, a guest VM on it

There is one server, and it exposes `/dev/kvm`. So the code that runs apps runs in **a small local
VM on that box** (QEMU with KVM; about 10–12 GB and 3–4 vCPUs), not in a container beside the other
services. That gives a jail escape a second, separate kernel to get through, which is the isolation
a separate VPS would have given, on the same machine.

`simulator-service` is two processes ([SIMULATOR_SERVICE.md](../SIMULATOR_SERVICE.md)), and they are split across that
boundary. **Decided** (2026-11-29):

- **`sim-run`, in the guest.** It is the only process that runs app code, and every JVM it starts
  is in bubblewrap as above. The guest holds no secret at all. It has **no network card**
  (`-nic none`): an app, or an escape from its jail, has no network to reach, so no firewall rule
  can be got wrong. Its image is built from pinned releases, android-all baked in, and the APKs it
  runs arrive over the runner protocol. Each release attaches that image's base,
  `sim-guest-<version>.qcow2` (`simulator/service/guest/build-image.sh`): Debian and the JDK from
  a pinned snapshot, this release's `simulator-service` and distribution, android-all, the host
  natives, and our build of aglose's apksim. The deployment adds only its own users, units and
  settings, offline.
- **`sim-web`, on the host.** It is a container in a `sim` Compose project of its own, behind
  Caddy. It serves the pages and the API, and holds the GitHub App's secrets, the cookie secret and
  the admin token. It runs no app code and parses no APK beyond its manifest. It shares no network,
  volume or secret with preview.coo.ee's containers: Caddy reaches it on a network of its own.
- **The link:** `sim-web` talks to `sim-run`'s Unix socket through vsock, a host-to-guest channel
  that needs no network. On each side `socat` bridges the socket to vsock. The host's end is a
  socket that only `sim-web`'s group can open, and the guest's end connects only to `sim-run`.

What else follows from sharing the box, from the two security audits of this design (2026-11-29):

- **Disk:** the guest's disk is a fixed-size image, so a build that fills it, with bytes or inodes,
  fills only that.
- **Memory:** the guest's memory is fixed at boot, and `preview` gets an explicit memory limit, so
  the host's committed memory never exceeds what it has.
- **Nothing shared:** no Docker socket, no shared volume, no `deploy/sync` deploy key and no line in
  preview's `checks.txt` inside the guest. It is updated by a pinned image, not by `rollout`.
- **The domain:** `sim.coo.ee`, decided, with the cookie rules in [The domain](#the-domain). Every
  `*.coo.ee` host is same-site with every other, and the guest boundary does nothing for browsers.
- **Tighter policy while co-hosted:** own repositories only, no fork PRs, network offline, no
  `link` visibility, and the environment approval click kept.

The publishing and lane design below still needs the audits' corrections before it is built (a
`resolve → build → publish` pipeline with no cache writes from the build, the SHA fixed by the
maintainer's request, `job_workflow_sha` and `iss`/`alg` checks, no `android-simulator` binary in
the token-holding job, and a typed user code for `sim-publish` grants).

## Where each piece lives

| Repository | Change |
| --- | --- |
| `yschimke/android-simulator` | `bundle --archive` writes a `.simbuild`. A `publish` verb, with OIDC from `ACTIONS_ID_TOKEN_REQUEST_URL` in Actions and the device-code grant elsewhere, plus a credential store. The sandbox moves into `simulator-launch`, which gains a sandbox option on `AppSimulatorLauncher`. `SandboxProxy` refuses metadata and private ranges. A reusable `sim-publish` workflow, or a composite action pair (`build`, `publish`), that consumers call. |
| `yschimke/android-simulator`, `simulator/service/` | The builds registry, beside `SimulatorApps`. Projects, OIDC verification, the `sim-publish` and `sim-run` grant capabilities, GitHub App permission checks, the webhook, the sweeper, tombstones, `/b/{id}`. `features.builds`, refused without a passing jail probe. This document. (The service moved here from `yschimke/compose-preview-server`, 2026-11-30, so the jail and its one hosted user release together.) |
| `yschimke/android-simulator`, `simulator/service/guest/` | The guest's base image, built by `release.yml` and attached to every release as `sim-guest-<version>.qcow2` (in parts under 2 GiB, with a `.sha256` for the whole), from `versions.env`'s pins: Debian, the snapshot its packages come from, android-all, the SDK platform, the Flutter engine. |
| `yschimke/preview-coo-ee` | `deploy/sim/`: the guest image (the pinned release's `sim-guest-<version>.qcow2`, finished with its own users, units and settings) and the unit that runs it with no network card; the vsock bridge; the `sim` Compose project for `sim-web` (its own `.env` and GitHub App secrets) and its Caddy site file. DNS for `sim.coo.ee`. |
| `yschimke/skills` | Consumer docs: adding the workflow, registering a project, `publish` from a laptop or an agent. |

## Order of work

1. **Jail first.** Move the sandbox into `simulator-launch`, and run a hostile test APK under it
   end to end. The test APK reads `/proc/1/environ`, `~/.ssh`, `169.254.169.254` and the host's
   loopback, opens a raw socket, and fork-bombs. Nothing below ships until this is green.
2. The `.simbuild` format, `/info`, and an operator-only upload, so builds can be tried with the
   admin token on the new VM.
3. Lane 2 and lane 3: the grant capabilities, `publish` with the device-code flow, and visibility
   checks.
4. Lane 1: OIDC exchange, the reusable workflow, the PR comment, the webhook and the sweep.

## Open questions

1. **Server upgrades:** drop live builds, or carry the source APK so the host can reconvert (see
   [The artifact](#the-artifact-simbuild)).
2. **The `publishers` default:** `maintain` (recommended), or `admin` only for repositories where
   maintain is handed out widely. A repository owned by a personal account has no maintain role:
   its collaborators hold write, so such a project sets `write` (and its caller passes
   `publishers: write` to the reusable workflow) to let them publish.
3. **Fork PRs:** the split makes them safe to publish on a maintainer's request. Should they be on
   by default once the jail has proven itself, or opt-in per project?
4. **Network for builds:** real apps want a backend. Is a per-project `allowHosts` list enough, or
   do builds need the Firebase emulator suite as a host-port allowance?
5. **The environment approval click:** it is a second human gate on top of the maintainer's
   trigger. Keep it (recommended while the jail is new), or let a maintainer's own trigger skip it?
