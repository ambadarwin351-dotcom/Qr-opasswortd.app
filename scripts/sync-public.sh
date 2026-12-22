#!/usr/bin/env bash
# Copie www/ (et l'APK s'il existe) dans public/ — c'est ce dossier que Vercel publie.
set -euo pipefail
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]:-$0}")/.." && pwd)"
mkdir -p "$ROOT/public"
find "$ROOT/public" -mindepth 1 -maxdepth 1 ! -name 'dentsu-qr.apk' -exec rm -rf {} +
cp -R "$ROOT/www/." "$ROOT/public/"
if [ -f "$ROOT/releases/dentsu-qr.apk" ]; then
  cp "$ROOT/releases/dentsu-qr.apk" "$ROOT/public/dentsu-qr.apk"
fi
echo "public/ synchronisé ($(du -sh "$ROOT/public" | cut -f1))"
