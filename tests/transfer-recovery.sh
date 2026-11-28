#!/usr/bin/env bash
# Recovery tests for watch-transfer, in a scratch folder on the watch (never Movies).
#  1) a placeholder left by THIS run after a lost reply is reclaimed and the file transferred
#  2) a placeholder of another run (different marker) and a 0-byte foreign file are left alone
#  3) --rename retry: an identical earlier "(2)" copy is reindexed, not copied a third time
set -uo pipefail
T=${1:?local test dir}
A=$HOME/.local/bin/adb
S=${WATCH_SERIAL:-192.168.1.193:32769}
D=/sdcard/Download/wt-recovery
W=$(cd "$(dirname "$0")/.." && pwd)/tools/watch-transfer
on() { "$A" -s "$S" shell "$1" </dev/null | tr -d '\r'; }
pass=0 fail=0
check() { if eval "$2"; then echo "PASS $1"; pass=$((pass+1)); else echo "FAIL $1"; fail=$((fail+1)); fi; }

on "rm -rf $D; mkdir -p $D"
f="$T/plain test.mp4"

# 1) same run id => our placeholder: simulate with a fixed RUNID shared by "previous" attempt
rid="test-run-1"
on "printf '%s\n' 'watch-transfer reservation $rid' > '$D/plain test.mp4'"
out=$(RUNID_OVERRIDE=$rid WATCH_DEST=$D "$W" "$f" 2>&1)
check "own placeholder reclaimed and file transferred" '[ "$(on "stat -c %s \"$D/plain test.mp4\"")" = "$(stat -c %s "$f")" ]'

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
check "(2) starts unindexed" '! on "content query --uri content://media/external/video/media --projection is_pending --where \"_data LIKE '"'"'%/wt-recovery/plain test (2).mp4'"'"'\"" | grep -q is_pending=0'
out2=$(WATCH_DEST=$D "$W" --rename "$f" 2>&1)
check "rename retry reindexes (2), no (3)" '[ "$(on "ls \"$D\" | grep -c \"(3)\"")" = 0 ] && echo "$out2" | grep -q "plain test (2).mp4，确认媒体库收录"'
check "(2) indexed again" 'on "content query --uri content://media/external/video/media --projection is_pending --where \"_data LIKE '"'"'%/wt-recovery/plain test (2).mp4'"'"'\"" | grep -q is_pending=0'
check "original different file untouched" '[ "$(on "cat \"$D/plain test.mp4\"")" = different ]'
check "no staging dirs left" '[ "$(on "ls -a $D | grep -c watch-transfer")" = 0 ]'

# 4) a directory that only matches this run's name pattern but was not created by it survives
rid="test-run-4"
on "mkdir -p '$D/.watch-transfer.$rid.backup' && echo keep > '$D/.watch-transfer.$rid.backup/video.mp4'"
cp "$f" "$T/r4.mp4"; out=$(RUNID_OVERRIDE=$rid WATCH_DEST=$D "$W" "$T/r4.mp4" 2>&1); rm -f "$T/r4.mp4"
check "foreign same-pattern directory survives" '[ "$(on "cat \"$D/.watch-transfer.$rid.backup/video.mp4\"")" = keep ]'
check "own staging dir removed" '[ "$(on "ls -a $D | grep -c \"watch-transfer.$rid\"")" = 1 ]'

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

on "rm -rf $D; content delete --uri content://media/external/file --where \"_data LIKE '%/Download/wt-recovery%'\"" >/dev/null
echo "pass=$pass fail=$fail"
[ "$fail" -eq 0 ]
