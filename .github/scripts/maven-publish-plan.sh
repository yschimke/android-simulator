#!/usr/bin/env bash
# Decide which modules a release actually has to publish.
#
# Central's file-count limit is shared by all of yschimke's publishing repositories
# (yschimke/compose-ai-tools#4772), and most releases here change the simulator's own runtime, which
# ships as GitHub release assets, and not the libraries on Maven Central.
#
# Ported from rc-players, where the same script runs (as it does in compose-ai-tools and
# compose-preview-daemon); the rules below are its rules, with two differences: the
# settings.gradle.kts narrowing in rule 3, and the second half of rule 2.
#
# A module is published when:
#
#   1. a file under it changed since the tag IT last published at (not since the last release —
#      a module skipped for three releases is compared against its own baseline, so nothing is
#      ever missed by a gap), other than in a test source set (see TEST_SOURCE), or
#   2. a module it depends on is being published, or
#   3. a shared build input changed, which can move every artifact at once, or
#   4. the version catalog changed an entry used by a build script among its inputs (a catalog
#      entry that a shared build file uses is rule 3 instead, and publishes everything).
#
# Rules 3 and 4 leave out what reaches no artifact:
#
#   - `build-logic/src/test/**`, whole-line comment and whitespace edits to shared Kotlin files, and
#     anything in UNPUBLISHED_BUILD_LOGIC.
#   - `include(":x")` and `project(":x").projectDir = ...` in settings.gradle.kts for a project no
#     published module is built from: a new sample app is most of what changes that file.
#   - SIBLING COORDINATES ARE FLOORS, NOT INPUTS. A catalog entry naming another
#     `ee.schimke.composeai` coordinate (compose-preview-daemon, rc-players) is ignored. A bump
#     changes no byte built here, only the minimum version the POMs name. A sibling VERSION a build
#     script reads as a value stays an input, since it can be baked into an artifact.
#
# Dependency scans read code, not comments: a `project(":…")` named in prose is not an edge.
#
# "A file under it" means every input the module packages, not just its own directory: the
# directories of every project in its transitive project-dependency closure, followed through
# unpublished projects too, plus any `"../..."` path its build file names. A dependency on a project
# this script cannot resolve, or an input path that escapes the repository, publishes the module.
#
# Rule 2 keeps the POMs honest. A published POM names its project dependencies at the release's
# version, so a module's dependencies on Central are published along with it, as well as its
# dependents.
#
# BUILD-ONLY CHANGES ARE NOT INPUTS. The Gradle wrapper and `build-logic/settings.gradle.kts` choose
# what runs the build, not what goes in an artifact.
#
# TEST WIRING IN SHARED BUILD FILES IS NOT AN INPUT. What a build file has between
# `// test-only: begin` and `// test-only: end` chooses how tests run, so changing it publishes
# nothing, and neither does bumping a catalog entry a shared file names only there. Moving to JUnit 6
# changed no artifact, yet made compose-ai-tools 2.115.4 publish all 32 modules instead of 8. A region with no
# end, or one naming anything an artifact or a POM could carry (see SHIPPED), counts as usual.
# A module's own build script is compared the same way, so adding a test framework to it, or a
# dependency of its tests, does not publish the module (see TEST_ONLY_LINE).
#
# Every uncertainty resolves to "publish". Central refuses a second upload of a version, so an
# unnecessary publish costs quota while a wrongly-skipped one is unrepairable.
#
# Usage: maven-publish-plan.sh --head <ref> [--manifest <path>]
# Output: one artifact id per line, on stdout. Diagnostics go to stderr.
set -euo pipefail

HEAD_REF=""
MANIFEST=""
WRITE_MANIFEST=""
while [ $# -gt 0 ]; do
  case "$1" in
    --head) HEAD_REF="$2"; shift 2 ;;
    --manifest) MANIFEST="$2"; shift 2 ;;
    --write-manifest) WRITE_MANIFEST="$2"; shift 2 ;;
    *) echo "unknown argument: $1" >&2; exit 2 ;;
  esac
done
[ -n "$HEAD_REF" ] || { echo "--head is required" >&2; exit 2; }
[ -z "$MANIFEST" ] || [ -f "$MANIFEST" ] || { echo "no manifest at $MANIFEST" >&2; exit 2; }

python3 - "$HEAD_REF" "$MANIFEST" "$WRITE_MANIFEST" <<'PY'
import json, os, re, subprocess, sys, time, collections, urllib.error, urllib.request
from concurrent.futures import ThreadPoolExecutor

