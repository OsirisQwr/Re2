# Standalone build environment for Resident Evil 2 Android (Clean-Room Cranelift ARM64 Lazy JIT).
#   ./build.sh --lazy
FROM debian:bookworm

RUN apt-get update && apt-get install -y --no-install-recommends \
      clang lld cmake ninja-build make gdb git curl ca-certificates unzip xz-utils file binutils \
      python3 python3-pip pkg-config g++ openjdk-17-jdk-headless \
      glslang-tools spirv-tools libvulkan-dev mesa-vulkan-drivers vulkan-tools \
      xvfb x11-utils imagemagick libx11-dev libxext-dev \
 && rm -rf /var/lib/apt/lists/*

ENV RUSTUP_HOME=/opt/rustup CARGO_HOME=/opt/cargo
RUN curl -sSf https://sh.rustup.rs | sh -s -- -y --profile minimal --default-toolchain stable \
 && /opt/cargo/bin/rustup target add aarch64-linux-android

ARG ANDROID=1
ENV ANDROID_SDK=/sdk ANDROID_HOME=/sdk
# Google's SDK downloads sometimes arrive broken ("Error on ZipFile unknown archive"): retry them.
RUN if [ "$ANDROID" = 1 ]; then \
      mkdir -p /sdk/cmdline-tools && cd /tmp && \
      curl -fsSL --retry 5 --retry-all-errors -o clt.zip https://dl.google.com/android/repository/commandlinetools-linux-11076708_latest.zip && \
      unzip -q clt.zip && mv cmdline-tools /sdk/cmdline-tools/latest && rm clt.zip && \
      yes | /sdk/cmdline-tools/latest/bin/sdkmanager --licenses >/dev/null && \
      ok=0 && \
      for n in 1 2 3 4 5 6; do \
        if /sdk/cmdline-tools/latest/bin/sdkmanager "platforms;android-35" "build-tools;35.0.0" \
             "ndk;27.3.13750724" "cmake;3.31.6" "platform-tools" >/dev/null \
           && [ -f /sdk/platforms/android-35/android.jar ] && [ -x /sdk/build-tools/35.0.0/apksigner ] \
           && [ -d /sdk/ndk/27.3.13750724/toolchains ] && [ -x /sdk/cmake/3.31.6/bin/cmake ] \
           && [ -x /sdk/platform-tools/adb ]; then ok=1; break; fi; \
        echo "SDK download failed (attempt $n), retrying"; rm -rf /sdk/.temp /sdk/.downloadIntermediates; sleep $((n * 20)); \
      done && [ "$ok" = 1 ]; \
    fi
ENV PATH=/opt/cargo/bin:/sdk/platform-tools:$PATH
WORKDIR /w
