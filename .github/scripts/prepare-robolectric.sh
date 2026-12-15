#!/usr/bin/env bash
# Robolectric otherwise resolves Android runtimes from Maven inside each test JVM.
set -euo pipefail

root=${1:?Pass the path to the Robolectric cache}
manifest=$(dirname "$0")/robolectric.sha256
mkdir -p "$root/maven" "$root/sdk"

fetch() {
    local path=$1 digest=$2 file="$root/maven/$1" base delay=0
    if [[ -f "$file" ]] && sha256sum --check --status <<< "$digest  $file"; then
        return
    fi
    mkdir -p "$(dirname "$file")"
    # Keep partial downloads out of the local repository. A mirror returning an
    # error page with HTTP 200 must never supply bytecode to a test JVM.
    for base in https://maven-central.storage-download.googleapis.com/maven2 \
                https://repo.maven.apache.org/maven2 \
                https://maven-central.storage-download.googleapis.com/maven2; do
        if (( delay )); then sleep "$delay"; fi
        echo "Fetching $base/$path"
        if curl --fail --silent --show-error --location --proto '=https' \
                --connect-timeout 15 --max-time 180 --output "$file.part" "$base/$path" &&
            sha256sum --check --status <<< "$digest  $file.part"; then
            mv -f "$file.part" "$file"
            return
        fi
        echo "Download or checksum failed for $path" >&2
        delay=$((delay * 3 + 5))
    done
    return 1
}

while read -r digest path; do
    fetch "$path" "$digest"
    # The local Robolectric resolver expects flat names. Gradle uses the
    # standard Maven directory structure for nativeruntime-dist-compat.
    if [[ $path == org/robolectric/android-all-instrumented/*/*.jar ]]; then
        ln -sfn "../maven/$path" "$root/sdk/${path##*/}"
    fi
done < "$manifest"
echo "Robolectric runtimes verified."
