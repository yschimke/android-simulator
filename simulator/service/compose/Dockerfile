# simulator-service for a machine of your own (docs/SELF_HOSTING.md): one image, run as `web`,
# `runner` and `egress` by compose.yaml. Built where it runs, not published: it holds the Android
# SDK platform's android.jar, whose licence does not allow passing it on. The build context is
# simulator/service.

# This release's two archives, each checked by its .sha256. To build from a checkout instead, give
# a directory holding both, named as below: `--build-context dist=<dir>`.
FROM eclipse-temurin:21-jre-noble AS download
ARG VERSION
RUN apt-get update && apt-get install -y --no-install-recommends ca-certificates curl
WORKDIR /dist
RUN test -n "$VERSION" || { echo "VERSION is an android-simulator release, such as 1.26.0" >&2; exit 1; }; \
  set -e; for name in simulator-service android-simulator; do \
    url="https://github.com/yschimke/android-simulator/releases/download/v$VERSION/$name-$VERSION.tar.gz"; \
    curl -fsSL --retry 3 -O "$url"; \
    curl -fsSL --retry 3 "$url.sha256" | sha256sum -c -; \
    mv "$name-$VERSION.tar.gz" "$name.tar.gz"; \
  done

FROM scratch AS dist
COPY --from=download /dist/ /

FROM eclipse-temurin:21-jre-noble
# bubblewrap jails every app; ffmpeg decodes their audio; Mesa draws their OpenGL.
# WebKitGTK shows their WebViews' pages on the apksim backend, on an X server that nobody sees, with
# GStreamer's FFmpeg plugin for H.264 (.github/workflows/service-images.yml checks these packages).
RUN apt-get update && \
  apt-get install -y --no-install-recommends bubblewrap ca-certificates curl ffmpeg \
    gstreamer1.0-libav libegl1 libgl1-mesa-dri libgles2 libwebkit2gtk-4.1-0 libxtst6 unzip xvfb && \
  rm -rf /var/lib/apt/lists/*
COPY --from=dist /simulator-service.tar.gz /android-simulator.tar.gz /tmp/dist/
COPY guest/versions.env /tmp/versions.env
# Everything a simulator would otherwise download, since the runner has no network: the SDK
# platform and Robolectric's android-all, both checked against versions.env, and the host builds
# of apps' native libraries, which android-simulator checks against its index. Also the apksim that
# a session can choose instead of the simulator, which android-simulator checks as well.
RUN bash -euo pipefail -c '\
  for name in simulator-service android-simulator; do \
    mkdir "/opt/$name"; \
    tar -xzf "/tmp/dist/$name.tar.gz" -C "/opt/$name" --strip-components=1 --no-same-owner; \
  done; \
  source /tmp/versions.env; \
  curl -fsSL --retry 3 -o /tmp/platform.zip "$ANDROID_PLATFORM_URL"; \
  echo "$ANDROID_PLATFORM_SHA256  /tmp/platform.zip" | sha256sum -c -; \
  unzip -q /tmp/platform.zip -d /tmp/platform; \
  mkdir -p /opt/android-sdk/platforms /opt/android-all /opt/host-natives; \
  api=$(basename "$ANDROID_PLATFORM_URL" .zip); api=${api#platform-}; api=${api%%[._]*}; \
  mv /tmp/platform/* "/opt/android-sdk/platforms/android-$api"; \
  jar=$(/opt/simulator-service/bin/simulator-service --android-all-name /opt/android-simulator "$api"); \
  version=${jar#android-all-instrumented-}; version=${version%.jar}; \
  path=org/robolectric/android-all-instrumented/$version/$jar; \
  curl -fsSL --retry 3 -o "/opt/android-all/$jar" \
    "https://maven-central.storage-download.googleapis.com/maven2/$path" || \
    curl -fsSL --retry 3 -o "/opt/android-all/$jar" "https://repo1.maven.org/maven2/$path"; \
  sha256=ANDROID_ALL_SHA256_$api; \
  echo "${!sha256}  /opt/android-all/$jar" | sha256sum -c -; \
  /opt/android-simulator/bin/android-simulator host-natives --dir /opt/host-natives; \
  apksim=$(XDG_CACHE_HOME=/tmp/cache \
    /opt/android-simulator/bin/android-simulator aglose-bridge --install); \
  mv "$(dirname "$apksim")" /opt/apksim; \
  rm -rf /tmp/*'
# `web` holds the tokens and `runner` runs the apps, so they are different users, in one group for
# the socket between them. New volumes take these directories' owners.
RUN groupadd --gid 10001 sim && \
  useradd --uid 10001 --gid sim --home-dir /var/lib/sim-web --shell /usr/sbin/nologin sim-web && \
  useradd --uid 10002 --gid sim --home-dir /var/lib/sim-run --shell /usr/sbin/nologin sim-run && \
  install -d -o sim-web -g sim -m 0700 /var/lib/sim-web && \
  install -d -o sim-run -g sim -m 0700 /var/lib/sim-run && \
  install -d -o sim-run -g sim -m 2770 /run/sim && \
  install -d -o sim-web -g sim -m 2770 /run/sim-egress
ENV ANDROID_HOME=/opt/android-sdk \
  ANDROID_SIMULATOR_HOME=/opt/android-simulator \
  SIM_ROBOLECTRIC_DEPS_DIR=/opt/android-all \
  SIM_HOST_NATIVES_DIR=/opt/host-natives \
  SIM_AGLOSE_APKSIM=/opt/apksim
USER sim-web
ENTRYPOINT ["/opt/simulator-service/bin/simulator-service"]
