#!/usr/bin/env bash
# Theseus standalone executable builder — bb "app archive".
#
# Freezes a release tag into one self-contained executable:
#   1. git archive <tag> -> clean staging (no working-tree contamination)
#   2. stage a build-only entry shim (bb_agent/launcher.clj): --version/--help
#      answered locally, everything else -> bb-agent.cli, untouched by the tag
#   3. zip with src/* PROMOTED TO THE ARCHIVE ROOT (the zip root IS the
#      classpath), resource dirs alongside, META-INF/MANIFEST.MF last —
#      without the manifest bb silently falls back to REPL-on-EOF
#   4. append the zip after the bb binary; chmod +x
#   5. codesign --force --sign - (ad-hoc): exec works either way, but a
#      stale signature fails Gatekeeper on quarantined downloads. NOTE:
#      codesign --verify strict validation fails on the trailing archive
#      bytes (Mach-O conformance limit) — the receipt documents this.
#   6. smoke under env -i + a throwaway THESEUS_HOME (NOT HOME: bb's
#      user.home ignores the env var on macOS and would read real state),
#      with no bb on PATH; assert the APP answered, not bb's banner
#   7. shasum -a 256
#
# Usage: script/build-binary.sh [tag] [out-dir]
# Env:   BB_BIN  bb binary to embed (default: $(command -v bb))
# Pods:  go-sqlite3 (local ../.pods path, checkout-relative), buddy and
#        fswatcher (registry, auto-download on first use) resolve at
#        pod-load time exactly as under plain bb — see BUILD-RECEIPT.
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
TAG="${1:-}"
[ -n "$TAG" ] || TAG="$(sed -n 's/^.*def v "\(.*\)".*$/\1/p' "$ROOT/src/bb_agent/version.clj")"
case "$TAG" in v*) ;; *) TAG="v$TAG" ;; esac
OUT="${2:-$HOME/Theseus/build}"
BB_BIN="${BB_BIN:-$(command -v bb)}"
PLATFORM="macos-$(uname -m)"
EXE="$OUT/theseus-$TAG-$PLATFORM"

[ -x "$BB_BIN" ] || { echo "FATAL: BB_BIN not executable: $BB_BIN" >&2; exit 1; }
command -v zip >/dev/null || { echo "FATAL: zip required" >&2; exit 1; }

STAGE="$(mktemp -d)"
trap 'rm -rf "$STAGE"' EXIT
git -C "$ROOT" archive "$TAG" | tar -x -C "$STAGE"
VERSION="$(sed -n 's/^.*def v "\(.*\)".*$/\1/p' "$STAGE/src/bb_agent/version.clj")"
[ -n "$VERSION" ] || { echo "FATAL: version.clj unreadable in $TAG" >&2; exit 1; }

cat > "$STAGE/src/bb_agent/launcher.clj" <<'LAUNCHER'
(ns bb-agent.launcher
  "Build-staged entry shim for the standalone executable.
  Packaging code only — deliberately NOT in the repo: the release tag stays
  frozen. Handles --version/--help locally, delegates everything else to
  bb-agent.cli exactly like: bb -m bb-agent.cli <args>."
  (:require [babashka.fs :as fs]
            [babashka.pods :as pods]
            [bb-agent.version :as version]))

(defn- load-runtime-pods!
  []
  (let [candidates (keep identity
                         [(when-let [dir (System/getenv "BABASHKA_PODS_DIR")]
                            (fs/path dir "pod-babashka-go-sqlite3"))
                          (fs/path (System/getProperty "user.home") ".local" "bin" "pod-babashka-go-sqlite3")
                          (fs/which "pod-babashka-go-sqlite3")])]
    (when-let [pod (first (filter fs/executable? candidates))]
      (pods/load-pod (str pod)))))