GROUP_PATH = "ee/schimke/composeai"
CENTRAL = "https://repo1.maven.org/maven2"
# Asked when Central refuses. See `central_release`.
MIRROR = "https://storage.googleapis.com/maven-central/maven2"

head, manifest_path, write_manifest_path = sys.argv[1], sys.argv[2], sys.argv[3]

def git(*args):
    return subprocess.run(["git", *args], capture_output=True, text=True).stdout

settings = open("settings.gradle.kts", encoding="utf-8").read()
# `\s*=\s*` rather than a literal " = ": ktfmt wraps a long assignment onto the next line.
dirs = dict(
    re.findall(r'project\("(:[^"]+)"\)\.projectDir\s*=\s*file\("([^"]+)"\)', settings)
)
paths = re.findall(r'^include\("(:[^"]+)"\)', settings, re.M)

modules = {}   # artifactId -> directory
deps = {}      # artifactId -> [artifactId]
path_to_id = {}
proj_dir = {}      # project path -> directory, for EVERY included project, published or not
proj_deps = {}     # project path -> [project path], every `project(":…")` its build file names
proj_inputs = {}   # project path -> [directory], `"../…"` paths outside its own directory
def code_only(text):
    """`text` without `//` line comments and `/* */` block comments.

    A dependency named in a comment is not a dependency: compose-preview-daemon's displayfilter
    connector quoted `api(project(":daemon:core"))` in prose, and this scan read it as an edge that
    republished the connector with every daemon-core change. `//` only counts after whitespace or at
    the start of a line, so a URL in a string survives.
    """
    text = re.sub(r"/\*.*?\*/", "", text, flags=re.S)
    return re.sub(r"(^|\s)//[^\n]*", r"\1", text)

for p in paths:
    d = dirs.get(p, p.lstrip(":").replace(":", "/"))
    try:
        text = open(d + "/build.gradle.kts", encoding="utf-8").read()
    except OSError as e:
        # Never skip quietly. A module this script cannot read is a module it cannot classify, and
        # the whole point of the plan is that a wrongly-skipped publish is unrepairable — Central
        # refuses a second upload of a version. Failing here costs a red release job; guessing
        # costs a coordinate that never shipped.
        print(f"  cannot read {p}'s build file at {d}: {e}", file=sys.stderr)
        sys.exit(2)
    proj_dir[p] = d
    code = code_only(text)
    # Every `project(":…")` reference counts, not only dependency declarations: a coarser
    # edge can only over-publish.
    proj_deps[p] = sorted(set(re.findall(r'project\("(:[^"]+)"\)', code)))
    proj_inputs[p] = sorted(
        {os.path.normpath(os.path.join(d, lit)) for lit in re.findall(r'"(\.\./[^"]*)"', code)}
    )
    if 'id("composeai.maven-publishing")' not in text:
        continue
    # The artifact id the module declares, which is what the POM names. release.yml publishes it as
    # `:<artifactId>:publishAndReleaseToMavenCentral`, so the project path must agree.
    declared = re.search(r'artifactId\s*=\s*"([^"]+)"', text)
    if not declared:
        print(f"  {p}: applies composeai.maven-publishing but declares no artifactId", file=sys.stderr)
        sys.exit(2)
    aid = declared.group(1)
    if p != f":{aid}":
        print(f"  {p}: publishes as {aid}, which release.yml would look for at :{aid}", file=sys.stderr)
        sys.exit(2)
    modules[aid] = d
    path_to_id[p] = aid
    deps[aid] = proj_deps[p]
# Dependencies are collected as PROJECT PATHS above and mapped to artifact ids here, once every
# module has been seen — the same reason the ids are read from the declarations rather than derived.
deps = {a: [path_to_id[d] for d in ds if d in path_to_id] for a, ds in deps.items()}

def module_inputs(project_path):
    """(every directory `project_path`'s artifact can be built from, the project directories among
    them), or (None, None) if one is unresolvable.

    Walks project dependencies transitively through published and unpublished projects alike, so
    an unpublished middle module cannot hide a change from the published module
    that packages it. None means "cannot tell", which the caller resolves to "publish".
    """
    aid = path_to_id[project_path]
    seen, stack, inputs = set(), [project_path], set()
    projects = set()
    while stack:
        q = stack.pop()
        if q in seen:
            continue
        seen.add(q)
        if q not in proj_dir:
            print(f"  {aid}: depends on {q}, which settings.gradle.kts does not include; "
                  "publishing", file=sys.stderr)
            return None, None
        inputs.add(proj_dir[q])
        projects.add(proj_dir[q])
        inputs.update(proj_inputs[q])
        stack.extend(proj_deps[q])
    for i in inputs:
        if i == ".." or i.startswith("../") or os.path.isabs(i):
            print(f"  {aid}: input {i} is outside the repository; publishing", file=sys.stderr)
            return None, None
    return sorted(inputs), sorted(projects)

