#!/usr/bin/env bash
# Builds libmatrix_sdk_ffi for the host from matrix-rust-sdk's sources in $1 into $2 for platform
# $3; called by host-natives/build.sh, which checked out the sources at the recipe's commit. Prints
# the library.
#
# As matrix-rust-components-kotlin builds it for Android (`cargo xtask kotlin
# build-android-library`: `cargo rustc --lib --crate-type cdylib` of bindings/matrix-sdk-ffi, with
# its Kotlin features and the small-release-stripped profile), for x86_64-unknown-linux-gnu. The
# sources are matrix-rust-sdk's, unchanged, except that host/host_platform.rs is added as a module:
# the no-op Java_org_matrix_rustsdk_Android_init that the Android build gets from
# src/platform/android_platform.rs, which is Android-only.
#
# Off Android the crate depends on neither jni nor rustls-platform-verifier, logs to stderr (not
# stdout, the simulator's control channel), and links only glibc: SQLite and aws-lc are bundled.
#
# Needs cargo and rustc at the recipe's `rust` version (rustup installs it from rust-toolchain
# when present), and a C compiler for aws-lc-sys and SQLite.
set -euo pipefail

here="$(cd "$(dirname "$0")" && pwd)"
src="$1"
out="$2"
platform="$3"
prop() { sed -n "s/^$1=//p" "$here/recipe.properties"; }

case "$platform" in
  linux-x86_64) target=x86_64-unknown-linux-gnu ;;
  *)
    echo "host-natives: matrix-sdk-ffi has no build for $platform" >&2
    exit 1
    ;;
esac
rust="$(prop rust)"
features="$(prop features)"
profile="$(prop profile)"
crate="$src/bindings/matrix-sdk-ffi"

if command -v rustup >/dev/null; then
  rustup toolchain install --profile minimal "$rust" >&2
  rustup target add --toolchain "$rust" "$target" >&2
  cargo=(rustup run "$rust" cargo)
else
  cargo=(cargo)
fi
have="$("${cargo[@]}" --version)"
echo "host-natives: building with $have" >&2

# The features and profile have to be the Android build's: xtask's defaults at this commit, unless
# the workspace overrides them in [workspace.metadata.xtask], which this commit does not.
if grep -q '^\[workspace\.metadata\.xtask\]' "$src/Cargo.toml"; then
  echo "host-natives: matrix-rust-sdk now sets [workspace.metadata.xtask]; re-check features" >&2
  exit 1
fi
grep -q "\"$features\".to_string()" "$src/xtask/src/kotlin.rs" || {
  echo "host-natives: xtask's Kotlin features are no longer $features; re-check recipe.properties" >&2
  exit 1
}
grep -q "^\[profile\.$profile\]" "$src/Cargo.toml" || {
  echo "host-natives: matrix-rust-sdk has no profile $profile" >&2
  exit 1
}

# The JNI entry point Element X calls before anything else.
android_init="$crate/src/platform/android_platform.rs"
grep -q '#\[jni_mangle("org.matrix.rustsdk.Android", "init")\]' "$android_init" || {
  echo "host-natives: $android_init no longer defines org.matrix.rustsdk.Android.init" >&2
  exit 1
}
cp "$here/host/host_platform.rs" "$crate/src/host_platform.rs"
printf '\n// android-simulator host build.\n#[cfg(not(target_os = "android"))]\nmod host_platform;\n' \
  >>"$crate/src/lib.rs"

# --build-id: the Android build links with it too; the CLI reads build IDs from libraries. Not
# --locked: at this commit Cargo.lock lags the manifests (vodozemac's bump needs newer
# curve25519-dalek and sha2), and the Android build lets cargo bring it up to date as well; the
# lock it resolved ships in the archive (licenses/Cargo.lock).
(
  cd "$src"
  RUSTFLAGS="${RUSTFLAGS:-} -Clink-args=-Wl,--build-id" \
    "${cargo[@]}" rustc --lib --target "$target" --profile "$profile" \
    --package matrix-sdk-ffi --features "$features" --crate-type cdylib >&2
)
lib="$out/libmatrix_sdk_ffi.so"
cp "$src/target/$target/$profile/libmatrix_sdk_ffi.so" "$lib"
strip --strip-unneeded "$lib"

# Only glibc (and libgcc_s, for unwinding): no liblog, no libssl.
needed="$(objdump -p "$lib" | awk '$1 == "NEEDED" { print $2 }' |
  grep -v -E '^(libc|libm|libdl|libpthread|librt|libgcc_s|ld-linux-x86-64)\.so' || true)"
if [[ -n "$needed" ]]; then
  echo "host-natives: $lib needs libraries other than glibc's:" >&2
  echo "$needed" >&2
  exit 1
fi
# The JNI entry point and the UniFFI surface the Kotlin bindings bind to.
symbols="$(nm -D --defined-only "$lib" | awk '{ print $3 }')"
grep -q -x Java_org_matrix_rustsdk_Android_init <<<"$symbols" || {
  echo "host-natives: $lib does not export Java_org_matrix_rustsdk_Android_init" >&2
  exit 1
}
exports="$(grep -c -E '^uniffi_matrix_sdk_ffi_' <<<"$symbols" || true)"
[[ "$exports" -gt 0 ]] || { echo "host-natives: $lib exports no UniFFI functions" >&2; exit 1; }
echo "host-natives: $lib exports $exports UniFFI functions" >&2

mkdir -p "$out/licenses"
cp "$src/LICENSE" "$out/licenses/matrix-rust-sdk.txt"
cp "$src/Cargo.lock" "$out/licenses/Cargo.lock"

echo "$lib"
