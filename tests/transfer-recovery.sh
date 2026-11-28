#!/usr/bin/env bash
# Recovery tests for watch-transfer, in a scratch folder on the watch (never Movies).
#  1) a placeholder left by THIS run after a lost reply is reclaimed and the file transferred
#  2) a placeholder of another run (different marker) and a 0-byte foreign file are left alone
#  3) --rename retry: an identical earlier "(2)" copy is reindexed, not copied a third time
#  4) cleanup deletes only directories whose .owner proves they are this run's; dry-run is read-only
#  5-9) special file names, empty targets, --rename across gaps, backslashes
set -uo pipefail
# Local files: a private temporary directory created here and removed at the end; no other local
# file is ever written or deleted. The test video is generated in it.
T=$(mktemp -d "${TMPDIR:-/tmp}/watch-transfer-test.XXXXXXXX") || exit 1
trap 'rm -rf -- "$T"' EXIT
ffmpeg -nostdin -loglevel error -f lavfi -i testsrc=size=320x240:rate=30 -f lavfi -i sine=f=440 \
  -t 4 -c:v libx264 -pix_fmt yuv420p -c:a aac -shortest "$T/plain test.mp4" || exit 1
A=$HOME/.local/bin/adb
S=${WATCH_SERIAL:-192.168.1.193:32769}
W=$(cd "$(dirname "$0")/.." && pwd)/tools/watch-transfer
on() { "$A" -s "$S" shell "$1" </dev/null | tr -d '\r'; }
pass=0 fail=0
check() { if eval "$2"; then echo "PASS $1"; pass=$((pass+1)); else echo "FAIL $1"; fail=$((fail+1)); fi; }

# A fresh test folder on the watch, created exclusively: mkdir fails if the name exists, so an
# existing folder is never used, emptied or removed. 128 random bits make a collision unrealistic;
# on one, another name is tried. Only a folder this run created is ever deleted.
# The folder gets an owner file with a random token right after mkdir. If the reply is lost, the
# folder is looked up again and adopted only when its token is ours; otherwise its exact path is
# reported for manual cleanup instead of silently trying another name.
D=""
for i in 1 2 3 4 5; do
  token=$(od -An -N16 -tx1 /dev/urandom | tr -d ' \n')
  cand=/sdcard/Download/wt-recovery-$token
  res=$(on "if mkdir '$cand' 2>/dev/null; then echo '$token' > '$cand/.test-owner' && echo MADE || echo NOMARK; else echo USED; fi")
  if [ -z "$res" ]; then
    [ "$(on "cat '$cand/.test-owner' 2>/dev/null")" = "$token" ] && res=MADE
  fi
  case $res in
    MADE) D=$cand; on "rm -f '$D/.test-owner'"; break ;;
    USED) continue ;;
    NOMARK) echo "created $cand but could not write its owner file; it is empty and can be deleted"; exit 1 ;;
    *) echo "connection lost while creating $cand; if it exists on the watch it can be deleted"; exit 1 ;;
  esac
done
[ -n "$D" ] || { echo "cannot create a fresh test folder on the watch"; exit 1; }
f="$T/plain test.mp4"

# Function-level helper: load watch-transfer without running main, as one run with a known marker
# (the tool itself only ever uses a fresh 128-bit random run id).
fn() { # marker, then commands using the tool's functions
  local marker=$1; shift
  ( set +u; source "$W"; RUNID=$marker; PLACEHOLDER="watch-transfer reservation $marker"
    SERIAL=$S; DEST=$D; ONLINE=1; DRY=0; eval "$*" )
}

# 1) a placeholder this run left after a lost reply is recognised and reclaimed, then the name is free
on "printf '%s\n' 'watch-transfer reservation run-1' > '$D/plain test.mp4'"
r=$(fn run-1 'name_taken "$DEST/plain test.mp4"')
check "own placeholder reclaimed, name free again" '[ "$r" = no ] && [ "$(on "ls \"$D\" | grep -c \"^plain test.mp4$\"")" = 0 ]'
out=$(WATCH_DEST=$D "$W" "$f" 2>&1)
check "file transferred after reclaim" '[ "$(on "stat -c %s \"$D/plain test.mp4\"")" = "$(stat -c %s "$f")" ]'

# 2) foreign placeholder text and an empty foreign file are not touched
on "rm -f '$D/plain test.mp4'; printf '%s\n' 'watch-transfer reservation someone-else' > '$D/plain test.mp4'; : > '$D/empty.mp4'"
out=$(WATCH_DEST=$D "$W" "$f" 2>&1)
check "foreign placeholder untouched" '[ "$(on "cat \"$D/plain test.mp4\"")" = "watch-transfer reservation someone-else" ]'
cp "$f" "$T/empty.mp4"
out=$(WATCH_DEST=$D "$W" "$T/empty.mp4" 2>&1); rm -f "$T/empty.mp4"
check "empty foreign file untouched" '[ "$(on "stat -c %s \"$D/empty.mp4\"")" = 0 ]'