def ask(base, aid):
    """What the repository at `base` says the newest version of `aid` is: `(version, problem)`.

    `<release>` rather than `<latest>`: `latest` can name a snapshot on repositories that carry
    them, and a baseline that is not a real release would diff against a tag that does not exist.
    """
    try:
        with urllib.request.urlopen(f"{base}/{GROUP_PATH}/{aid}/maven-metadata.xml", timeout=30) as response:
            m = re.search(r"<release>([^<]+)</release>", response.read().decode("utf-8", "replace"))
        return (m.group(1), None) if m else (None, "names no release")
    except urllib.error.HTTPError as e:
        return None, f"said {e.code}"
    except Exception as e:  # noqa: BLE001 - any failure resolves to "publish"
        return None, f"did not answer ({e})"

def newer_releases(version):
    """Releases after `version`: one tagged in the last two days, or None, and whether one is at head.

    The one at head is being released now. Usually nothing of it is uploaded yet, but an earlier
    attempt may have failed part-way.
    """
    number = lambda v: [int(n) for n in v.split(".")]
    if not re.fullmatch(r"\d+(\.\d+)*", version):
        return version, False
    recent, releasing = None, False
    at_head = git("rev-parse", f"{head}^{{commit}}").strip()
    for line in git("for-each-ref", "--format=%(creatordate:unix) %(objectname) %(*objectname) %(refname:strip=2)", "refs/tags/v*").splitlines():
        date, *commits, tag = line.split()
        if not re.fullmatch(r"v\d+(\.\d+)*", tag) or number(tag[1:]) <= number(version):
            continue
        if at_head in commits:
            releasing = True
        elif int(date) > time.time() - 2 * 86400:
            recent = tag
    return recent, releasing

def central_release(aid):
    """The newest version of `aid` on Central, or None, which publishes it.

    Central rate-limits an address, which hosted runners share, and one over its limit gets 429, or
    404 for files that exist. Reading that as "never published" would upload the module for nothing,
    so Google's mirror of Central is asked next. The mirror runs about a day behind. Its answer is
    good enough when nothing was released since: a module unchanged since that version needs no
    upload, and a changed one publishes. Otherwise Central is asked again, a little later, and a
    module still in doubt publishes. A release asks again too, since an earlier attempt at it may have
    uploaded this module, and then takes the mirror's answer. One that Central says 404 for and the
    mirror lacks is new.
    """
    for wait in (5, 15, 30, None):
        version, problem = ask(CENTRAL, aid)
        if version:
            return version
        version, missing = ask(MIRROR, aid)
        newer, releasing = newer_releases(version) if version else (None, False)
        if version and not newer and (wait is None or not releasing):
            print(f"  {aid}: Central {problem}; taking {version} from Google's mirror", file=sys.stderr)
            return version
        if version is None and problem == missing == "said 404":
            return None
        if wait is None:
            doubt = f"has {version}, which may be older than {newer}" if version else missing
            print(f"  {aid}: could not find its version (Central {problem}; Google's mirror {doubt}); publishing",
                  file=sys.stderr)
            return None
        time.sleep(wait)


if manifest_path:
    recorded = json.load(open(manifest_path, encoding="utf-8"))["modules"]
    print(f"  baseline: {manifest_path} ({len(recorded)} entries)", file=sys.stderr)
else:
    with ThreadPoolExecutor(max_workers=8) as pool:
        found = dict(zip(sorted(modules), pool.map(central_release, sorted(modules))))
    recorded = {aid: v for aid, v in found.items() if v}
    print(f"  baseline: Maven Central ({len(recorded)} of {len(modules)} coordinates)",
          file=sys.stderr)

if write_manifest_path:
    with open(write_manifest_path, "w", encoding="utf-8") as f:
        json.dump(
            {
                "_comment": "The version each coordinate is published at on Maven Central. "
                            "Resolved at release time by .github/scripts/maven-publish-plan.sh "
                            "and NOT committed - Central is the source of truth.",
                "modules": dict(sorted(recorded.items())),
            },
            f,
            indent=2,
        )
        f.write("\n")


