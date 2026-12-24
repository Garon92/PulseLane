#!/usr/bin/env bash
# Source this file; settings affect only this shell, never the user's global profile.
if [ -n "${ZSH_VERSION:-}" ]; then
    PULSE_ENV_FILE="${(%):-%x}"
else
    PULSE_ENV_FILE="${BASH_SOURCE[0]}"
fi
PULSE_ROOT="$(cd "$(dirname "$PULSE_ENV_FILE")/.." && pwd -P)"
export ANDROID_HOME="$PULSE_ROOT/.tools/android-sdk"
export ANDROID_SDK_ROOT="$ANDROID_HOME"
export ANDROID_USER_HOME="$PULSE_ROOT/.local/android"
export ANDROID_AVD_HOME="$ANDROID_USER_HOME/avd"
export GRADLE_USER_HOME="$PULSE_ROOT/.local/gradle"
if [ -n "${PULSE_JAVA_HOME:-}" ]; then
    export JAVA_HOME="$PULSE_JAVA_HOME"
elif [ -x /usr/libexec/java_home ]; then
    export JAVA_HOME="$(/usr/libexec/java_home -v 21)"
fi
export PATH="${JAVA_HOME:+$JAVA_HOME/bin:}$ANDROID_HOME/platform-tools:$ANDROID_HOME/emulator:$ANDROID_HOME/cmdline-tools/latest/bin:$PATH"
