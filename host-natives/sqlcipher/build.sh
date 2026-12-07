#!/usr/bin/env bash
# Builds libsqlcipher for the host from sqlcipher-android's sources in $1 into $2 for platform $3;
# called by host-natives/build.sh, which checked out the sources at the recipe's commit. Prints the
# library.
#
# As sqlcipher-android's ndk-build does (sqlcipher/src/main/jni): the SQLCipher amalgamation,
# generated from its sqlcipher submodule (`./configure --with-tempstore=yes --disable-tcl && make
# sqlite3.c`, as its Gradle build does; needs tclsh), compiled with the Android.mk's CFLAGS
# (SQLITE_HAS_CODEC over libtomcrypt), the JNI layer beside it, and libtomcrypt as a static
# library. The sources are unchanged; only the NDK's <android/log.h> is a host stand-in
# (host/include), which logs to stderr. The JNI layer ships its own <jni.h> (Android's), whose
# function tables are the JVM's.
#
# The library exports only JNI_OnLoad, which registers every native method, and binds its own
# SQLite symbols (-Bsymbolic): the JVM may have another SQLite loaded (sqliteJni, Robolectric's).
set -euo pipefail

here="$(cd "$(dirname "$0")" && pwd)"
src="$1"
out="$2"
platform="$3"
jobs="${HOST_NATIVES_JOBS:-$(getconf _NPROCESSORS_ONLN 2>/dev/null || echo 4)}"
prop() { sed -n "s/^$1=//p" "$here/recipe.properties"; }

case "$platform" in
  linux-x86_64) ;;
  *)
    echo "host-natives: sqlcipher has no build for $platform" >&2
    exit 1
    ;;
esac
command -v tclsh >/dev/null || {
  echo "host-natives: generating the SQLCipher amalgamation needs tclsh (Tcl) on PATH" >&2
  exit 1
}
cc="${CC:-gcc}"
cxx="${CXX:-g++}"
jni="$src/sqlcipher/src/main/jni"

# The submodules, at the commits sqlcipher-android's gitlinks name, which the recipe pins as well.
fetch_submodule() { # <path> <repository> <commit property>
  local dir="$src/$1" commit gitlink
  commit="$(prop "$3")"
  gitlink="$(git -C "$src" ls-tree HEAD "$1" | awk '{ print $3 }')"
  if [[ "$gitlink" != "$commit" ]]; then
    echo "host-natives: sqlcipher-android pins $1 at $gitlink, the recipe at $commit" >&2
    exit 1
  fi
  rm -rf "$dir"
  mkdir -p "$dir"
  git -C "$dir" init -q
  git -C "$dir" fetch -q --depth 1 "https://github.com/$2" "$commit"
  git -C "$dir" checkout -q FETCH_HEAD
}
fetch_submodule sqlcipher/src/main/jni/sqlcipher/src sqlcipher/sqlcipher sqlcipher_commit
fetch_submodule sqlcipher/src/main/jni/libtomcrypt/src sqlcipher/libtomcrypt libtomcrypt_commit

# The amalgamation, as sqlcipher-android's generateAmalgamation task makes it.
(
  cd "$jni/sqlcipher/src"
  ./configure --with-tempstore=yes --disable-tcl >&2
  make sqlite3.c >&2
)
cp "$jni/sqlcipher/src/sqlite3.c" "$jni/sqlcipher/src/sqlite3.h" "$jni/sqlcipher/"

# Make's `VAR := a \ b \ ...` (or +=) list in an Android.mk, one word a line: its first assignment
# only (sqlcipher/Android.mk names the OpenSSL prebuilt's sources further down).
mk_list() { # <Android.mk> <VAR>
  awk -v var="$2" '
    !done && $1 == var && ($2 == ":=" || $2 == "+=") { on = 1; sub(/^[^=]*=/, "") }
    on { line = $0; more = sub(/\\[ \t]*$/, "", line); n = split(line, w); for (i = 1; i <= n; i++) print w[i]; if (!more) { on = 0; done = 1 } }
  ' "$1"
}