# A shared build input can change any artifact, so it opens the gate for everything — with three
# narrowings, each of which falls back to "everything" whenever it is unsure (compose-ai-tools#5576):
#
#   a. test-only paths under build-logic/ never reach a published artifact;
#   b. an edit to a shared Kotlin file that only adds, removes or re-indents `//` comment lines and
#      blank lines leaves every artifact byte-identical;
#   c. a version-catalog change publishes the modules whose build scripts use a changed entry,
#      rather than all of them — POMs name catalog versions, so those consumers must still publish.
# Build logic only unpublished modules use (the CLI's and the watch's bundled downloads).
UNPUBLISHED_BUILD_LOGIC = {
    "build-logic/src/main/kotlin/ee/schimke/composeai/buildlogic/ReleaseDownload.kt",
    "build-logic/src/main/kotlin/ee/schimke/composeai/buildlogic/ShadeRemoteComposeTask.kt",
}
# The group every sibling repository publishes under. See "SIBLING COORDINATES" in the header.
SIBLING_GROUP = "ee.schimke.composeai"

SHARED = re.compile(r"^(build-logic/|gradle/|gradlew|settings\.gradle\.kts$|build\.gradle\.kts$)")
NOT_SHARED = re.compile(r"^build-logic/src/(test|testFixtures|functionalTest|integrationTest)/")
# What runs the build rather than what is built. See "BUILD-ONLY CHANGES" in the header.
BUILD_ONLY = re.compile(r"^(gradle/wrapper/|gradlew(\.bat)?$|build-logic/settings\.gradle\.kts$)")
SHARED_KOTLIN = re.compile(r"^(build-logic/.*\.kts?|settings\.gradle\.kts|build\.gradle\.kts)$")
CATALOG = "gradle/libs.versions.toml"

def show(rev, path):
    """`path` at `rev`, or None when it does not exist there."""
    r = subprocess.run(["git", "show", f"{rev}:{path}"], capture_output=True, text=True)
    return r.stdout if r.returncode == 0 else None

def code_lines(text):
    """The lines of a Kotlin file with blank lines, `//` comment lines and indentation dropped."""
    return [s for s in (line.strip() for line in text.splitlines()) if s and not s.startswith("//")]

def comment_only(tag, path):
    """Did `path` change between `tag` and head in whole-line `//` comments and whitespace only?

    Deliberately narrow. A trailing `// comment` after code, a `/* block */` comment and anything
    else count as a real change. A raw string (`\"\"\"`) is the one place a line starting with `//`
    is not a comment, so a file containing one is never judged comment-only.
    """
    old, new = show(tag, path), show(head, path)
    if old is None or new is None or '"""' in old or '"""' in new:
        return False
    return code_lines(old) == code_lines(new)

# Test wiring in shared build logic: which framework runs the tests and what is on their classpath.
# It is compared with the lines between these two markers left out, wherever a build file has them.
TEST_ONLY_BEGIN = "// test-only: begin"
TEST_ONLY_END = "// test-only: end"
# A region naming any of these can reach an artifact or a POM, whatever its markers say, so it counts.
SHIPPED = re.compile(
    r'"(api|implementation|compileOnly|compileOnlyApi|runtimeOnly)"'
    r"|\b(api|implementation|compileOnly|compileOnlyApi|runtimeOnly)\s*\("
    r"|[mM]ain(Api|Implementation|CompileOnly|RuntimeOnly)\b"
    r"|testFixtures|compilerOptions|KotlinCompil|JavaCompile|sourceSets|[pP]ublishing\b|[pP]ublication|\bJar\b")
# build-logic's own dependencies are the build's class path, not a module's. A test framework's
# Gradle plugin may be marked there; anything else still counts.
BUILD_LOGIC_SCRIPT = "build-logic/build.gradle.kts"
TEST_FRAMEWORK_PLUGIN = re.compile(r'\bimplementation\s*\(\s*"(de\.infix\.testBalloon|org\.junit[\w.]*):')
# Lines that are test wiring without a marker, and the imports it needs. The TestBalloon plugin
# applies its compiler plugin to test source sets only and brings no dependency of its own; the
# `…-conventions` are this family's test-framework plugins.
TEST_ONLY_LINE = re.compile(
    r"^((project\.)?tasks\.withType<Test>\(\)\.configureEach \{ useJUnit(Platform)?\(\) \}"
    r"|useJUnit(Platform)?\(\)"
    r"|alias\(libs\.plugins\.testballoon\)( apply false)?"
    r'|id\("composeai\.(junit|testballoon)-conventions"\)'
    r"|(test(?!Fixtures)|[a-z]\w*Test)\w*(Implementation|CompileOnly|RuntimeOnly)\((?:[^()]|\([^()]*\))*\)"
    r"|import org\.gradle\.(api\.tasks\.testing\.Test|api\.artifacts\.VersionCatalogsExtension|kotlin\.dsl\.\w+))$")

