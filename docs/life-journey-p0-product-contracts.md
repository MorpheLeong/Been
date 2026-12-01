# Been bounded P0 product-contract repair

<p align="right"><strong>English</strong> · <a href="life-journey-p0-product-contracts.zh_CN.md">简体中文</a></p>

Development algorithm 19; database v19 is unchanged. Historical records are evidence and regression inputs, not repair targets. This build has not been installed on PLZ110.

## Four responsibilities

| Layer | Owns | Does not own |
| --- | --- | --- |
| Capture | Append measurements, receipt clocks and channels | Overwrite facts according to inference; treat an activity label as reality |
| Sampling policy | Evidence requests within platform/power limits | Publish visits/travel or replace reasoning with higher sampling |
| Inference | Shared spatial selection, departure, movement existence, boundaries, mode and route completeness | Write the formal timeline or schedule Android work |
| Publication | Validate version, lease and snapshot; atomically publish/revise/retract; protect user edits | Treat nonempty output as complete correctness, or empty output as deletion authority |

The frontend consumes formal results and user corrections. Layout, navigation, cards and permissions are unchanged.

## Implemented P0 contracts

### Spatial existence before mode

Windows originate from valid same-boot spatial chains, never from activity alone. STILL conflicting with supported displacement yields UNKNOWN movement instead of deletion. Sparse speed-only evidence does not force a mode. Clearly corroborated short movement is not dropped solely for being under a minute; short unsupported mode fluctuations remain unknown.

Short pauses may be bridged within one measured chain with matching modes on either side; genuine walking changes and missing chains are not erased. Shared stay departure remains mandatory. Shared precision arbitration now handles passive-delivered fixes instead of relying on NETWORK/GPS/FUSED source enum branches. Contradictory lower-precision fixes wait for corroboration; raw facts are unchanged.

### Evidence-bound time

Each chain has independent window ownership. Midpoints cannot cross missing measurements or boot boundaries. Overlapping windows are divided only inside their actual overlap.

Unanchored movement uses the same pipeline. The legacy segmenter provides stay-anchor hints only; confirmation/departure and formal travel use raw evidence and shared rules.

All endpoint paths use endpointMovement: UNKNOWN mode, approximate boundaries, zero observed distance, inferred geometry and a lower bound after fully deducting endpoint accuracies. A nearby activity cannot classify the whole blackout. An endpoint bracket proves displacement sometime in the interval, not continuous travel throughout it. The existing journey line displays uncertain duration, including after a mode-only correction. Blackout brackets are excluded from supported daily moving time.

Work-item, conflict and midnight clipping share timed-edge clipping. New observed edges retain their measurement boundaries. Short timed edges can be interpolated approximately; an endpoint lower bound cannot be prorated into arbitrary subranges. Later measured distance cannot be spread into earlier unknown time.

### Evidence-driven publication

DerivationDisposition distinguishes SUPPORTED, INSUFFICIENT and REFUTED. Supported results use the existing transaction coordinator. Insufficient results retain previous output and await changed evidence or invalidation. Refutation requires positive retained automatic-stay continuity and independent precise continuation, revalidated at publication; empty output, missing locations and algorithm upgrades are not sufficient.

Only the owning item's automatic proposals can be retracted. User confirmations, place edits, ignore choices and mode corrections remain protected. Stale snapshots reject negative publication. Retraction and formal reconciliation are atomic, with disposition/retracted/unresolved audit and revision tracking. Repeated identical retraction does not increment revision again.

One leg does not finalize an entire item. Unresolved ranges and uncertain boundaries remain provisional without polling unchanged evidence. Existing algorithm invalidation is retained; no migration, extended retention, or date-specific rebuild is introduced.

## Anonymous product scenarios

product-movement-v1.tsv uses relative clocks and anonymous synthetic geometry without real dates, places or coordinates. No test or algorithm matches historical sample IDs.

