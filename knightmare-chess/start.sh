#!/bin/sh
cd "$(dirname "$0")" || exit 1
mkdir -p build
javac -encoding UTF-8 -d build Engine.java KnightmareServer.java || { echo "Could not compile. You need a Java JDK, version 11 or newer: https://adoptium.net"; exit 1; }
exec java -cp build KnightmareServer "$@"