def multiline_raw_string(text):
    """Does `text` hold a raw string spanning lines, where a line starting `//` is not a comment?"""
    return any(line.count('"""') % 2 for line in text.splitlines())

def segments(text, path):
    """The code lines of `text` that can reach an artifact, with each test-only region as one tuple.

    No comments and no TEST_ONLY_LINE. When any region is in doubt, none is one: its lines count.
    """
    def code(lines):
        return [l for l in code_lines("\n".join(lines)) if not TEST_ONLY_LINE.match(l)]

    plain = code(text.splitlines())
    if multiline_raw_string(text):
        return plain
    out, outside, region = [], [], None
    for line in text.splitlines():
        line = line.strip()
        if line == TEST_ONLY_BEGIN:
            if region is not None:
                return plain
            out += code(outside)
            outside, region = [], []
        elif line == TEST_ONLY_END:
            if region is None:
                return plain
            joined = "\n".join(code_lines("\n".join(region)))
            shipped = TEST_FRAMEWORK_PLUGIN.sub("", joined) if path == BUILD_LOGIC_SCRIPT else joined
            if SHIPPED.search(shipped) or any(joined.count(a) != joined.count(b) for a, b in ("{}", "()")):
                return plain
            if code(region):
                out.append(tuple(code(region)))
            region = None
        else:
            (outside if region is None else region).append(line)
    return plain if region is not None else out + code(outside)

def shipped_code(text, path):
    """`text` without its test wiring, or unchanged when a line of it may not be what it looks like."""
    if multiline_raw_string(text):
        return text
    return "\n".join(s for s in segments(text, path) if isinstance(s, str))

def same_but_regions(old, new):
    """Are two `segments` lists the same once their regions are left out?

    A region at one side also covers the same lines unmarked at the other, but only in the same
    place, so marking wiring that was already there is no change. The same lines anywhere else
    may be a shipped use of them, and count.
    """
    i = j = 0
    while i < len(old) or j < len(new):
        a, b = old[i] if i < len(old) else None, new[j] if j < len(new) else None
        if isinstance(a, tuple) and isinstance(b, tuple):
            i, j = i + 1, j + 1
        elif isinstance(b, tuple):
            i, j = i + (len(b) if tuple(old[i:i + len(b)]) == b else 0), j + 1
        elif isinstance(a, tuple):
            i, j = i + 1, j + (len(a) if tuple(new[j:j + len(a)]) == a else 0)
        elif a == b:
            i, j = i + 1, j + 1
        else:
            return False
    return True

def test_wiring_only(tag, path):
    """Did `path` change between `tag` and head only in test wiring (and comments)?

    A file that does not exist at one revision is compared as an empty one.
    """
    old, new = show(tag, path) or "", show(head, path) or ""
    if multiline_raw_string(old) or multiline_raw_string(new):
        return False
    return same_but_regions(segments(old, path), segments(new, path))

def module_script(path):
    """Is `path` a module's own build script, and not a template it packages?"""
    return os.path.basename(path) == "build.gradle.kts" and "/src/" not in path

def load_catalog(rev):
    raw = show(rev, CATALOG)
    if raw is None:
        return None
    try:
        import tomllib
        data = tomllib.loads(raw)
    except Exception:  # noqa: BLE001 - no tomllib, or a catalog it cannot read: publish everything
        return None
    if set(data) - {"versions", "libraries", "plugins", "bundles"}:
        return None
    if not all(isinstance(v, dict) for v in data.values()):
        return None
    return data

def version_ref(entry):
    if isinstance(entry, dict) and isinstance(entry.get("version"), dict):
        return entry["version"].get("ref")
    return None

def catalog_changes(tag):
    """Every catalog entry that moved between `tag` and head, or None when that is not certain.

    Returned as accessor paths below `libs.`: `foo-bar`, `plugins.foo`, `bundles.foo`,
    `versions.foo`. A changed version ref moves every library and plugin that uses it; a changed
    library moves every bundle that contains it.
    """
    old, new = load_catalog(tag), load_catalog(head)
    if old is None or new is None:
        return None
    ov, nv = old.get("versions", {}), new.get("versions", {})
    refs = {k for k in set(ov) | set(nv) if ov.get(k) != nv.get(k)}
    changed = {f"versions.{k}" for k in refs}
    moved_libs = set()
    for section, prefix in (("libraries", ""), ("plugins", "plugins.")):
        o, n = old.get(section, {}), new.get(section, {})
        for k in set(o) | set(n):
            if o.get(k) != n.get(k) or version_ref(o.get(k)) in refs or version_ref(n.get(k)) in refs:
                changed.add(prefix + k)
                if section == "libraries":
                    moved_libs.add(k)
    o, n = old.get("bundles", {}), new.get("bundles", {})
    for k in set(o) | set(n):
        if o.get(k) != n.get(k) or set(o.get(k) or ()) & moved_libs or set(n.get(k) or ()) & moved_libs:
            changed.add(f"bundles.{k}")
    return changed - sibling_entries(old, new)


