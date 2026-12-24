#!/usr/bin/env bash
set -euo pipefail
source "$(dirname "$0")/env.sh"
cd "$PULSE_ROOT"
if [ "$(uname -s)" != Darwin ] || [ "$(uname -m)" != arm64 ]; then
    echo "This bootstrap currently targets Apple Silicon macOS." >&2
    exit 1
fi
if ! command -v lame >/dev/null 2>&1; then
    if ! command -v brew >/dev/null 2>&1; then
        echo 'Install LAME for MP3 fixtures (brew install lame), then rerun bootstrap.' >&2
        exit 1
    fi
    brew install lame
fi
mkdir -p .tools/downloads "$ANDROID_HOME/cmdline-tools" "$ANDROID_AVD_HOME" .local/logs
download_checked() {
    local url="$1" output="$2" checksum="$3"
    if [ ! -f "$output" ]; then
        curl --fail --location --retry 3 --silent --show-error "$url" -o "$output.part"
        mv "$output.part" "$output"
    fi
    printf '%s  %s\n' "$checksum" "$output" | shasum -a 256 -c -
}
if [ ! -x "$ANDROID_HOME/cmdline-tools/latest/bin/sdkmanager" ]; then
    download_checked 'https://dl.google.com/android/repository/commandlinetools-mac_arm64-15859902_latest.zip' \
        .tools/downloads/commandlinetools.zip '835b62a26162b229b441d1f6d4680383815a270809eb33522c0d480fa5002c4e'
    unzip -q .tools/downloads/commandlinetools.zip -d .tools/commandline-unpack
    mv .tools/commandline-unpack/cmdline-tools "$ANDROID_HOME/cmdline-tools/latest"
    rmdir .tools/commandline-unpack
fi
# Android SDK licenses are needed for the requested local development setup.
# Capture sdkmanager's status rather than yes's expected SIGPIPE.
set +o pipefail
yes | sdkmanager --sdk_root="$ANDROID_HOME" --licenses > .local/logs/sdk-licenses.log 2>&1
license_status=${PIPESTATUS[1]}
set -o pipefail
if [ "$license_status" -ne 0 ]; then cat .local/logs/sdk-licenses.log; exit "$license_status"; fi
sdkmanager --sdk_root="$ANDROID_HOME" \
    'platform-tools' 'platforms;android-36' 'build-tools;35.0.0' \
    'emulator' 'system-images;android-35;google_apis;arm64-v8a' \
    > .local/logs/sdk-install.log 2>&1 || { cat .local/logs/sdk-install.log; exit 1; }
printf 'sdk.dir=%s\n' "$ANDROID_HOME" > local.properties
if [ ! -f "$ANDROID_AVD_HOME/pulselane_api35.ini" ]; then
    printf 'no\n' | avdmanager create avd -n pulselane_api35 \
        -k 'system-images;android-35;google_apis;arm64-v8a' --device pixel_7 \
        > .local/logs/avd-create.log 2>&1 || { cat .local/logs/avd-create.log; exit 1; }
fi
python3 - "$ANDROID_AVD_HOME/pulselane_api35.avd/config.ini" <<'PY'
from pathlib import Path
import sys
p = Path(sys.argv[1])
lines = p.read_text().splitlines()
values = dict(line.split('=', 1) for line in lines if '=' in line)
values.update({'hw.ramSize': '2048', 'hw.cpu.ncore': '2', 'hw.audioInput': 'no',
               'hw.audioOutput': 'no', 'hw.lcd.width': '1080', 'hw.lcd.height': '2400',
               'hw.lcd.density': '420', 'showDeviceFrame': 'no'})
p.write_text('\n'.join(f'{k}={v}' for k, v in values.items()) + '\n')
PY
if [ ! -x .tools/gradle-8.13/bin/gradle ]; then
    download_checked 'https://services.gradle.org/distributions/gradle-8.13-bin.zip' \
        .tools/downloads/gradle-8.13-bin.zip '20f1b1176237254a6fc204d8434196fa11a4cfb387567519c61556e8710aed78'
    unzip -q .tools/downloads/gradle-8.13-bin.zip -d .tools
fi
if [ ! -f gradlew ]; then
    mkdir -p .tools/wrapper-bootstrap
    printf 'rootProject.name = "wrapper-bootstrap"\n' > .tools/wrapper-bootstrap/settings.gradle
    .tools/gradle-8.13/bin/gradle --no-daemon -p .tools/wrapper-bootstrap wrapper --gradle-version 8.13 \
        --distribution-type bin --gradle-distribution-sha256-sum \
        20f1b1176237254a6fc204d8434196fa11a4cfb387567519c61556e8710aed78
    cp .tools/wrapper-bootstrap/gradlew .tools/wrapper-bootstrap/gradlew.bat .
    mkdir -p gradle
    cp -R .tools/wrapper-bootstrap/gradle/wrapper gradle/
fi
echo 'Android SDK, quiet AVD, and Gradle wrapper are ready.'
