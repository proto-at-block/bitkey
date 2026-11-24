FROM ubuntu:jammy-20240911.1 AS base

ENV ANDROID_BUILD_TOOLS_VERSION="36.0.0"
ENV ANDROID_NDK_VERSION="25.2.9519653"

# The base image is fixed, but Ubuntu's live apt repositories remove superseded
# package revisions. Pin the repository state so release tags remain
# buildable when Ubuntu publishes a newer curl, git, or OpenJDK package.
# Refresh this timestamp through the reviewed snapshot-refresh workflow.
ARG UBUNTU_APT_SNAPSHOT=20261015T000000Z
# snapshot.ubuntu.com can be slow and sometimes returns 503s. Have APT retry
# individual downloads, and retry whole apt-get commands below, so a transient
# mirror failure does not fail a release build. Error-Mode "any" makes
# apt-get update exit nonzero when any index fails to download (by default some
# failures are only warnings), so those failures are retried too. This only
# changes how packages are fetched, not which versions are installed.
RUN printf 'Acquire::Retries "5";\nAcquire::http::Timeout "120";\nAcquire::https::Timeout "120";\nAPT::Update::Error-Mode "any";\n' \
  > /etc/apt/apt.conf.d/80-retries
# The minimal Ubuntu base has no CA bundle. Bootstrap it from Jammy's immutable
# release pocket, then replace ALL live sources with the dated snapshot. APT
# authenticates both the release archive and snapshot using Ubuntu's signing key.
RUN retry() { n=1; until "$@"; do [ "$n" -ge 5 ] && return 1; echo "Retrying in $((n * 30))s ($n/4): $*"; sleep $((n * 30)); n=$((n + 1)); done; } && \
  printf 'deb http://archive.ubuntu.com/ubuntu jammy main\n' > /etc/apt/sources.list && \
  retry apt-get update && \
  retry apt-get install -y --no-install-recommends ca-certificates=20211016 && \
  printf 'deb https://snapshot.ubuntu.com/ubuntu/%s jammy main restricted universe multiverse\n' "$UBUNTU_APT_SNAPSHOT" > /etc/apt/sources.list && \
  printf 'deb https://snapshot.ubuntu.com/ubuntu/%s jammy-updates main restricted universe multiverse\n' "$UBUNTU_APT_SNAPSHOT" >> /etc/apt/sources.list && \
  printf 'deb https://snapshot.ubuntu.com/ubuntu/%s jammy-security main restricted universe multiverse\n' "$UBUNTU_APT_SNAPSHOT" >> /etc/apt/sources.list && \
  printf 'deb https://snapshot.ubuntu.com/ubuntu/%s jammy-backports main restricted universe multiverse\n' "$UBUNTU_APT_SNAPSHOT" >> /etc/apt/sources.list && \
  rm -rf /var/lib/apt/lists/* && \
  retry apt-get update && \
  retry apt-get install -y --no-install-recommends --no-install-suggests \
  ca-certificates=20260601~22.04.1 \
  git=1:2.34.1-1ubuntu1.17 \
  build-essential=12.9ubuntu3 \
  libclang1=1:14.0-55~exp2 \
  openjdk-21-jdk=21.0.12.1+1-1~22.04.4 \
  curl=7.81.0-1ubuntu1.30 \
  sdkmanager=0.5.1-1 \
  unzip=6.0-26ubuntu3.2 \
  zip=3.0-12build2 && \
  rm -rf /var/lib/apt/lists/*

ENV ANDROID_HOME=/opt/android-sdk
ENV ANDROID_NDK_ROOT=$ANDROID_HOME/ndk/$ANDROID_NDK_VERSION
ENV PATH=$ANDROID_HOME/tools:$PATH
ENV PATH=$ANDROID_HOME/platform-tools:$PATH

ENV REPRODUCIBLE_BUILD_TEST=$REPRODUCIBLE_BUILD_TEST

RUN sdkmanager "platform-tools" "build-tools;$ANDROID_BUILD_TOOLS_VERSION"
RUN sdkmanager --install "ndk;$ANDROID_NDK_VERSION"

# Disables build scan plugin
ENV CI=true

COPY . /build

WORKDIR /build

RUN ./app/verifiable-build/android/common/accept-sdk-license

# Disable unnecessary download of Kotlin native compiler
RUN printf "\nkotlin.native.toolchain.enabled=false\n" >> app/gradle.properties

ENTRYPOINT ["/bin/bash", "-c"]

FROM base AS build

ARG REPRODUCIBLE_BUILD_VARIABLES

RUN echo "$REPRODUCIBLE_BUILD_VARIABLES" > /build/reproducible-build-variables.json

ENV REPRODUCIBLE_BUILD=/build/reproducible-build-variables.json