def sibling_entries(old, new):
    """Catalog entries that only ever name a sibling coordinate. See "SIBLING COORDINATES".

    A library or plugin is a sibling when its coordinate is in SIBLING_GROUP at both revisions; a
    version is one when every library and plugin that refers to it, at both revisions, is, AND no
    build script reads it as a value (`libs.versions.foo`, `findVersion("foo")`). A version read as
    a value can be baked into an artifact -- compose-ai-tools' Gradle plugin embeds the daemon
    version it launches -- so it stays an input. A version also used by anything else stays an
    input, and so does a bundle.
    """
    def coordinate(section, entry):
        if isinstance(entry, str):
            return entry
        if not isinstance(entry, dict):
            return ""
        if section == "plugins":
            return entry.get("id", "")
        return entry.get("module") or f"{entry.get('group', '')}:{entry.get('name', '')}"

    def is_sibling(section, entry):
        c = coordinate(section, entry)
        return c.startswith(SIBLING_GROUP + ":") or (section == "plugins" and c.startswith(SIBLING_GROUP + "."))

    out = set()
    refs = collections.defaultdict(list)
    for cat in (old, new):
        for section, prefix in (("libraries", ""), ("plugins", "plugins.")):
            for k, e in cat.get(section, {}).items():
                sib = is_sibling(section, e)
                r = version_ref(e)
                if r:
                    refs[r].append(sib)
                if sib:
                    out.add(prefix + k)
    for section, prefix in (("libraries", ""), ("plugins", "plugins.")):
        for k in set(old.get(section, {})) | set(new.get(section, {})):
            if prefix + k in out and not all(
                is_sibling(section, cat.get(section, {}).get(k)) for cat in (old, new) if k in cat.get(section, {})
            ):
                out.discard(prefix + k)
    out |= {f"versions.{r}" for r, sibs in refs.items() if sibs and all(sibs) and not read_as_value(r)}
    return out


def read_as_value(version):
    """Does any build script read catalog version `version` itself, rather than through a library?"""
    dotted = re.sub(r"[-_.]", ".", version)
    accessor = re.compile(r"\blibs\.versions\." + re.escape(dotted) + r"(?![A-Za-z0-9_])", re.I)
    by_name = re.compile(r'findVersion\(\s*"' + r"[-_.]".join(map(re.escape, re.split(r"[-_.]", version))) + '"', re.I)
    for root, dirnames, names in os.walk("."):
        dirnames[:] = [d for d in dirnames if d not in ("build", ".gradle", ".git", "node_modules")]
        for n in names:
            if n.endswith(".gradle.kts") or (n.endswith(".kt") and "build-logic" in root):
                text = normalise_script(read(os.path.join(root, n)))
                if accessor.search(text) or by_name.search(text):
                    return True
    return False

def reference_patterns(entries):
    """Regexes that find a use of any of `entries` in a build script.

    Both the generated accessor (`libs.foo.bar`, with `-` and `_` mapped to `.` as Gradle does) and
    the alias as a string (`findLibrary("foo-bar")`, `findVersion("foo")`). Case-insensitive, and a
    longer alias sharing a prefix also matches: both only ever over-publish.
    """
    pats = []
    for e in sorted(entries):
        dotted = re.sub(r"[-_.]", ".", e)
        pats.append(re.compile(r"\blibs\." + re.escape(dotted) + r"(?![A-Za-z0-9_])", re.I))
        name = e.split(".", 1)[1] if e.split(".", 1)[0] in ("versions", "plugins", "bundles") else e
        pats.append(re.compile('"' + r"[-_.]".join(map(re.escape, re.split(r"[-_.]", name))) + '"', re.I))
    return pats

def normalise_script(text):
    # ktfmt may break an accessor chain across lines; `libs\n  .foo` is `libs.foo`.
    return re.sub(r"\s*\.\s*", ".", text)

def references(text, pats):
    text = normalise_script(text)
    return next((p.pattern for p in pats if p.search(text)), None)

