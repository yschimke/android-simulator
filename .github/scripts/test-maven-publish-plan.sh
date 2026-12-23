#!/usr/bin/env bash
# Fixture tests for maven-publish-plan.sh.
#
# Builds a throwaway repository shaped like this one, with a few more edges between modules, tags
# it, then checks which modules the plan publishes after each kind of change. Runs against a
# `--manifest`, so it never talks to Maven Central. Ported from rc-players.
set -euo pipefail

repo_root=$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)
plan="${repo_root}/.github/scripts/maven-publish-plan.sh"
fixture=$(mktemp -d)
trap 'rm -rf "${fixture}"' EXIT

g() { git -C "${fixture}/repo" -c user.name=fixture -c user.email=fixture@example.invalid \
  -c commit.gpgsign=false -c tag.gpgsign=false "$@"; }

published() {
  # published <dir> <artifactId> [extra build-file lines...]
  local dir="$1" aid="$2"
  shift 2
  mkdir -p "${fixture}/repo/${dir}/src"
  echo "// ${aid}" >"${fixture}/repo/${dir}/src/Main.kt"
  {
    echo 'plugins { id("composeai.maven-publishing") }'
    printf '%s\n' "$@"
    echo "composeAiMavenPublishing { coordinates(artifactId = \"${aid}\") }"
  } >"${fixture}/repo/${dir}/build.gradle.kts"
}

mkdir -p "${fixture}/repo"
g init -q -b main
cat >"${fixture}/repo/settings.gradle.kts" <<'EOF'
include(":lib")

project(":lib").projectDir = file("lib")

include(":app")

project(":app").projectDir = file("app")

include(":app-dist")

project(":app-dist").projectDir = file("app-dist")

include(":wrapped")

project(":wrapped").projectDir =
  file("nested/wrapped")

include(":simulator-testing")

project(":simulator-testing").projectDir = file("testing")

include(":literal-dist")

project(":literal-dist").projectDir = file("literal-dist")

include(":other")

project(":other").projectDir = file("other")
EOF
published lib lib
# Unpublished, no maven-publishing plugin, depends on a published module.
mkdir -p "${fixture}/repo/app/src"
echo '// app' >"${fixture}/repo/app/src/Main.kt"
echo 'dependencies { implementation(project(":lib")); implementation(libs.okio) }' >"${fixture}/repo/app/build.gradle.kts"
# Packages the unpublished module's output.
published app-dist app-dist 'tasks.register("zip") { dependsOn(":app:dist"); from(project(":app").layout.buildDirectory) }'
# Its `projectDir` is on a line of its own, as ktfmt wraps a long one.
published nested/wrapped wrapped
# Applies the plugin, but is on the plan's NOT_RELEASED list.
published testing simulator-testing 'dependencies { api(project(":lib")) }'
# Reads a sibling directory through a `"../…"` literal.
published literal-dist literal-dist 'sourceSets { main { srcDir("../vendored/src") } }'
mkdir -p "${fixture}/repo/vendored/src"
echo '// vendored' >"${fixture}/repo/vendored/src/V.kt"
# Names `:lib` only in comments, which are not dependencies: a `lib` change must not reach `other`.
published other other '// mirrors api(project(":lib")) in its sibling' '/* project(":lib") */' 'dependencies { api(libs.composeai.daemon.protocol) }'
mkdir -p "${fixture}/repo/gradle" "${fixture}/repo/build-logic/src/main/kotlin" "${fixture}/repo/build-logic/src/test/kotlin"
cat >"${fixture}/repo/gradle/libs.versions.toml" <<'EOF'
[versions]
kotlinCore = "2.1.0"
okio = "3.9.0"
composeai-contracts = "3.0.0"
unused = "1.0"

[libraries]
okio = { module = "com.squareup.okio:okio", version.ref = "okio" }
kotlin-stdlib = { module = "org.jetbrains.kotlin:kotlin-stdlib", version.ref = "kotlinCore" }
composeai-daemon-protocol = { module = "ee.schimke.composeai:daemon-protocol", version.ref = "composeai-contracts" }
EOF
cat >"${fixture}/repo/build-logic/src/main/kotlin/Conventions.kt" <<'EOF'
// Reads the Kotlin version off the catalog.
fun kotlinVersion(libs: Any) = find(libs, "kotlinCore")
EOF
echo 'class ConventionsTest' >"${fixture}/repo/build-logic/src/test/kotlin/ConventionsTest.kt"
cat >"${fixture}/repo/build.gradle.kts" <<'EOF'
// The root build.
plugins { id("base") }
apply(from = "root-tasks.gradle.kts")
EOF
echo 'tasks.register("publishAll")' >"${fixture}/repo/root-tasks.gradle.kts"
mkdir -p "${fixture}/repo/docs"
echo 'docs' >"${fixture}/repo/docs/README.md"
g add -A
g commit -q -m base
g tag v1.0.0

