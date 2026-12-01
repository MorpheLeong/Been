# Been stay/travel semantic consistency record

<p align="right"><strong>English</strong> · <a href="life-journey-stay-travel-consistency.zh_CN.md">简体中文</a></p>

Current code: algorithm 18, database v19. Device product acceptance remains pending. This build has not been installed on PLZ110 and its database has not been modified.

## Step 1: bounded findings

The common violated contract was spatial presence: indoor activity cannot become formal travel through a different inference path.

Read-only PLZ110 evidence was cross-checked with the published timeline. The anonymized replay fixture retains measurement clocks, accuracy and providers while translating coordinates. It contains 37 Fresh positions, 83 activity observations and two confirmation/system facts. Of 46 positions numbered 2429–2474, nine without LOCATION_FRESH events are not treated as fresh evidence.

At 22:18:13 an eight-step window preceded Fused positions 2463 (22:18:19, 100 m accuracy) and 2464 (22:28:18, 72.9 m accuracy), approximately 229 m apart. The previous formal WALKING interval contained zero observed distance and approximately 179 m of endpoint-inferred distance. Online stay-anchor-2429 remained confirmed, with later position 2474 at 23:20:30. Its formal episode had already been ended by algorithm 16. A separate offline cluster, stay-anchor-2438, ended at 22:18.

This proves path inconsistency, not actual travel between uncertainty circles. The user's account supplies the indoor activity ground truth. There is no demonstrated capture-loss cause here; collection lifecycle is outside this repair.

| Path | Responsibility and former bypass | Change |
| --- | --- | --- |
| LifeJourneyModels / DefaultStayDetector, assessStayDeparture | Live place state | Shared spatial confirmation and departure rules |
| DefaultJourneySegmenter | Sampling chunks and cluster candidates could imply completion | Candidate anchors only; does not authorize formal completion |
| JourneyDerivation / derive, replayConfirmedEpisodes | Offline clustering and confirmation replay | Shared confirmation and departure assessment |
| MovementSegmentation / UnlocatedMovementResolver | Blackout endpoints could turn sparse gait into walking | Conservative endpoints; isolated step observations do not determine the endpoint mode |
| LifeJourneyStorage / readReplaySnapshot | A bounded item could omit an earlier confirmation | Carries retained continuity facts; caches only hint the fact range |
| LifeJourneyRepository.publish | Lease/version/snapshot and temporal reconciliation | Also checks shared spatial movement admission |
| Reconciliation methods | Formal stays, movements and protected corrections | Atomic convergence and guarded older automatic-end revision |
| MainActivity / LifeJourneyUi | Candidates and diagnostics mixed into the product timeline | Manual tracks plus formally published results only |

Unused whole-window commit, replaceSegments and replaceMovementWindow writers and their interface were removed. The existing coordinator remains the formal automatic writer; no replacement framework was added.

Unproven: the exact underlying fix shared by all offsets, precise household boundaries and each provider's error mechanism. These are not asserted as root causes.

## Step 2: implementation contracts

### Formal stays and travel

A first trustworthy location creates an internal candidate. Confirmation requires distinct fresh, co-located locations spanning five minutes in one boot. Online detection, inferred-anchor materialization and replay use the same place-distance and departure assessment.

Correlated deliveries and coarse shared-input clusters do not supply independent exit evidence. Co-located outside support requires at least one fix better than the existing 25 m coarse-accuracy boundary; sustained outward progress remains valid.

Only a spatially corroborated departure releases a confirmed stay for travel. Movement items carry earlier confirmation context. movementRespectsConfirmedStays checks both replay output and SQLite publication, so an endpoint or WALKING proposal cannot bypass that stay.

Precise legitimate blackout endpoints retain inferred-route/minimum-distance behavior. Coarse endpoints without an observed route are conservative; gait remains corroboration, not exit permission. No fact, active check-in, BLE, backup, database version, sampling rate or lifecycle entry was changed. No place/time-specific exception was added. Sparse real travel with only coarse endpoints may remain unpublished and requires the finite coverage check below.

### Guarded legacy revision

Reopening requires an older algorithm result, the same logical ID/anchor with an automatic confirmation fact, replay evidence supporting no departure, and at least two precise post-end co-located fixes spanning the confirmation period in one boot. User confirmations, edits and protected movement ranges block automatic revision. An existing outside_pair event also needs correlated-offset and trustworthy-return evidence; other explicit end reasons are not casually revoked. Lease, algorithm and input snapshot must remain valid at commit.

Original events remain immutable. reviewed_end_events and legacy_end_reopened identify the review. Daily stays and affected automatic movements converge atomically through the existing coordinator.

Insufficient evidence retains the previous formal result, records completed_stay_retained_insufficient_continuity, releases the lease and waits for changed evidence or explicit invalidation instead of repeatedly failing on unchanged input.

### Product versus diagnosis

Manual tracks and published stays/travel keep the existing layout and editing interactions. Internal candidates and “Confirming” are excluded from the formal timeline. Accuracy, confidence and under-card annotations move to development logs. The separate developer settings group/build gate remains. User-facing uncertainty such as unknown mode, partial route or approximate time remains meaningful. User ignore behavior remains an explicit correction, not an automatic bug-hiding filter. No sample-ID/title/time-specific UI filter was added.

## Fixed acceptance

| Scenario | Automated evidence |
| --- | --- |
| A Indoor activity | Repeated coarse offsets/blackouts, online continuity and rejected narrow-window endpoint proposals |
| B Genuine exit | Corroborated outward trajectory completes the stay and permits travel |
| C Blackout | Valid precise endpoints, high-speed unknown travel, stale activity and reboot boundaries |
| D Consistency | Reversed/duplicate facts, online/replay and independent SQLite databases with reversed publication order |
| E Legacy correction | Evidence-backed reopening, insufficient-evidence parking and immutable original events |
| F User authority | Manual confirmation, place/mode edits, ignore behavior and stale-publication protection |
| G Long continuity | Repeated offsets and returns plus 83 real activity observations preserve the same stay |

The actual PLZ110 fixture must retain ongoing stay-anchor-2429, publish no indoor endpoint walking, remain deterministic under reversed input, and support review of its old automatic end.

Engineering totals and status are recorded below. Automated success alone is not product acceptance.

## Finite device check and exit

After a later covering installation, verify only: safe convergence of this existing episode while preserving user edits; household movement without splitting the stay; genuine departure followed by another place; and, if encountered, legal blackout travel without overriding an unresolved stay.

No collection or publication architecture audit is reopened. Product acceptance remains open until these limited PLZ110 checks. Only isolated emulator databases were written during this task.

## Final engineering results

- testDebugUnitTest: 174 passed, zero failures, including seven semantic scenario tests and the real anonymized replay.
- Isolated emulator SQLite suite: 18 passed, zero failures, including narrow-window context/admission and legacy reopening/insufficient-evidence parking.
- verifyPassportUiTokens, lintDebug, assembleDebug, assembleDebugAndroidTest and assembleRelease: PASS.
- The Debug/Release developer gates are true/false respectively; both compile, and neither formal timeline contains internal candidates or diagnostic annotations.
- git diff --check: PASS. Existing workspace changes remain intact.
- Physical device: read-only evidence checked; new build not installed. Household/genuine-exit revalidation: NOT RUN.

Conclusion: code and fixed automated acceptance pass. Final product acceptance has not passed yet and awaits the finite PLZ110 check, without a new architecture audit.
