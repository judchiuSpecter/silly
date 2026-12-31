# Handoff: MEGA EXIF date backfill on jchiu-media

## What this is

The MEGA account `summer2tor@yahoo.ca` (source id `mega_ebac0fd2`, ~8,375
items) was uploaded directly to MEGA, not through Silly, so most photos have
no `photohub-dates.json` sidecar entry and filenames that don't match any
recognized camera/WhatsApp/Facebook pattern. Without a real date, the
timeline falls back to MEGA's node timestamp, which is the *upload* time —
so a lot of these photos cluster incorrectly on whatever day/batch they were
bulk-uploaded, not when they were actually taken.

Two fixes, both on `maomao/source-ux`:

1. **Free, always-on**: `MegaSource.list()` now recovers the date from the
   filename itself for several more patterns (bare `YYYYMMDD_HHMMSS` camera
   names, dotted WhatsApp timestamps, `FB_IMG_<epoch>`), on every sync, at no
   extra cost. This alone fixes a meaningful chunk of the backlog for free.
2. **Opt-in, expensive**: `MegaSource.backfillDatesFromExif()` — for
   whatever's left (renamed files, or names that never matched any pattern),
   downloads the original, reads real EXIF, and writes the result into
   `photohub-dates.json` on MEGA. This is a full download per remaining
   item, so it's never run automatically; it's a one-off catch-up, run by
   hand or by the watchdog script described below.

## Where it runs

jchiu-media's live checkout, `~/photohub` (the one with the desktop app
actually running — there's a second, unrelated checkout at
`~/Documents/silly`, don't use that one for this). SSH as root, then
`su - jchiu` for everything app-related (Tailscale ACLs block direct
`jchiu` login):

```
ssh root@jchiu-media.tail2037fb.ts.net
su - jchiu
```

## One-time setup (already done once, but here's what it takes)

```bash
cd ~/photohub
git fetch origin
git checkout main && git merge --ff-only origin/main   # pick up any pending fixes first
git merge origin/maomao/source-ux                        # or just checkout that branch
```

Watch for conflicts in `TimelineController.kt` / `LocalControlApi.kt` /
`MegaSource.kt` if there's ever temporary one-off code sitting uncommitted in
that tree again (there was, during the Dec 30-31 HEIC repair — see below).

## Running it by hand

1. Start the desktop app (if not already running):
   ```bash
   cd ~/photohub
   nohup ./gradlew :desktop:run --no-configuration-cache -Dorg.gradle.jvmargs="-Xmx1536m" > /tmp/desktop.log 2>&1 &
   disown
   ```
2. Wait for it to come up:
   ```bash
   curl -s http://127.0.0.1:17823/health
   ```
3. Confirm the MEGA source id (should be `mega_ebac0fd2`, but check if
   anything changed):
   ```bash
   curl -s http://127.0.0.1:17823/sources | python3 -m json.tool
   ```
4. Run a batch (bound it — the full backlog is thousands of items, each a
   full download, so don't call this unbounded on a flaky connection):
   ```bash
   curl -s -X POST http://127.0.0.1:17823/actions/backfill-mega-dates \
     -H "Content-Type: application/json" \
     -d '{"sourceId":"mega_ebac0fd2","limit":200}'
   ```
   Response: `{"ok":true,"scanned":200,"updated":N,"stillUnknown":N,"failed":N}`.
   - `scanned < limit` means it ran out of candidates — the backlog is done.
   - Re-run (same call) to keep working through the rest; `scanned` always
     counts from the current remaining backlog, since dated items are
     skipped before counting against a download.
5. Check live progress of a call in flight (there's no response until it
   finishes or the batch is exhausted):
   ```bash
   cat ~/.local/share/PhotoHub/mega-date-backfill-progress.txt
   # scanned=47 at=1767... (epoch ms)
   ```
6. After a batch, re-sync so the timeline picks up the newly written
   manifest entries — either wait for the next periodic refresh, or hit
   retry-source if there's a UI control for it, or just restart the app.

## Running it unattended (the watchdog)

A script at `/tmp/opencode/mega-date-backfill-watchdog.sh` (staged there as
of this handoff) does the above in a loop: starts the app, fires a bounded
batch, watches `mega-date-backfill-progress.txt` for stalls (network drops,
MEGA rate-limiting), restarts the app + batch if nothing has moved in 5
minutes, and keeps issuing new batches until a batch comes back with fewer
items scanned than its limit (i.e., nothing left to do) or a 20-hour time
cap is hit. Logs go to
`/tmp/opencode/mega-date-backfill-watchdog-status.txt`.

Launch it:
```bash
nohup /tmp/opencode/mega-date-backfill-watchdog.sh &
disown
```

Check on it any time:
```bash
tail -40 /tmp/opencode/mega-date-backfill-watchdog-status.txt
```

It does not touch git or delete itself — unlike the HEIC repair watchdog,
there's no temporary code to clean up here, since `backfillDatesFromExif`
and its endpoint are permanent, committed, opt-in tooling, not a one-off
patch.

## Caveats

- **Bandwidth/time**: every remaining undated item costs a full download.
  With ~8,375 items in the account and an unknown (but likely large, since
  this library predates Silly) fraction still undated after the free
  filename fix, this can realistically take hours, possibly longer if MEGA
  rate-limits the account (this machine has hit MEGA's `-3`/`-4` throttle
  responses before, during the Dec 2026 HEIC repair — see
  `Mega.kt`'s rate-limit backoff).
- **Don't run two things against the same MEGA session at once.** The repair
  watchdog and this one both drive the same cached `Mega` client instance;
  running both simultaneously (e.g. from the two different checkouts) risks
  contending over the same account's request budget and session state.
  Confirm nothing else MEGA-related is in flight before starting this.
- **Check for leftover temp code first.** `~/photohub`'s working tree has at
  times carried uncommitted, self-deleting patches for one-off repairs (see
  `repair-watchdog.sh`'s `cleanup_temp_code`). Run `git status --short`
  before merging anything in; if there's an unrelated one-off patch mid-run,
  wait for it to finish and clean up rather than merging over it.
