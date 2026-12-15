#!/usr/bin/env bash
set -euo pipefail

log=$(mktemp)
trap 'rm -f "$log"' EXIT

# Gradle can stick to the repository that supplied a module's metadata even
# when its artifact download fails. Switch repositories in a fresh invocation.
mirror=true
for delay in 0 10 30; do
    if (( delay )); then
        echo "::warning::Dependency resolution failed. Retrying in ${delay}s (Google mirror: $mirror)."
        sleep "$delay"
    fi
    if LUNA_MAVEN_MIRROR=$mirror ./gradlew --no-daemon --max-workers=1 --console=plain "$@" 2>&1 | tee "$log"; then
        exit 0
    else
        status=$?
    fi

    # Ignore incidental network messages in test output. Only retry a Gradle
    # dependency or plugin resolution failure, never a failing test or lint run.
    failure=$(sed -n '/^\* What went wrong:/,/^\* Try:/p' "$log")
    if ! grep -Eqi 'could not resolve plugin artifact|could not (GET|HEAD|download|get resource|resolve all files)' <<< "$failure"; then
        exit "$status"
    fi
    if ! grep -Eqi 'could not resolve plugin artifact|status code (408|429|5[0-9][0-9])|timed out|connection (reset|refused)|temporary failure in name resolution|unknown host' <<< "$failure"; then
        exit "$status"
    fi
    if [[ $mirror == true ]]; then mirror=false; else mirror=true; fi
done
exit "$status"
