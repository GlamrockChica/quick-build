#!/bin/bash
# builds quick-build-1.3.2.jar from src for Minecraft 26.4 (26.x needs no remapping)
cd "$(dirname "$0")"; A=~/.var/app/com.modrinth.ModrinthApp/data/ModrinthApp; M=$A/meta
CP="$M/versions/26.4-0.20.1/26.4-0.20.1.jar:$(find $M/libraries lib -name '*.jar' | tr '\n' ':')$(ls "$A/profiles/Fabric 26.4/mods/"modmenu-*.jar | head -1)"
rm -rf classes; mkdir classes
~/jdk25/bin/javac --release 25 -proc:none -nowarn -cp "$CP" -d classes src/quickbuild/*.java src/quickbuild/mixin/*.java && cp -r res/* classes/ && ~/jdk25/bin/jar cf quick-build-1.3.2.jar -C classes . && ls -la quick-build-1.3.2.jar