# 3) --rename retry
on "rm -f '$D/plain test.mp4'; echo different > '$D/plain test.mp4'"
# state after "published as (2), then disconnected before indexing": the file is in place but
# not indexed. A MediaStore delete would also delete the file, so it is recreated the same way
# the bug arises: written under a hidden name, then renamed (MediaStore leaves it pending).
"$A" -s "$S" push "$f" "$D/.seed.part" </dev/null >/dev/null
on "mv '$D/.seed.part' '$D/plain test (2).mp4'"
check "(2) starts unindexed" '! on "content query --uri content://media/external/video/media --projection is_pending --where \"_data LIKE '"'"'%${D#/sdcard}/plain test (2).mp4'"'"'\"" | grep -q is_pending=0'
out2=$(WATCH_DEST=$D "$W" --rename "$f" 2>&1)
check "rename retry reindexes (2), no (3)" '[ "$(on "ls \"$D\" | grep -c \"(3)\"")" = 0 ] && echo "$out2" | grep -q "plain test (2).mp4，确认媒体库收录"'
check "(2) indexed again" 'on "content query --uri content://media/external/video/media --projection is_pending --where \"_data LIKE '"'"'%${D#/sdcard}/plain test (2).mp4'"'"'\"" | grep -q is_pending=0'
check "original different file untouched" '[ "$(on "cat \"$D/plain test.mp4\"")" = different ]'
check "no staging dirs left" '[ "$(on "ls -a $D | grep -c watch-transfer")" = 0 ]'

# 4) cleanup removes only directories proven to be this run's: a directory whose .owner carries a
#    different marker, and one without .owner, both survive even if listed for cleanup
on "mkdir -p '$D/.watch-transfer.x.other' '$D/.watch-transfer.x.nomark' '$D/.watch-transfer.x.mine' && echo keep > '$D/.watch-transfer.x.other/video.mp4' && printf '%s\n' 'watch-transfer reservation someone-else' > '$D/.watch-transfer.x.other/.owner' && echo keep > '$D/.watch-transfer.x.nomark/video.mp4' && printf '%s\n' 'watch-transfer reservation run-4' > '$D/.watch-transfer.x.mine/.owner'"
fn run-4 'STAGES_TRIED=("$DEST/.watch-transfer.x.other" "$DEST/.watch-transfer.x.nomark" "$DEST/.watch-transfer.x.mine"); cleanup_run_leftovers'
check "foreign-marker directory survives" '[ "$(on "cat \"$D/.watch-transfer.x.other/video.mp4\"")" = keep ]'
check "unmarked directory survives" '[ "$(on "cat \"$D/.watch-transfer.x.nomark/video.mp4\"")" = keep ]'
check "own marked directory removed" '[ "$(on "ls -a $D | grep -c \"watch-transfer.x.mine\"")" = 0 ]'
on "rm -rf '$D/.watch-transfer.x.other' '$D/.watch-transfer.x.nomark'"

# 4b) a real run leaves no staging directory behind
cp "$f" "$T/r4.mp4"; out=$(WATCH_DEST=$D "$W" "$T/r4.mp4" 2>&1); rm -f "$T/r4.mp4"
check "real run leaves no staging dir" '[ "$(on "ls -a $D | grep -c watch-transfer")" = 0 ]'

# 4d) a real run leaves no media-index row for its (deleted) staging directory
check "no index row for staging dirs" '! on "content query --uri content://media/external/file --projection _data --where \"_data LIKE '"'"'%${D#/sdcard}/.watch-transfer.%'"'"'\"" | grep -q "watch-transfer\.[0-9]"'

# 4e) exit cleanup reclaims a placeholder of this run left at a destination name (lost reply),
#     leaves a foreign file at another recorded name untouched, and lists nothing when all is clear
on "printf '%s\n' 'watch-transfer reservation run-4e' > '$D/lost-reply.mp4'; echo foreign > '$D/foreign.mp4'"
out=$(fn run-4e 'RESERVED_TRIED=("$DEST/lost-reply.mp4" "$DEST/foreign.mp4"); cleanup_run_leftovers' 2>&1)
check "exit cleanup reclaims own placeholder" '[ "$(on "ls \"$D\" | grep -c \"^lost-reply.mp4$\"")" = 0 ]'
check "exit cleanup leaves foreign file" '[ "$(on "cat \"$D/foreign.mp4\"")" = foreign ] && [ -z "$out" ]'
on "rm -f '$D/foreign.mp4'"

