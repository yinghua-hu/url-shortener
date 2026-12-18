#!/bin/sh
# Runs the orchestration CLI. Build first with: ./mvnw -q package -DskipTests
cd "$(dirname "$0")" || exit 1
case "$(uname -s)" in MINGW*|MSYS*|CYGWIN*) sep=";" ;; *) sep=":" ;; esac
exec java -cp "target/classes${sep}target/lib/*" demo.sdlc.Main "$@"