# libtomcrypt, a static library as ndk-build makes it: its source list includes programs with a
# main(), which an archive leaves out unless something needs them.
tomcrypt="$jni/libtomcrypt"
tomcrypt_flags=()
while read -r flag; do tomcrypt_flags+=("$flag"); done < <(mk_list "$tomcrypt/Android.mk" LOCAL_CFLAGS)
[[ " ${tomcrypt_flags[*]} " == *" -DLTC_SOURCE "* ]] || {
  echo "host-natives: libtomcrypt/Android.mk's CFLAGS changed: ${tomcrypt_flags[*]}" >&2
  exit 1
}
objects="$out/../sqlcipher-objects"
rm -rf "$objects"
mkdir -p "$objects/tomcrypt"
pids=()
wait_some() {
  if (( ${#pids[@]} >= jobs )); then
    wait "${pids[0]}"
    pids=("${pids[@]:1}")
  fi
}
tomcrypt_objs=()
while read -r file; do
  obj="$objects/tomcrypt/$(echo "$file" | tr / _ | sed 's/\.c$/.o/')"
  # shellcheck disable=SC2086 # CFLAGS is a list of flags.
  "$cc" ${CFLAGS:-} "${tomcrypt_flags[@]}" -fPIC -fvisibility=hidden \
    -I "$tomcrypt/src/src/headers" -c "$tomcrypt/$file" -o "$obj" >&2 &
  pids+=($!)
  tomcrypt_objs+=("$obj")
  wait_some
done < <(mk_list "$tomcrypt/Android.mk" LOCAL_SRC_FILES)
for pid in ${pids[@]+"${pids[@]}"}; do wait "$pid"; done
pids=()
rm -f "$objects/libtomcrypt.a"
ar rcs "$objects/libtomcrypt.a" "${tomcrypt_objs[@]}"

# SQLCipher and the JNI layer, with the Android.mk's default CFLAGS (the published build's: it
# names libtomcrypt as the provider).
mk="$jni/sqlcipher/Android.mk"
flags=()
# The `else` branch's list: the first assignment passes an external SQLCIPHER_CFLAGS through.
while read -r flag; do flags+=("$flag"); done < <(
  sed -n '/Using default internal CFLAGS/,/^endif/p' "$mk" | grep -o -- '-D[A-Za-z0-9_=]*'
)
[[ " ${flags[*]} " == *" -DSQLCIPHER_CRYPTO_LIBTOMCRYPT "* && " ${flags[*]} " == *" -DSQLITE_HAS_CODEC "* ]] || {
  echo "host-natives: sqlcipher/Android.mk's CFLAGS changed: ${flags[*]}" >&2
  exit 1
}
flags+=(-DNDEBUG -O2 -fPIC -fvisibility=hidden)
includes=(
  -I "$here/host/include"
  -I "$jni/sqlcipher" -I "$jni/sqlcipher/nativehelper" -I "$tomcrypt/src/src/headers"
)
jni_objs=()
while read -r file; do
  obj="$objects/$(basename "${file%.*}").o"
  case "$file" in
    *.c)
      # shellcheck disable=SC2086 # CFLAGS is a list of flags.
      "$cc" ${CFLAGS:-} "${flags[@]}" "${includes[@]}" -c "$jni/sqlcipher/$file" -o "$obj" >&2 &
      ;;
    *)
      # shellcheck disable=SC2086 # CXXFLAGS is a list of flags.
      "$cxx" ${CXXFLAGS:-} "${flags[@]}" -std=gnu++17 -Wno-conversion-null "${includes[@]}" \
        -c "$jni/sqlcipher/$file" -o "$obj" >&2 &
      ;;
  esac
  pids+=($!)
  jni_objs+=("$obj")
  wait_some
done < <(mk_list "$mk" LOCAL_SRC_FILES)
for pid in ${pids[@]+"${pids[@]}"}; do wait "$pid"; done
[[ ${#jni_objs[@]} -gt 0 ]] || { echo "host-natives: no sources in $mk" >&2; exit 1; }

lib="$out/libsqlcipher.so"
exports="$out/../sqlcipher.map"
printf '{ global: JNI_OnLoad; local: *; };\n' >"$exports"
# shellcheck disable=SC2086 # LDFLAGS is a list of flags.
"$cxx" ${LDFLAGS:-} -shared -o "$lib" "${jni_objs[@]}" "$objects/libtomcrypt.a" \
  -Wl,--version-script="$exports" -Wl,-Bsymbolic -Wl,--exclude-libs,ALL \
  -Wl,-z,defs -Wl,-z,noexecstack -Wl,--build-id \
  -static-libstdc++ -static-libgcc -ldl -lpthread -lm >&2
strip --strip-unneeded "$lib"

defined="$(nm -D --defined-only "$lib" | awk '{ print $3 }' | grep -v '^$')"
[[ "$defined" == "JNI_OnLoad" ]] || {
  echo "host-natives: $lib exports more than JNI_OnLoad:" >&2
  echo "$defined" >&2
  exit 1
}
undefined="$(nm -D --undefined-only "$lib" | awk '$1 == "U" { print $2 }' | grep -v -E '@(GLIBC|GCC)_' || true)"
if [[ -n "$undefined" ]]; then
  echo "host-natives: $lib needs symbols other than glibc's:" >&2
  echo "$undefined" >&2
  exit 1
fi
if nm -D --undefined-only "$lib" | awk '{ print $2 }' | grep -q -E '^(printf|puts|putchar|vprintf)(@|$)'; then
  echo "host-natives: $lib writes to stdout" >&2
  exit 1
fi

mkdir -p "$out/licenses"
cp "$src/LICENSE" "$out/licenses/sqlcipher-android.txt"
cp "$jni/sqlcipher/src/LICENSE.md" "$out/licenses/sqlcipher.txt" 2>/dev/null ||
  cp "$jni/sqlcipher/src/LICENSE" "$out/licenses/sqlcipher.txt"
for licence in LICENSE LICENSE.txt; do
  if [[ -f "$tomcrypt/src/$licence" ]]; then cp "$tomcrypt/src/$licence" "$out/licenses/libtomcrypt.txt"; fi
done

echo "$lib"