# 4f) a reservation whose reply was lost: an empty or partial marker file there is listed, never
#     deleted; an unrelated file there is neither listed nor touched
on "printf '' > '$D/half.mp4'; printf 'watch-transfer res' > '$D/half2.mp4'; echo other > '$D/other.mp4'"
out=$(fn run-4f 'RESERVED_UNCERTAIN=("$DEST/half.mp4" "$DEST/half2.mp4" "$DEST/other.mp4"); cleanup_run_leftovers' 2>&1)
check "uncertain partial placeholders listed" 'echo "$out" | grep -q "half.mp4" && echo "$out" | grep -q "half2.mp4" && ! echo "$out" | grep -q "other.mp4"'
check "uncertain placeholders never deleted" '[ "$(on "ls \"$D\" | grep -c -E \"^(half|half2|other)\\.mp4$\"")" = 3 ]'
on "rm -f '$D/half.mp4' '$D/half2.mp4' '$D/other.mp4'"

# 4c) --dry-run is read-only: even this run's own placeholder marker is left in place
on "printf '%s\n' 'watch-transfer reservation run-4c' > '$D/dry.mp4'"
fn run-4c 'DRY=1; name_taken "$DEST/dry.mp4"' >/dev/null
check "dry-run does not reclaim" '[ "$(on "cat \"$D/dry.mp4\"")" = "watch-transfer reservation run-4c" ]'
on "rm -f '$D/dry.mp4'"

# 5) file names with URI-special characters (# % space) are indexed
cp "$f" "$T/a#b %d.mp4"; out=$(WATCH_DEST=$D "$W" "$T/a#b %d.mp4" 2>&1); rm -f "$T/a#b %d.mp4"
check "name with # % space indexed" 'echo "$out" | grep -q "媒体库已收录"'

# 5b) characters the watch storage refuses (FAT rules) are replaced, and the file arrives
cp "$f" "$T/q?s*t.mp4"; out=$(WATCH_DEST=$D "$W" "$T/q?s*t.mp4" 2>&1); rm -f "$T/q?s*t.mp4"
check "name with ? * saved as q_s_t.mp4" 'echo "$out" | grep -q "保存为: q_s_t.mp4" && [ "$(on "stat -c %s \"$D/q_s_t.mp4\"")" = "$(stat -c %s "$f")" ]'

# 6) an empty file at the target name is reported, never removed
on "printf '' > '$D/hollow.mp4'"; cp "$f" "$T/hollow.mp4"
out=$(WATCH_DEST=$D "$W" "$T/hollow.mp4" 2>&1); rm -f "$T/hollow.mp4"
check "empty target reported and kept" 'echo "$out" | grep -q "0 字节的空文件" && [ "$(on "stat -c %s \"$D/hollow.mp4\"")" = 0 ]'

# 7) --rename finds an identical copy at a higher number across a gap
on "rm -f '$D/plain test (2).mp4'"
"$A" -s "$S" push "$f" "$D/.seed.part" </dev/null >/dev/null; on "mv '$D/.seed.part' '$D/plain test (3).mp4'"
out=$(WATCH_DEST=$D "$W" --rename "$f" 2>&1)
check "rename finds (3) across a gap" 'echo "$out" | grep -q "plain test (3).mp4，确认媒体库收录" && [ "$(on "ls \"$D\" | grep -c \"plain test (2)\"")" = 0 ]'

# 8) --rename retry when the original name has disappeared meanwhile: (3) is found, no new copy
on "rm -f '$D/plain test.mp4'"
out=$(WATCH_DEST=$D "$W" --rename "$f" 2>&1)
check "rename finds (3) with original name gone" 'echo "$out" | grep -q "plain test (3).mp4，确认媒体库收录" && [ "$(on "ls \"$D\" | grep -c \"^plain test.mp4$\"")" = 0 ]'

# 9) a local name containing a backslash verifies correctly (hash read from stdin)
cp "$f" "$T/back\\slash.mp4"; out=$(WATCH_DEST=$D "$W" "$T/back\\slash.mp4" 2>&1); rm -f "$T/back\\slash.mp4"
check "backslash name verified and saved as back_slash.mp4" 'echo "$out" | grep -q "完成：大小与 SHA-256 一致" && [ "$(on "stat -c %s \"$D/back_slash.mp4\"")" = "$(stat -c %s "$f")" ]'

# Remove the test folder, then the media-index rows it left behind (the index keeps rows of deleted
# folders). Deleting a row also deletes its file, so a row is removed only when its path no longer
# exists, and only inside this run's own test folder.
on "rm -rf $D" >/dev/null
real=/storage/emulated/0${D#/sdcard}
on "content query --uri content://media/external/file --projection _data --where \"_data LIKE '$real%'\"" |
  grep -o '_data=.*' | sed 's/^_data=//' | sort -r | while IFS= read -r p; do
    case "$p" in "$real"|"$real"/*) ;; *) continue ;; esac
    [ "$(on "if [ -e '$p' ]; then echo yes; else echo no; fi")" = no ] &&
      on "content delete --uri content://media/external/file --where \"_data='$p'\"" >/dev/null
  done
echo "pass=$pass fail=$fail"
[ "$fail" -eq 0 ]
