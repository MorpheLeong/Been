<p align="right"><strong>English</strong> · <a href="life-journey-publication-queue.zh_CN.md">简体中文</a></p>

# Algorithm 20: publication queue P0

Database v19 is retained. Algorithm 20 preserves raw facts, user edits, existing jobs and the last published result. Location sampling, spatial stay rules, mode classification and UI are unchanged.

## Proven mechanism and repair

Algorithm 19 hashed the currently selected dependencies but appended references in storage. Computation consumed the accumulated union. The anonymous incident fixture reproduces 40 current references versus 46 persisted references. The oldest invalidated job repeatedly completed and invalidated; oldest-first claiming and replaying every stay through the present amplified starvation.

- `DerivationInputSnapshot` freezes the job, facts, dependencies, edit-value fingerprint, time context and digest. A short discovery transaction marks affected jobs; each claim separately freezes its computation input and replaces dependencies. Discovery does not reconstruct the entire historical queue under one writer lock. Raw facts are never removed by dependency replacement.
- The Worker derives exclusively from this generation. Publication checks the lease, claimed job, input manifest, facts and edit values. Relevant changes reject the proposal while preserving the previous timeline.
- Disposable manifests and scheduler state use `derivation-input:*` and `derivation-queue` namespaces in the existing `detector_checkpoint` table. They are neither facts nor stay decisions.
- Recent jobs (within two days or ongoing) and history receive persistent 2:1 service opportunities. Each lane serves the least recently served eligible job. Failures back off for 1 minute, 5 minutes, 30 minutes and at most 6 hours. An upgrade invalidates once rather than repeatedly clearing backoff.
- Completed stays use their logical interval plus 20 minutes of boundary context on each side. Linked inside facts or completion events can explicitly extend the scope; they do not themselves authorize a revision. Ongoing stays retain cross-day and cross-boot context. Historical handoff limits remain enforced.
- Existing 32-item / 8-second batch budgets, 10-minute leases, sampling and scheduling frequencies remain unchanged. The time budget is checked between jobs, not a claim of preemption within a job.

## Fixed acceptance

Isolated SQLite databases cover obsolete-reference replacement and repeated convergence, current publication alongside failing history, persistent scheduling and lease recovery after reopen, stale proposal rejection versus unrelated future facts, stable backoff and bounded completed-stay replay. Existing user-edit, safe-retraction, order-invariance, cross-day and fact-preservation regressions remain required. Discovery must not materialize every historical input under one writer transaction. Out-of-window linked events must belong to the same input generation rather than repeatedly awakening unchanged provisional work.

The anonymized fixture preserves the observed dependency counts and obsolete-role structure only. Coordinates, intervals and activity sequences are synthetic, not a reconstruction of the user's trip or complete device database.

Engineering checks passed: 197 unit tests, 31 isolated SQLite integration tests, `verifyPassportUiTokens`, `lintDebug`, `assembleDebug`, `assembleRelease`, `assembleDebugAndroidTest`, and `git diff --check`. PLZ110 sustained background-publication acceptance remains pending, so the P0 is not closed. Final acceptance requires new stays and movements to keep publishing under normal background triggers, with no history clearing or manual rebuild, while historical jobs also progress.

## Device observation limits

Before the 2026-11-20 replacement installation, today had zero formal segments, 4325 position facts and 2789 activity facts. Without opening the main screen, clearing history or forcing a rebuild, a consistent database / rollback-journal copy showed three stays and one movement for today, with 4331 positions and 2795 activities. This demonstrates backlog publication progressing, not sustained publication of future new movements.

The observation also exposed two provisional jobs repeatedly awakened by linked completion events outside their physical windows. Discovery saw the events but computation did not. The repair includes linked events in the frozen input and publication recheck without extending location reads to their processing times. A dedicated regression requires one computation for the unchanged event.

## Changed components

- `IncrementalDerivation.kt`: algorithm 20, input generations, windows, canonical evidence and lane policy.
- `LifeJourneyStorage.kt`: per-item input freezing, dependency replacement, short discovery transactions, fair claims, backoff protection and generation-aware publication.
- `LifeTrackingAndroid.kt`: the Worker consumes frozen inputs instead of extending every stay through the present.
- `DerivationQueueContractTest.kt`, `LifeJourneySqliteTest.kt`, the runner and anonymous TSV: fixed regression and isolated database execution.
- Paired overview and architecture documents: current versions and responsibility boundaries.

## Final artifact delivery status

Final Debug APK SHA-256: `C2D3948DB34DA003DB6ED85F512E328869AA5B3CBE3D3784BCCD0B4CC28E3F93`. Replacement installation on PLZ110 completed at 2026-11-21 00:41:27 (Asia/Shanghai). The installed APK hash matches and the database remains v19. The main screen was not opened, history was not cleared and no manual rebuild was triggered.

Consistent snapshots before and after installation show positions 4505 -> 4507 and activities 3014 -> 3017. `stay-anchor-355` remains FINALIZED at revision 1688. After including the linked out-of-window event, `stay-anchor-4058` ran once; approximately 67 seconds of subsequent observation showed no repeat. Both formerly anomalous provisional jobs await new evidence, with zero due claimable jobs.

This establishes installation, continued background fact writes and short-window convergence. No new complete trip occurred, so sustained formal publication of new stays and movements remains pending and the P0 is not closed.
