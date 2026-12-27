# Prompt Library

Ready-to-paste prompts for driving the rest of HumanCraft Studio's roadmap with
an AI coding agent (Claude or similar), one per phase, plus an autopilot
prompt that chains all of them. Written 2026-12-27 against the state recorded
in `BLOCKERS.md`, `KNOWN_ISSUES.md`, `P0_CERTIFICATION.md`, and this session's
Slice 6D notes.

## How to use these

- Paste a phase's prompt into a fresh agent session with this repo attached/open.
- Every prompt tells the agent to read the current status docs first and treat
  them as the source of truth — not to assume anything is done just because a
  file or script exists. Several "done" looking blockers in this repo turned
  out to be unverified work from earlier sessions; don't repeat that pattern.
- Every prompt tells the agent **never to mark a blocker resolved, or write
  PASSED in a status doc, without itself having run the thing and seen the
  result.** Config/code changes that haven't been executed are "implemented,
  not verified" — call them that explicitly.
- Run phases in order: a phase assumes the previous one's gate is certified.
  P1–P5 all assume P0 is certified first.
- Known environment limits to tell a fresh agent about up front (copy into
  its first message if it isn't using this file directly): a cloud sandbox
  shell mounted to this folder has no Docker, no Android SDK, and only JDK 11
  (backend needs 17) — Docker Desktop / Android Studio / Maven only exist on
  the real Windows machine, reachable only through computer-use, and that
  computer-use channel cannot type into Terminal/IDE windows (click-only). A
  human needs to run anything that requires typing a command (Gradle builds,
  `mvn spring-boot:run`, PowerShell scripts) and report the output back.

---

## P0 Slice 6D closeout (finish before anything else)

```
Continue certifying HumanCraft Studio's P0 foundation (Slice 6D) at
E:\Triakor_andmade_studio. Read BLOCKERS.md, KNOWN_ISSUES.md,
BUILD_STATUS.md, TEST_RESULTS.md, and P0_CERTIFICATION.md first — they are
the source of truth for what's actually been verified, not what's merely
present in the repo. Do not trust a script or config file's existence as
proof it works; only a run you watched counts as evidence.

Remaining blockers to close, in priority order:
1. BLK-001 (Android): apps/android/gradle.properties and
   app/build.gradle.kts already have a JVM-memory mitigation applied but
   UNVERIFIED (no Android SDK in this sandbox). Get `gradlew.bat clean test
   assembleDebug` actually run (ask a human to click it through in Android
   Studio if you have no way to type into it yourself) and record the real
   result.
2. BLK-002 (outage/duplicate delivery): worker-side RabbitMQ outage recovery
   was verified live on 2026-12-26 (see KNOWN_ISSUES.md). Still needed: API
   outage/callback recovery and concurrent duplicate-message handling, which
   both need backend/platform-api running. Start it (it has a Docker Compose
   service definition in infrastructure/docker/docker-compose.yml, or run
   via `mvn spring-boot:run` per README) and run the scenarios.
3. BLK-003 (backup/restore + audit integrity): scripts/backup-platform.ps1
   and scripts/restore-platform.ps1 already implement DB+object-storage
   backup with a SHA-256 manifest, and scripts/verify-audit-integrity.sql
   checks audit_logs immutability and tenant isolation. None of the three
   has been executed yet. Run all three against the live stack and record
   real PASS/FAIL.
4. BLK-005 (worker egress): infrastructure/docker/docker-compose.yml already
   puts image-worker on an `internal: true` network. Confirm this actually
   blocks egress, e.g. `docker exec humancraft-studio-image-worker-1 python
   -c "import urllib.request; urllib.request.urlopen('http://1.1.1.1',
   timeout=3)"` and expect it to fail.
5. BLK-004 (identity/token lifecycle) and BLK-006 (PostgreSQL 18 vs Flyway's
   tested ceiling) are external/informational — confirm they still need no
   code change, note current status, don't block on them.
6. Final full regression: backend Maven suite, worker tests, web build,
   Android build, and all live integration scenarios together, then update
   BLOCKERS.md, BUILD_STATUS.md, IMPLEMENTATION_STATUS.md, KNOWN_ISSUES.md,
   RELEASE_READINESS.md, TEST_RESULTS.md, and P0_CERTIFICATION.md to match
   reality. Only write "P0 CERTIFIED" if every one of the above is actually
   green.

Keep a task list, report real evidence (commands run and their output) for
every item you close, and flag anything you could not verify yourself.
```

---

## P1 — ImageCraft

```
P0 must be certified (see BLOCKERS.md / RELEASE_READINESS.md) before
starting this. If it is not, stop and say so instead of starting P1.

Build P1 ImageCraft for HumanCraft Studio at E:\Triakor_andmade_studio,
following the existing P0 code's conventions (multi-tenant isolation via
Postgres RLS + app.tenant_id, the outbox/RabbitMQ/worker pipeline, audit
logging via the `audit_logs` table and the `audit(...)` helper pattern in
AssetService.java/ProcessingService.java). Implement these sub-slices in
order, each with real automated tests you actually run (not just write):