def read(path):
    try:
        return open(path, encoding="utf-8", errors="replace").read()
    except OSError:
        return ""

def shared_catalog_use(pats):
    """The shared build file that uses a changed catalog entry, if any. That entry can reach every
    module (a convention plugin's dependency, a plugin on the root classpath), so it publishes all."""
    files = ["settings.gradle.kts", "build.gradle.kts"]
    for root, dirnames, names in os.walk("build-logic"):
        dirnames[:] = [d for d in dirnames if d not in ("build", ".gradle")]
        files += [os.path.join(root, n) for n in names if n.endswith((".kt", ".kts"))]
    for f in files:
        if NOT_SHARED.match(f):
            continue
        text = read(f)
        if f == "settings.gradle.kts":
            # `version("compose-remote", "1.0.0-SNAPSHOT")` in a catalog builder OVERRIDES that
            # entry (snapshot mode only); it is a write, not a use of the catalog's value.
            text = re.sub(r'\bversion\(\s*"[^"]*"\s*,', "version(", text)
        hit = references(shipped_code(text, f), pats)
        if hit:
            return f"{f} ({hit})"
    return None

script_cache = {}
def module_scripts(directory):
    if directory not in script_cache:
        texts = []
        for root, dirnames, names in os.walk(directory):
            dirnames[:] = [d for d in dirnames if d not in ("build", ".gradle", "node_modules")]
            for n in names:
                if n.endswith(".gradle.kts"):
                    path = os.path.join(root, n)
                    texts.append(shipped_code(read(path), path))
        script_cache[directory] = "\n".join(texts)
    return script_cache[directory]

def uses_catalog_change(directory, pats):
    text = module_scripts(directory)
    # A script that reads a TOML file itself (a path in a string literal) is outside what the
    # accessor scan can see. A mention in a comment is not a read, and would dirty every catalog
    # change for no reason.
    return re.search(r'\.toml"', text) is not None or references(text, pats) is not None

PROJECT_WIRING = re.compile(
    r'^[ \t]*(?:include\(\s*"(:[^"]+)"\s*\)|'
    r'project\("(:[^"]+)"\)\.projectDir\s*=\s*file\(\s*"[^"]+"\s*\))[ \t]*$', re.M)

def unrelated_projects_only(tag):
    """Did settings.gradle.kts change only in the include/projectDir lines of projects that no
    published module is built from (and in comments)?"""
    old, new = show(tag, "settings.gradle.kts"), show(head, "settings.gradle.kts")
    if old is None or new is None or '"""' in old + new:
        return False
    related, stack = set(), list(path_to_id)
    while stack:
        q = stack.pop()
        if q not in related:
            related.add(q)
            stack.extend(proj_deps.get(q, ()))
    def rest(text):
        kept = PROJECT_WIRING.sub(
            lambda m: m.group(0) if (m.group(1) or m.group(2)) in related else "", text)
        return code_lines(kept)
    return rest(old) == rest(new)

def shared_verdict(tag, files):
    """(publish everything?, catalog patterns to test each module against)."""
    pats = None
    for f in files:
        if not SHARED.match(f):
            continue
        if NOT_SHARED.match(f):
            print(f"  {tag}: {f} is test-only; not a shared input", file=sys.stderr)
            continue
        if BUILD_ONLY.match(f):
            print(f"  {tag}: {f} is build-only; not a shared input", file=sys.stderr)
            continue
        if f in UNPUBLISHED_BUILD_LOGIC:
            print(f"  {tag}: {f} reaches no published module; not a shared input", file=sys.stderr)
            continue
        if f == CATALOG:
            changes = catalog_changes(tag)
            if changes is None:
                print(f"  {tag}: could not diff {CATALOG}; publishing every module", file=sys.stderr)
                return True, None
            print(f"  {tag}: catalog entries changed: {', '.join(sorted(changes)) or '<none>'}",
                  file=sys.stderr)
            pats = reference_patterns(changes)
            hit = shared_catalog_use(pats) if pats else None
            if hit:
                print(f"  {tag}: a changed catalog entry is used by {hit}; publishing every module",
                      file=sys.stderr)
                return True, None
            continue
        if SHARED_KOTLIN.match(f) and comment_only(tag, f):
            print(f"  {tag}: {f} changed only in comments or whitespace", file=sys.stderr)
            continue
        if SHARED_KOTLIN.match(f) and test_wiring_only(tag, f):
            print(f"  {tag}: {f} changed only in test wiring; not a shared input", file=sys.stderr)
            continue
        if f == "settings.gradle.kts" and unrelated_projects_only(tag):
            print(f"  {tag}: {f} changed only for unpublished projects; not a shared input",
                  file=sys.stderr)
            continue
        print(f"  {tag}: shared build input {f} changed", file=sys.stderr)
        return True, None
    return False, pats

