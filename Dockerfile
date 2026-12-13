FROM debian:bookworm-slim

RUN apt-get update && apt-get install -y --no-install-recommends \
    ca-certificates curl openjdk-17-jdk-headless unzip zip nodejs \
    && rm -rf /var/lib/apt/lists/*
WORKDIR /opt/sdk
RUN set -eu; \
    curl -fsSL --retry 3 https://dl.google.com/android/repository/platform-36_r02.zip -o platform.zip; \
    echo '37607369a28c5b640b3a7998868d45898ebcb777565a0e85f9acf36f29631d2e  platform.zip' | sha256sum -c -; \
    unzip -qj platform.zip android-36/android.jar; \
    curl -fsSL --retry 3 https://dl.google.com/android/repository/build-tools_r36_linux.zip -o tools.zip; \
    echo '5d9ac77fb6ff43d9da518a337b4fcf8f9097113df531d99ccefe80ef7ce8250b  tools.zip' | sha256sum -c -; \
    unzip -q tools.zip; \
    curl -fsSL --retry 3 https://dl.google.com/dl/android/maven2/androidx/webkit/webkit/1.12.1/webkit-1.12.1.aar -o webkit.aar; \
    echo '18a0a51ad129e0c8563f031d46c8a7e61169f56ae84e562a0d75686941262111  webkit.aar' | sha256sum -c -; \
    unzip -p webkit.aar classes.jar > webkit.jar; \
    unzip -p webkit.aar proguard.txt > webkit.pro; \
    rm platform.zip tools.zip webkit.aar
ENV PATH="/opt/sdk/android-16:${PATH}"
WORKDIR /project
