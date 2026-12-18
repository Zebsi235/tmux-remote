#!/usr/bin/env bash
# Fetch the offline speech models (Vosk, Apache 2.0) into app/src/main/assets/speech/<lang>,
# and the sherpa-onnx library (Apache 2.0) that runs a packed voice into app/libs.
# They are not kept in git (about 140 MB). tools/build.sh calls this when they are missing.
#
# TMUXREMOTE_VOICE=<piper voice>, e.g. en_US-ryan-medium, also packs that voice for spoken
# replies into assets/speech/voice-en (about 80 MB more). Without it the app speaks with the
# phone's own engine. Mind the voice's licence before you pass a build on: many Piper voices,
# ryan among them, are trained on data that is CC BY-NC-SA (not for commercial use).
set -euo pipefail
here=$(cd "$(dirname "$0")/.." && pwd)
cache=$here/.cache/speech
dest=$here/app/src/main/assets/speech
mkdir -p "$cache" "$dest"
fetch() { # <lang> <model name>
    [ -f "$dest/$1/MODEL_NAME" ] && [ "$(cat "$dest/$1/MODEL_NAME")" = "$2" ] && return 0
    [ -f "$cache/$2.zip" ] || curl -fsS -m 600 -o "$cache/$2.zip" "https://alphacephei.com/vosk/models/$2.zip"
    rm -rf "$dest/$1" "$cache/x"
    unzip -q "$cache/$2.zip" -d "$cache/x"
    mv "$cache/x/$2" "$dest/$1"
    rm -rf "$cache/x"
    echo "$2" > "$dest/$1/MODEL_NAME"
}
fetch de vosk-model-small-de-0.15
fetch en vosk-model-small-en-us-0.15

# sherpa-onnx for Android (all ABIs in one file; only arm64 goes into the APK).
aar=sherpa-onnx-1.13.8.aar
aar_sha=633c24321e06b1fe79feafa03ea16cbc0f8a286641e2da3559bac91bdb13bd96
mkdir -p "$here/app/libs"
if ! echo "$aar_sha  $here/app/libs/$aar" | sha256sum -c --status 2>/dev/null; then
    curl -fsSL -m 600 -o "$here/app/libs/$aar" "https://github.com/k2-fsa/sherpa-onnx/releases/download/v1.13.8/$aar"
    echo "$aar_sha  $here/app/libs/$aar" | sha256sum -c --status
fi

# Optional packed voice.
voice=${TMUXREMOTE_VOICE:-}
vdest=$dest/voice-en
if [ -z "$voice" ]; then
    rm -rf "$vdest"
elif [ ! -f "$vdest/MODEL_NAME" ] || [ "$(cat "$vdest/MODEL_NAME")" != "$voice" ]; then
    pack=vits-piper-$voice
    [ -f "$cache/$pack.tar.bz2" ] || curl -fsSL -m 900 -o "$cache/$pack.tar.bz2" "https://github.com/k2-fsa/sherpa-onnx/releases/download/tts-models/$pack.tar.bz2"
    rm -rf "$vdest" "$cache/x"
    mkdir -p "$cache/x"
    tar xjf "$cache/$pack.tar.bz2" -C "$cache/x"
    mv "$cache/x/$pack" "$vdest"
    rm -rf "$cache/x"
    echo "$voice" > "$vdest/MODEL_NAME"
fi