# A test source set of a Gradle project, matched against a path RELATIVE TO THAT PROJECT'S
# DIRECTORY: `src/test`, `src/functionalTest`, and the KMP `src/commonTest`, `src/jvmTest`,
# `src/iosTest`, `src/wasmJsTest`, `src/androidHostTest`… No artifact carries one, so a change that
# touches only these publishes nothing. Every `…Main` source set is published and never matches.
# `src/testFixtures` IS published (`java-test-fixtures` adds it as a variant), so it still counts.
#
# Anchored at a project directory on purpose. A `"../…"` literal is a directory
# a module packages wholesale (`srcDir("../vendored/src")` compiles `vendored/src/test`
# into MAIN), so nothing under one is ever filtered — only a project's own source sets are.
TEST_SOURCE = re.compile(r"^src/(?!testFixtures/)(test[A-Za-z0-9]*|[a-z][A-Za-z0-9]*Test[A-Za-z0-9]*)/")

def test_source(path, projects):
    """Is `path` inside a test source set of one of the project directories `projects`?"""
    return any(path.startswith(d + "/") and TEST_SOURCE.match(path[len(d) + 1:]) for d in projects)

def changed_since(aid, version, inputs, projects):
    """Did anything published from `inputs` move between the tag for `version` and head?"""
    tag = f"v{version}"
    if subprocess.run(["git", "rev-parse", "--verify", "-q", tag + "^{commit}"],
                      capture_output=True).returncode != 0:
        print(f"  {aid}: no tag {tag}; publishing", file=sys.stderr)
        return True
    # `:(top)` anchors each pathspec at the repository root whatever the working directory.
    # `--no-renames`: a main file moved into a test source set must still show as a deletion from
    # main, not only as an addition the test filter would then drop.
    out = git("diff", "--no-renames", "--name-only", f"{tag}..{head}", "--",
              *(f":(top){i}" for i in inputs))
    changed = [f for f in out.split("\n") if f]
    shipped = [f for f in changed if not test_source(f, projects)]
    shipped = [f for f in shipped if not (module_script(f) and test_wiring_only(tag, f))]
    if changed and not shipped:
        print(f"  {aid}: only tests and their wiring changed since {tag}", file=sys.stderr)
    return bool(shipped)

shared_changed = False
catalog_pats = {}  # baseline version -> patterns for the catalog entries changed since it
for version in sorted(set(recorded.values())):
    tag = f"v{version}"
    if subprocess.run(["git", "rev-parse", "--verify", "-q", tag + "^{commit}"],
                      capture_output=True).returncode != 0:
        shared_changed = True
        break
    files = [f for f in git("diff", "--no-renames", "--name-only", f"{tag}..{head}").split("\n") if f]
    shared_changed, pats = shared_verdict(tag, files)
    if shared_changed:
        break
    if pats:
        catalog_pats[version] = pats

if shared_changed:
    print("  a shared build input changed; publishing every module", file=sys.stderr)
    for aid in sorted(modules):
        print(aid)
    sys.exit(0)

dirty = set()
for p, aid in path_to_id.items():
    if aid not in recorded:
        if manifest_path:
            print(f"  {aid}: never published; publishing", file=sys.stderr)
        dirty.add(aid)
        continue
    inputs, projects = module_inputs(p)
    if inputs is None or changed_since(aid, recorded[aid], inputs, projects):
        dirty.add(aid)
    elif recorded[aid] in catalog_pats and any(
        uses_catalog_change(i, catalog_pats[recorded[aid]]) for i in inputs
    ):
        # Every input directory, not only the module's own: an unpublished project it packages
        # can be the one naming the changed entry.
        print(f"  {aid}: uses a changed catalog entry; publishing", file=sys.stderr)
        dirty.add(aid)

# Rule 2: a dirty module's dependents are dirty too, transitively, and so are its dependencies: its
# POM names them at this release's version.
rev = collections.defaultdict(set)
for aid, ds in deps.items():
    for d in ds:
        rev[d].add(aid)
        rev[aid].add(d)
stack = list(dirty)
while stack:
    m = stack.pop()
    for r in rev.get(m, ()):
        if r not in dirty:
            dirty.add(r)
            stack.append(r)

print(f"  {len(dirty)} of {len(modules)} modules publish", file=sys.stderr)
for aid in sorted(dirty):
    print(aid)
PY
