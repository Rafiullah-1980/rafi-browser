#!/bin/sh
# usage: sh bump.sh 1.2
[ -n "$1" ] || { echo "usage: sh bump.sh 1.2"; exit 1; }
c=$(sed -n 's/^VERSION_CODE=//p' version.properties)
printf 'VERSION_CODE=%s\nVERSION_NAME=%s\n' $((c+1)) "$1" > version.properties
cat version.properties