cat >"${fixture}/manifest.json" <<'EOF'
{"modules": {"lib": "1.0.0", "app-dist": "1.0.0", "wrapped": "1.0.0",
             "literal-dist": "1.0.0", "other": "1.0.0"}}
EOF

failures=0
check() {
  # check [--released] <name> <expected, space-separated> <change command...>
  #
  # --released tags the change as v1.1.0 and records every module as published there, so nothing
  # has changed since any baseline: whatever still publishes is publishing because the plan could
  # not tell, which is what the fail-open cases need to isolate.
  local released=false
  if [ "$1" = "--released" ]; then released=true; shift; fi
  local name="$1" expected="$2" manifest="${fixture}/manifest.json"
  shift 2
  g checkout -q --detach v1.0.0
  (cd "${fixture}/repo" && "$@")
  g add -A
  g commit -q -m "${name}"
  if [ "${released}" = true ]; then
    g tag -f v1.1.0 >/dev/null
    manifest="${fixture}/manifest-1.1.0.json"
    sed 's/1\.0\.0/1.1.0/g' "${fixture}/manifest.json" >"${manifest}"
  fi
  local actual
  if ! actual=$(cd "${fixture}/repo" && "${plan}" --head HEAD --manifest "${manifest}" 2>"${fixture}/stderr" | paste -sd' ' -); then
    echo "FAIL ${name}: plan exited non-zero" >&2
    cat "${fixture}/stderr" >&2
    failures=$((failures + 1))
    return
  fi
  if [ "${actual}" = "${expected}" ]; then
    echo "ok   ${name}: ${actual:-<none>}"
  else
    echo "FAIL ${name}: expected '${expected:-<none>}', got '${actual:-<none>}'" >&2
    cat "${fixture}/stderr" >&2
    failures=$((failures + 1))
  fi
}

check "library change reaches a dist through an unpublished module" "app-dist lib" \
  sh -c 'echo "// changed" >>lib/src/Main.kt'
check "unpublished module change reaches the dist that packages it" "app-dist" \
  sh -c 'echo "// changed" >>app/src/Main.kt'
check "a module whose projectDir is wrapped is found" "wrapped" \
  sh -c 'echo "// changed" >>nested/wrapped/src/Main.kt'
check "a module no release uploads never publishes" "" \
  sh -c 'echo "// changed" >>testing/src/Main.kt'
# The dist's POM names a published dependency at the release's version, so it publishes too.
check "a published module takes its published dependencies along" "app-dist lib" \
  sh -c 'printf "%s\n" "dependencies { api(project(\":lib\")) }" >>app-dist/build.gradle.kts'
check "a \"../\" literal in the build file is an input" "literal-dist" \
  sh -c 'echo "// changed" >>vendored/src/V.kt'
check "a change outside every input publishes nothing" "" \
  sh -c 'echo "more docs" >>docs/README.md'
check --released "an unresolvable project edge fails open" "app-dist" \
  sh -c 'echo "dependencies { implementation(project(\":missing\")) }" >>app/build.gradle.kts'
check --released "an input escaping the repository fails open" "other" \
  sh -c 'echo "val x = file(\"../../outside\")" >>other/build.gradle.kts'

check "a catalog entry an unpublished module uses publishes the dist packaging it" "app-dist" \
  sed -i 's/okio = "3.9.0"/okio = "3.10.0"/' gradle/libs.versions.toml
check "a catalog entry nobody uses publishes nothing" "" \
  sed -i 's/unused = "1.0"/unused = "2.0"/' gradle/libs.versions.toml
check "a catalog entry build-logic reads publishes everything" "app-dist lib literal-dist other wrapped" \
  sed -i 's/kotlinCore = "2.1.0"/kotlinCore = "2.2.0"/' gradle/libs.versions.toml
check "a sibling coordinate is a floor, not an input" "" \
  sed -i 's/composeai-contracts = "3.0.0"/composeai-contracts = "3.1.0"/' gradle/libs.versions.toml
check "a build-logic test change publishes nothing" "" \
  sh -c 'echo "class AnotherTest" >>build-logic/src/test/kotlin/ConventionsTest.kt'