1. Image upload, inspection and validation (reuse/extend the existing asset
   upload path; validate file type, size, and dimensions before accepting).
2. Image editing and transformation engine (crop, resize, rotate, format
   conversion) as new worker job types.
3. Natural and handcrafted visual styles (filter/style-transfer presets).
4. Image enhancement and quality correction (denoise, sharpen, color
   correction).
5. Background, object and layer editing.
6. Image metadata and privacy processing (strip/inspect EXIF and similar).
7. Provenance and authenticity inspection (building on the existing
   checksum/source-integrity pattern from the P0 worker).
8. Preview, comparison and export.
9. Image processing quality assurance: a real test suite across all of the
   above, plus load/perf sanity checks.

After each sub-slice, update documentation/PROJECT_OVERVIEW.md and
IMPLEMENTATION_STATUS.md with what's actually implemented and tested versus
still open, the same honest style as the existing P0 docs.
```

---

## P2 — PDFCraft

```
P0 must be certified first (see BLOCKERS.md). P1 does not have to be
finished before starting P2 unless you're told otherwise.

Build P2 PDFCraft for HumanCraft Studio at E:\Triakor_andmade_studio, in the
same architectural style as P0/P1 (tenant-isolated assets, outbox/RabbitMQ/
worker pipeline for processing jobs, audit_logs for every lifecycle event).
Sub-slices, in order, each with tests you actually run:

1. PDF upload and document inspection (page count, validity, structure).
2. PDF editing and page management (reorder, split, merge, delete pages).
3. Text, image and layout editing within PDF content.
4. Document formatting and design (styling, templates).
5. OCR and scanned-document processing.
6. Metadata and privacy processing (strip/inspect document metadata).
7. Provenance and document integrity inspection.
8. Preview, validation and export.

Update documentation/PROJECT_OVERVIEW.md and IMPLEMENTATION_STATUS.md after
each sub-slice with real, verified status — never mark something done
without having run it.
```

---

## P3 — VideoCraft

```
P0 must be certified first (see BLOCKERS.md).

Build P3 VideoCraft for HumanCraft Studio at E:\Triakor_andmade_studio,
reusing the established tenant-isolation, outbox/worker, and audit-logging
patterns. Video processing jobs will be heavier than image/PDF jobs —
design worker resource limits (mem_limit, cpus, pids_limit in
docker-compose.yml) and job timeouts accordingly, and plan for
chunked/streamed processing rather than loading whole files into memory.
Sub-slices, in order, each with tests you actually run:

1. Video upload and media inspection (codec, duration, resolution checks).
2. Video editing and transformation (trim, crop, resize, re-encode).
3. Timeline, scene and frame processing.
4. Visual effects and natural styling.
5. Audio and subtitle processing.
6. Video metadata and privacy processing.
7. Provenance and authenticity inspection.
8. Rendering, quality checks and export.

Update documentation/PROJECT_OVERVIEW.md and IMPLEMENTATION_STATUS.md after
each sub-slice with real, verified status.
```

---

## P4 — Business workflows

```
P0 must be certified first. P1/P2/P3 should exist in some usable form
before this phase matters much, but check with whoever's directing you if
unsure.

Build P4 (business workflows) for HumanCraft Studio at
E:\Triakor_andmade_studio: the layer that makes P1–P3's processing engines
usable as a product, not new media-processing engines themselves.
Sub-slices, in order, each with tests you actually run:

1. Business workspace and project management (grouping assets/jobs into
   projects, per the existing tenant model).
2. Team collaboration and permissions (roles beyond the current tenant-level
   authorization — check how JWT_AUDIENCE/role claims are currently modeled
   in the backend before adding new ones).
