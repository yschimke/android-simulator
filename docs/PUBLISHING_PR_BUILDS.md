# Publish a repository's pull requests to sim.coo.ee

A pull request gets a **Simulator build** comment with a checkbox. When someone allowed to publish
ticks it, GitHub Actions builds the PR's debug APKs and the comment is updated with a link that runs
them in the browser. Nothing is published until someone asks.

The reusable workflow [`sim-publish.yml`](../.github/workflows/sim-publish.yml) does the work, and
the design is in [SIMULATOR_BUILD_PUBLISHING.md](design/SIMULATOR_BUILD_PUBLISHING.md). A repository
needs three things.

## 1. A caller workflow

Add `.github/workflows/sim-publish.yml` on the default branch. Copy the "Minimal caller" from the
header of the reusable workflow, pin the latest `v…` release (the server accepts release tags only)
and set:

| Input | Set it to |
| --- | --- |
| `build` | The command that builds the debug APKs |
| `phone-apk`, `watch-apk` | The APKs' paths; one is enough |
| `sdk-packages` | The app's compile platform |
| `lfs` | `true` when the build needs Git LFS files |
| `publishers` | `write` when a personal account owns the repository and collaborators should publish: they can't hold `maintain`, the default |
| `timeout-minutes` | More than 30 for a slow build: the build job gets no secrets, so no private remote cache |

`issue_comment` runs the default branch's copy, so the checkbox works only once the caller is merged.
PRs opened earlier have no checkbox: comment `/sim publish` on them.

The publish job runs in the `sim-publish` environment, which GitHub creates on first use. The
repository's admin can add reviewers to it, or limit it to the default branch.

## 2. The GitHub App

An admin of the repository installs sim.coo.ee's GitHub App on it. The server uses the App to check
the publisher's role and the PR's head commit, and refuses to publish without it.

## 3. Registration on the server

The server's operator registers the repository with `PUT /admin/sim/projects/{owner}/{repo}`:

```json
{
  "repositoryId": 123456789,
  "ownerId": 987654,
  "publishers": "write",
  "network": "wifi",
  "allowHosts": ["api.example.com"]
}
```

`gh api repos/{owner}/{repo} --jq '.id, .owner.id'` prints the two ids. `publishers` must match the
caller's. The app has no network unless `network` and `allowHosts` allow it.