check "a build-logic main change publishes everything" "app-dist lib literal-dist other wrapped" \
  sh -c 'echo "val x = 1" >>build-logic/src/main/kotlin/Conventions.kt'
check "a comment-only root build edit publishes nothing" "" \
  sed -i 's|// The root build.|// The root build, reworded.|' build.gradle.kts
check "release wiring in root-tasks.gradle.kts publishes nothing" "" \
  sh -c 'echo "tasks.register(\"printPublishSet\")" >>root-tasks.gradle.kts'

check "ReleaseDownload.kt, which only unpublished modules use, publishes nothing" "" \
  sh -c 'd=build-logic/src/main/kotlin/ee/schimke/composeai/buildlogic; mkdir -p $d && echo "object ReleaseDownload" >$d/ReleaseDownload.kt'
check "a new sample app in settings.gradle.kts publishes nothing" "" \
  sh -c 'mkdir -p samples/new && echo "plugins {}" >samples/new/build.gradle.kts &&
    printf "%s\n" "// A sample." "include(\":samples:new\")" "project(\":samples:new\").projectDir =" "  file(\"samples/new\")" >>settings.gradle.kts'
check "a published module's project moving in settings.gradle.kts publishes everything" "app-dist lib literal-dist other wrapped" \
  sh -c 'git mv app app2 && sed -i "s|file(\"app\")|file(\"app2\")|" settings.gradle.kts'
check "any other settings.gradle.kts change publishes everything" "app-dist lib literal-dist other wrapped" \
  sh -c 'echo "enableFeaturePreview(\"X\")" >>settings.gradle.kts'

# A test-only change publishes nothing: no artifact carries a test source set. Covers the JVM
# `src/test` and the KMP `…Test` source sets, in published and unpublished projects alike.
check "a test-source-only change publishes nothing" "" \
  sh -c 'mkdir -p lib/src/commonTest lib/src/jvmTest app/src/test other/src/iosTest other/src/iosArm64Test app-dist/src/wasmJsTest app/src/androidHostTest &&
    echo "class LibTest" >lib/src/commonTest/LibTest.kt &&
    echo "class LibJvmTest" >lib/src/jvmTest/LibJvmTest.kt &&
    echo "class AppTest" >app/src/test/AppTest.kt &&
    echo "class AppHostTest" >app/src/androidHostTest/AppHostTest.kt &&
    echo "class OtherTest" >other/src/iosTest/OtherTest.kt &&
    echo "class OtherArmTest" >other/src/iosArm64Test/OtherArmTest.kt &&
    echo "class DistTest" >app-dist/src/wasmJsTest/DistTest.kt'
# ...but `src/testFixtures` is published as a variant by `java-test-fixtures`, so it counts.
check "a testFixtures change publishes" "app-dist lib" \
  sh -c 'mkdir -p lib/src/testFixtures && echo "class LibFixture" >lib/src/testFixtures/LibFixture.kt'
# A test change beside a main change still publishes the module.
check "a test change beside a main change publishes" "app-dist lib" \
  sh -c 'mkdir -p lib/src/commonTest lib/src/commonMain &&
    echo "class LibTest" >lib/src/commonTest/LibTest.kt && echo "class Lib" >lib/src/commonMain/Lib.kt'
# A main file moved into a test source set is still a deletion from main (`--no-renames`).
check "a main file moved into a test source set publishes" "app-dist lib" \
  sh -c 'mkdir -p lib/src/test && git mv lib/src/Main.kt lib/src/test/Main.kt'
# Only a PROJECT's test source sets are excluded: a directory packaged through a `"../…"` literal
# (`srcDir("../vendored/src")`) compiles its `test/` subdirectory into main.
check "a test-named directory under a packaged input still publishes" "literal-dist" \
  sh -c 'mkdir -p vendored/src/test && echo "// vendored" >vendored/src/test/T.kt'

# This repository's own build files parse, and with no baseline everything released publishes.
echo '{"modules": {}}' >"${fixture}/empty.json"
actual=$(cd "${repo_root}" && "${plan}" --head HEAD --manifest "${fixture}/empty.json" 2>"${fixture}/stderr" | paste -sd' ' -) || true
if [ "${actual}" = "simulator-launch simulator-plugin-api" ]; then
  echo "ok   this repository: ${actual}"
else
  echo "FAIL this repository: got '${actual:-<none>}'" >&2
  cat "${fixture}/stderr" >&2
  failures=$((failures + 1))
fi

if [ "${failures}" -ne 0 ]; then
  echo "${failures} publish-plan fixture case(s) failed" >&2
  exit 1
fi
