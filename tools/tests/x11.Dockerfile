FROM ubuntu:22.04
RUN apt-get update \
    && DEBIAN_FRONTEND=noninteractive apt-get install -y --no-install-recommends \
        at-spi2-core build-essential ca-certificates cmake dbus-x11 libatspi2.0-dev \
        libgtk-3-dev libjpeg-dev libpng-dev libx11-dev libxinerama-dev libxrandr-dev \
        libxres-dev libxss-dev libxtst-dev maven openbox openjdk-11-jdk-headless pkg-config python3 xauth xvfb \
    && rm -rf /var/lib/apt/lists/*
RUN useradd --create-home --uid 1000 desktop-test
USER desktop-test
