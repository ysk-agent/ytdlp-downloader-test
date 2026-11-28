#!/system/bin/sh
# libbunshim.so -- stdin-spooling shim for Bun on Android.
#
# yt-dlp's bun EJS provider invokes the runtime as
#   bun --bun run [options] -
# i.e. the solver script arrives on stdin. Bun 1.3.14's stdin entry
# mode fails on Android with "error loading current directory
# (CouldntReadCurrentDirectory)" from every working directory, while
# `bun run <file>` and `bun -e` work fine (verified on device via
# run-as, 2026-11-28). This shim therefore spools stdin to a temp
# file and runs that instead; any invocation whose last argument is
# not "-" is passed through untouched (e.g. --version probes).
#
# The real Bun binary is libbun.so in the same directory; the spool
# directory comes from BUN_SHIM_TMPDIR (set by dl.py to the app's
# files dir). YTDL_BUN_BIN overrides the Bun path (testing only).
BUN_BIN="${YTDL_BUN_BIN:-$(dirname "$0")/libbun.so}"
last=""
for a in "$@"; do last="$a"; done
if [ "$last" != "-" ]; then
  exec "$BUN_BIN" "$@"
fi
TMPF="${BUN_SHIM_TMPDIR:-.}/.ejs-stdin.$$.js"
cat > "$TMPF" || exit 1
# Drop the trailing "-" from the argument list (rotate n-1 times,
# then shift the "-" away).
n=$#
i=1
while [ $i -lt $n ]; do
  a=$1; shift; set -- "$@" "$a"; i=$((i + 1))
done
shift
"$BUN_BIN" "$@" "$TMPF"
rc=$?
rm -f "$TMPF"
exit $rc
