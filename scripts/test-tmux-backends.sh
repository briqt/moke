#!/usr/bin/env bash
# Use independent test workers and force both configurations to execute.
set -euo pipefail
cd "$(dirname "$0")/.."

./gradlew --offline --no-daemon -Pmoke.tmuxHub=false testDebugUnitTest --rerun assembleDebug
./gradlew --offline --no-daemon -Pmoke.tmuxHub=true :app:testDebugUnitTest --rerun \
    --tests '*Tmux*' --tests '*AppLaunchSmokeTest'