| Contract | Positive case | Negative control |
| --- | --- | --- |
| Place presence | Indoor steps/drift preserve a confirmed stay | Genuine precise outward movement releases it |
| Spatial/activity conflict | Approximately 2.56 km over five minutes survives STILL as UNKNOWN | Stationary cycling/vehicle labels do not invent travel |
| Short/sparse travel | Two-minute trip, sparse endpoints and clear subminute movement survive | Noise does not become travel from activity alone |
| Transport continuity | Short measured-chain pauses can merge | Missing chains and real mode transitions are not bridged |
| Blackouts/time | Known legs retain evidence bounds; the gap stays uncertain | An hour-long gap is not divided into walking and vehicle time |
| Metrics | Timed-edge and midnight clipping conserve measured distance | Unknown endpoint brackets do not become confirmed moving duration |
| Revision | Positive stay evidence retracts an old automatic movement | Insufficient facts, user edits and stale snapshots cannot retract |
| Repeatability | Reversed/duplicate facts, publication order and future time/place translation preserve meaning | No calendar/place-specific exceptions |

Existing stay, boot, manual check-in, BLE, backup and cross-day coverage remains. The user is not asked to repeat historical routes.

## Remaining boundaries

No sufficient facts means no exact departure/arrival, specific mode or actual route. Capture scheduling/power policy is unchanged. Lost original GMS sample clocks, stale activity updating runtime state, and missing actual sampling profiles remain P1 correctness risks.

Shared precision arbitration is not a complete provider-error or building-region model. Persistent correlated offsets and coarse-position usability still need quality validation. Basic mode thresholds remain limited; historical subway/bus classification is not promised. Old stays without lawful revision evidence, unavailable facts or protected edits may remain. Clipping older untimed geometry is deliberately conservative.

Long-term device coverage, battery, OS scheduling and road geometry accuracy are not established by these tests.

## Exit

End this bounded P0 code phase after fixed positive/negative product scenarios, existing core regressions, publication/user protection and engineering gates pass. Do not expand scope to fill old timelines. Results and device status are recorded below; code acceptance is not overall product stability acceptance.

## Changed components

| Layer | Files |
| --- | --- |
| Shared pure spatial/travel domain | LifeJourneyModels.kt: arbitration, endpoint lower bounds, supported duration; MovementSegmentation.kt: chains, conflict handling, pauses and endpoint contract |
| Replay/work items | JourneyDerivation.kt: unanchored and endpoint paths; IncrementalDerivation.kt: dispositions, unresolved time and timed-edge clipping |
| Publication | LifeJourneyStorage.kt: positively evidenced owner-scoped retraction, idempotent revision and audit |
| Summary integration | LifeTrackingAndroid.kt: daily summary only; no capture/sampling lifecycle changes |
| Formal presentation | LifeJourneyUi.kt: necessary endpoint-duration uncertainty copy, without anomaly-hiding filters |
| Regression | JourneyProductContractTest.kt, anonymous vectors, existing domain/edit/cross-day tests and LifeJourneySqliteTest |

Old assertions permitting activity-only windows, assigning a whole blackout a nearby vehicle label, or distributing untimed distance by total duration were updated to product contracts with positive/negative controls. Coverage was not deleted.

Complete provider correlation, original GMS measurement clocks and background sampling quality remain unresolved in this phase. Fixed regressions cannot establish universal prevention of indoor splits or real-trip omissions.

## Final acceptance results

- Domain and existing unit regressions: 193 passed, zero failures, including 19 anonymous product-contract cases.
- Final-build isolated emulator SQLite suite: 23 passed, zero failures, including reversed publication order, stale negative proposals, insufficient evidence, user protection and idempotent retraction revisions.
- verifyPassportUiTokens, lintDebug, assembleDebug, assembleDebugAndroidTest and assembleRelease: PASS.
- git diff --check and new-file whitespace checks: PASS.
- Device: algorithm 19 not installed and historical device records not manipulated; field revalidation NOT RUN.

The listed controls show no regression in indoor false travel, explicit spatial movement, gap time allocation, distance provenance or user authority under their fixed evidence conditions. This is not a guarantee for all positioning quality or real trips.

The bounded P0 implementation and fixed engineering acceptance pass; this modification phase ends here. Overall end-to-end product stability has not passed: capture-clock/quality P1 issues, complex drift and mode accuracy, and algorithm 19 field validation remain. Clearing historical cards is not an exit criterion.