(defn -main [& args]
  (load-runtime-pods!)
  (case (first args)
    "--version" (println (str "theseus " version/v))
    "--help" (do (println "theseus — standalone executable (bb app archive)")
                 (println "Usage: theseus <command> [args...]")
                 (println "Commands: web, or any bb-agent CLI command")
                 (println (str "Version: " version/v)))
    "web" (do
            (require '[bb-agent.web :as web])
            (apply (resolve 'bb-agent.web/-main) (rest args)))
    (do
      (require '[bb-agent.cli :as cli])
      (apply (resolve 'bb-agent.cli/-main) args))))
LAUNCHER

mkdir -p "$STAGE/META-INF"
printf 'Manifest-Version: 1.0\nMain-Class: bb-agent.launcher\n' \
  > "$STAGE/META-INF/MANIFEST.MF"

mkdir -p "$OUT"
# Social implementations deliberately remain outside the executable.
# Ship a version-matched installable sidecar snapshot beside each build.
SOCIAL_MODULE="$OUT/theseus-$TAG-social-video"
if [ -d "$STAGE/modules/social-video" ]; then
  rm -rf "$SOCIAL_MODULE"
  cp -R "$STAGE/modules/social-video" "$SOCIAL_MODULE"
fi
APP="$OUT/theseus-$TAG-app.zip"
rm -f "$APP"
( cd "$STAGE/src" && zip -qr "$APP" . )   # classpath root: the namespaces
( cd "$STAGE" && zip -qr "$APP" web skills configs ops script scripts bench \
    bb.edn config.example.edn AGENTS.md CHANGELOG.md README.md META-INF )
# Embed compiled grammers Telegram userbot sidecar into the app archive (ADR 0139)
# so `theseus` remains ONE standalone binary (~2.6 MB raw / ~1.2 MB compressed).
USERBOT_BIN="$ROOT/ops/tg-userbot/target/release/theseus-tg-userbot"
if [ -x "$USERBOT_BIN" ]; then
  mkdir -p "$STAGE/bin"
  cp "$USERBOT_BIN" "$STAGE/bin/theseus-tg-userbot"
  ( cd "$STAGE" && zip -qr "$APP" bin/theseus-tg-userbot )
fi
# bb-excel is a source dependency: app archives do not resolve bb.edn Maven
# coordinates at runtime, so unpack its source into the archive classpath.
BB_EXCEL_JAR="$(bb print-deps --format classpath | tr ':' '\n' | grep 'bb-excel-.*\.jar$' | head -1)"
[ -n "$BB_EXCEL_JAR" ] || { echo "FATAL: bb-excel dependency not resolved" >&2; exit 1; }
( cd "$STAGE" && unzip -qo "$BB_EXCEL_JAR" -d app-deps && rm -rf app-deps/META-INF && cd app-deps && zip -qr "$APP" . )
# The local sqlite pod is a native sidecar; ship it beside the archive and
# point BABASHKA_PODS_DIR at that directory at runtime.
POD_BIN="${BABASHKA_PODS_DIR:-$ROOT/../.pods}/pod-babashka-go-sqlite3"
[ -x "$POD_BIN" ] || { echo "FATAL: sqlite pod missing: $POD_BIN" >&2; exit 1; }
cp "$POD_BIN" "$OUT/pod-babashka-go-sqlite3"
chmod +x "$OUT/pod-babashka-go-sqlite3"
unzip -l "$APP" > "$APP.list"
if ! grep "META-INF/MANIFEST.MF" "$APP.list" >/dev/null; then
  echo "FATAL: manifest missing from archive" >&2
  exit 1
fi
rm -f "$APP.list"

cp "$BB_BIN" "$EXE"
chmod u+w "$EXE"
cat "$APP" >> "$EXE"
chmod +x "$EXE"
# Re-sign ad-hoc. A bb app archive keeps its zip at EOF, so the appended
# bytes lie outside __LINKEDIT: codesign writes the ad-hoc signature but exits
# 1 on its own strict validation. Accept ONLY that exact known failure; any
# other codesign error is fatal. The smoke test below is the launch gate.
if command -v codesign >/dev/null; then
  SIGN_OUT="$(codesign --force --sign - "$EXE" 2>&1)" || {
    case "$SIGN_OUT" in
      *"main executable failed strict validation"*) : ;;
      *) echo "FATAL: codesign failed: $SIGN_OUT" >&2; exit 1 ;;
    esac
  }
  SIGN_INFO="$(codesign -dvv "$EXE" 2>&1 || true)"
  case "$SIGN_INFO" in
    *adhoc*) : ;;
    *) echo "FATAL: ad-hoc signature missing after codesign" >&2; exit 1 ;;
  esac
fi

# Smoke: empty env, throwaway THESEUS_HOME, no bb on PATH; assert the APP answered.
T="$(mktemp -d)"
PODS="$(mktemp -d)"
cp "$OUT/pod-babashka-go-sqlite3" "$PODS/pod-babashka-go-sqlite3"
V="$(env -i THESEUS_HOME="$T" THESEUS_SOCIAL_VIDEO_DIR="$SOCIAL_MODULE" BABASHKA_PODS_DIR="$PODS" PATH=/usr/bin:/bin "$EXE" --version)"
[ "$V" = "theseus $VERSION" ] || { echo "FATAL: smoke failed: got '$V'" >&2; exit 1; }
env -i THESEUS_HOME="$T" THESEUS_SOCIAL_VIDEO_DIR="$SOCIAL_MODULE" BABASHKA_PODS_DIR="$PODS" PATH=/usr/bin:/bin "$EXE" --help >/dev/null
env -i THESEUS_HOME="$T" THESEUS_SOCIAL_VIDEO_DIR="$SOCIAL_MODULE" BABASHKA_PODS_DIR="$PODS" PATH=/usr/bin:/bin "$EXE" session list >/dev/null
rm -rf "$T" "$PODS"

shasum -a 256 "$EXE" | tee "$EXE.sha256"
echo "OK: $EXE ($(file -b "$EXE" | cut -c1-50), $(du -h "$EXE" | cut -f1))"
