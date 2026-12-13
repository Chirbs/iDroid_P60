#!/bin/sh
# SPDX-License-Identifier: GPL-3.0-or-later

# Makes the signing key of a copy of the app (scripts/build-apk.sh, IDROID_FORK), and keeps it:
# a copy's updates install only over a copy signed with the same key, so this is the one file
# to keep (with its passwords) for every build after it.
#
#   scripts/fork-key.sh                    # make build/fork.keystore, and print the secrets
#   scripts/fork-key.sh --keystore FILE    # somewhere else
#   scripts/fork-key.sh --show             # print the secrets of the key there is
#
# Needs `keytool` (the JDK's, or an Android SDK's) and `base64`. The key's passwords are kept in
# build/fork.key.txt, which is build output (git ignores build/), and are printed once to be put
# in the repository's secrets:
#
#   FORK_KEYSTORE      the base64 of the keystore file (what the printout is)
#   FORK_KEYSTORE_PASS the store password
#   FORK_KEY_PASS      the key's password (the same, here)
#   FORK_KEY_ALIAS     fork
#
# GitHub Actions has them as secrets; a build on this machine reads the same four from its
# environment (scripts/build-apk.sh), so a build made here and one made by a run install over
# each other.
set -e
cd "$(dirname "$0")/.."
KS=build/fork.keystore
PASSFILE=build/fork.key.txt
ALIAS=fork
case "$1" in
  --keystore) KS=$2 ;;
  --show) ;;
  "") ;;
  *) echo "usage: scripts/fork-key.sh [--keystore FILE | --show]" >&2; exit 1 ;;
esac
if [ "$1" = --show ]; then
  [ -f "$PASSFILE" ] || { echo "no $PASSFILE: make the key first" >&2; exit 1; }
  KS="$(sed -n 's/^keystore=//p' "$PASSFILE")"
fi
command -v keytool >/dev/null 2>&1 || {
  echo "no keytool: a JDK has it (Debian: apt install openjdk-17-jdk-headless); an Android SDK's" >&2
  echo "build-tools do not. The key is made once, so any machine with one will do." >&2
  exit 1
}
KEYTOOL=keytool
if [ "$1" != --show ]; then
  mkdir -p build
  if [ -f "$KS" ]; then
    echo "$KS is there already: it is the key every build of the copy must use, so it is not replaced." >&2
    echo "(rm $KS to make another one; a copy installed with the old one then installs over nothing.)" >&2
    exit 1
  fi
  # One password, both roles: it is copied into the secrets by hand, and a second one is a
  # second thing to get wrong. Random, so that the keystore's bytes are nobody's guess.
  PASS="$(head -c 18 /dev/urandom | base64 | tr -d '\n=+/' | cut -c1-24)"
  "$KEYTOOL" -genkeypair -keystore "$KS" -storepass "$PASS" -keypass "$PASS" -alias "$ALIAS" \
    -keyalg RSA -keysize 2048 -validity 10000 -dname "CN=iDroid fork" >/dev/null 2>&1
  { echo "keystore=$KS"; echo "alias=$ALIAS"; echo "pass=$PASS"; } > "$PASSFILE"
  echo "made $KS (its passwords in $PASSFILE: keep both)"
fi
PASS="$(sed -n 's/^pass=//p' "$PASSFILE")"
ALIAS="$(sed -n 's/^alias=//p' "$PASSFILE")"
echo
echo "The repository's secrets (Settings -> Secrets and variables -> Actions):"
echo "  FORK_KEYSTORE=$(base64 < "$KS" | tr -d '\n')"
echo "  FORK_KEYSTORE_PASS=$PASS"
echo "  FORK_KEY_PASS=$PASS"
echo "  FORK_KEY_ALIAS=$ALIAS"
echo
echo "A build on this machine (scripts/build-apk.sh, IDROID_FORK=1) uses it as it is:"
echo "  IDROID_KEYSTORE=$KS IDROID_KEYSTORE_PASS=$PASS IDROID_KEY_ALIAS=$ALIAS"