3. Workflow automation (chaining processing jobs, e.g. "upload -> enhance ->
   watermark -> export" as one pipeline).
4. Bulk processing (many assets through one workflow).
5. Templates and reusable presets (for the style/transform options from
   P1-P3).
6. Reporting and analytics (built on the existing audit_logs data where
   possible, rather than a parallel tracking system).
7. API and third-party integrations.

Update documentation/PROJECT_OVERVIEW.md and IMPLEMENTATION_STATUS.md after
each sub-slice with real, verified status.
```

---

## P5 — Enterprise readiness

```
P0 must be certified first; this phase assumes a reasonably complete
product from P1-P4.

Build P5 (enterprise readiness) for HumanCraft Studio at
E:\Triakor_andmade_studio. This phase overlaps with some of P0's known
external/unfinished blockers (BLK-004: identity/refresh-token lifecycle,
BLK-005: production object storage) — check BLOCKERS.md first and close
those properly here rather than leaving them as permanent exceptions.
Sub-slices, in order, each with tests you actually run:

1. Enterprise administration (org-level admin surface, beyond single-tenant
   management).
2. Advanced RBAC and SSO (this is where BLK-004's external identity/
   refresh-token lifecycle should actually get implemented, not just
   deferred).
3. Scalability and performance (load-test the outbox/RabbitMQ/worker
   pipeline under realistic concurrency; this is also where BLK-002's
   "concurrent duplicate message handling" should get a thorough, repeated
   test, not just the one-off check from P0 Slice 6D).
4. Advanced security and compliance (this is where BLK-005's production
   object storage and worker egress restrictions should move from
   Docker-Compose-level config to a real production deployment story).
5. Monitoring and operational management.
6. Enterprise deployment and support.

Update documentation/PROJECT_OVERVIEW.md, IMPLEMENTATION_STATUS.md, and
BLOCKERS.md after each sub-slice with real, verified status, and close out
any P0 blockers this phase resolves for real.
```

---

## Autopilot prompt (chains everything, minimal stopping)

```
Work through HumanCraft Studio's full remaining roadmap at
E:\Triakor_andmade_studio autonomously: finish P0 Slice 6D certification,
then P1 ImageCraft, P2 PDFCraft, P3 VideoCraft, P4 Business workflows, and
P5 Enterprise readiness, in that order, without stopping to ask permission
for ordinary engineering decisions.

Ground rules:
- Start by reading BLOCKERS.md, KNOWN_ISSUES.md, BUILD_STATUS.md,
  TEST_RESULTS.md, P0_CERTIFICATION.md, and documentation/PROJECT_OVERVIEW.md
  to see exactly what's real versus merely present in the repo. Treat
  anything you haven't personally run as unverified, regardless of what the
  docs claim or what scripts/config already exist.
- Never report something as done, passed, or certified without having run
  it yourself and seen the result. Prefer "implemented, not yet verified"
  over a false PASS.
- Keep a task list and update it continuously so progress is visible to
  someone checking in later.
- Only stop and ask a human when you hit one of these, and nothing else:
  (a) something that needs typing into a Terminal/IDE window and no
  background/click-only path exists (state exactly what command needs to be
  run and by whom); (b) a genuinely irreversible decision with more than one
  reasonable answer (e.g. deleting data, a production credential, a paid
  resource); (c) you are blocked on missing information only a human has
  (e.g. a business requirement the roadmap doesn't specify).
- For everything else — architecture choices, which library to use, how to
  structure a sub-slice, what to name things — make the most reasonable
  call yourself, note what you chose and why in
  documentation/DECISION_LOG.md, and keep moving.
- When you do hit a stopping condition, don't just halt: finish every other
  piece of work you can keep making progress on, then summarize what's
  blocked and exactly what's needed to unblock it, so a human can unblock
  several things at once instead of being interrupted repeatedly.
- After each phase, update documentation/PROJECT_OVERVIEW.md,
  IMPLEMENTATION_STATUS.md, and (for P0) the certification docs to reflect
  real status before moving to the next phase.

Known environment limits to plan around: a cloud sandbox shell mounted to
this folder has no Docker, no Android SDK, and only JDK 11 (backend needs
17); Docker Desktop/Android Studio/Maven only exist on the real Windows
machine via computer-use, and that channel is click-only (cannot type into
Terminal/IDE windows). Anything needing a typed command is a (a)-type
stopping condition above — batch those up rather than stopping once per
command.
```

---

## Steps a human needs to carry out (not automatable by an agent alone, today)

These are the specific actions nobody could complete without you, based on
this session's hands-on testing of what computer-use can and can't click:

1. **Run the Android build.** Android Studio's UI exposes almost no
   clickable elements to background computer-use control, and its windows
   are tier "click-only, no typing" even under full-screen control. In
   Android Studio with `apps/android` open: trigger Gradle sync if needed,
   then run `clean`, `test`, and `assembleDebug` (Gradle tool window, or
   Build menu, or a terminal tab) and share the result.
2. **Start `backend/platform-api`.** Either `cd backend/platform-api` and
   run the Maven wrapper (`..\..\tools\maven\apache-maven-3.9.11\bin\mvn.cmd
   spring-boot:run`, per README), or build+start its existing Docker Compose
   service — both need a typed command or an IDE run button.
3. **Run `scripts/backup-platform.ps1` and `scripts/restore-platform.ps1`**
   (PowerShell, so needs a human) and then
   **`scripts/verify-audit-integrity.sql`** against the restored (or live)
   database via `docker exec ... psql ... -f -` as the runtime app role.
4. **Confirm worker egress is actually blocked**, not just configured:
   `docker exec humancraft-studio-image-worker-1 python -c
   "import urllib.request; urllib.request.urlopen('http://1.1.1.1',
   timeout=3)"` should fail/time out.

Everything else — container start/stop, log inspection, file/config edits,
documentation updates, writing new application code and tests — an agent
with Docker Desktop access and this repo attached can do on its own.
