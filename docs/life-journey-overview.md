# Been Life Journey Implementation Overview

<p align="right"><strong>English</strong> · <a href="life-journey-overview.zh_CN.md">简体中文</a></p>

> This document explains Been Android Life Journey for readers who do not work with code. The development build uses database v19 and derivation algorithm 20 (publication queue P0 build; physical-device revalidation pending).

The finite investigation, repair paths, legacy revision conditions and scenario results are tracked in the [stay/travel consistency record](life-journey-stay-travel-consistency.md).

See the [bounded P0 product contracts](life-journey-p0-product-contracts.md) for ownership, shared semantics and acceptance.

## 1. Core principle

> **Facts are recorded continuously and inference is replayable. Sensors corroborate; place semantics take precedence.**

Locations, activities, and system events are immutable observations. Stays, movement, and transport modes are derived interpretations. A failed derivation cannot delete facts or block later capture.

## 2. Overall architecture

Capture stores observations independently and follow-up sampling runs in a separate worker. Online detection stores candidates and transitions. The background publisher validates the claim, lease, algorithm version and input snapshot. An empty proposal retains the existing result.

Database v17 stores each work item's movement proposals. Overlapping proposals are ranked by algorithm version, observed route evidence and confidence, with time and stable IDs breaking ties. Stays and user corrections reserve their intervals. Stronger evidence can revise an overlap even if it arrives later.

The debug `BeenJourney` log reports the latest location and activity writes, pending count, time since the oldest pending item was updated, provisional age buckets and rejected proposal count. Tracking events record publication, reconciliation changes and rejection reasons.

### Architecture acceptance status

PLZ110 was upgraded in place to algorithm 16 and database v19. Multiple work items can propose the same daily slice, while the published timeline keeps one slice. Replay also consolidates duplicate logical stays. Historical replay completed after upgrade and process restart with zero failed items and zero overlapping published segments. Long-duration capture remains a separate measurement.

Movement proposals converge in forward and reverse publication tests. Independent SQLite databases produce the same timeline for the fixed facts and corrections in the replay fixture. The v16-to-v17 migration test preserves facts and published segments.

Database v19 retains competing stay proposals. The publisher considers all daily slices of a logical stay together. It gives user-confirmed or edited stays priority, then uses confidence, algorithm version, start time and stable ID to resolve overlaps. User-corrected movement intervals remain protected. Stay slices and affected automatic movement update in one transaction, with a recorded reconciliation reason.

On November 15, 2026, PLZ110 passed automatic recovery after a reboot with ColorOS auto-launch enabled. After first unlock, Been restored system location, GMS location and activity subscriptions and saved two fresh fixes before its main activity opened. Android later force-stopped the process while setting the debug app. Sustained capture, long screen-off sessions, 24-hour coverage, positioning quality, route accuracy and transport classification remain separate stability checks.

Live detection keeps unconfirmed candidates within a 30-minute evidence window. An older candidate or one from a previous boot moves to a historical work item with its original anchor, retained facts and an evidence cutoff. The handoff, live state and checkpoint commit together. Historical proposals use the shared publisher, and candidates with insufficient evidence remain provisional. A confirmed stay keeps its ID across midnight and reboot. Fixed-clock tests cover live publication followed by a late historical proposal.

The fixed acceptance suite used isolated Android SQLite databases. Stage three covered forward and reverse publication, stale proposals, stay and movement exclusivity, user corrections, and retention of previous results on empty proposals. Stage four covered capture with inference stopped, item failure isolation, replay without a new fix, online and replay agreement, lease recovery, unordered and duplicate inputs, manual check-ins, daily slices and repeatable replay. The Debug build, core unit tests and SQLite integration suite passed.

The stay accuracy phase begins with near-duplicate location evidence. In the development build, two outside fixes count as one departure observation when both measurement clocks are at most one second apart and their coordinates are at most three metres apart. Both raw fixes remain available. Coarse fixes can repeat the same offset minutes apart. Two fixes with accuracy radii of at least 25 metres, at most 15 metres apart and with shared provider inputs count as one departure observation. Network and Fused can share inputs. Continued outward progress or a precise independent outside fix can still support a departure. Historical replay revises an automatic end only when the evidence shows a correlated offset, a precise return to the original area and a later corroborated departure. The original end event and user confirmations or edits are retained.

```mermaid
flowchart TB
    A[Life Journey mode] --> B[Fact capture]
    B --> B1[System and GMS location]
    B --> B2[Activity recognition]
    B --> B3[Steps and significant motion]
    B --> B4[Boot, recovery, permission and failure events]
    B1 --> C[(Append-only fact store)]
    B2 --> C
    B3 --> C
    B4 --> C
    C --> D[Evidence selection]
    D --> E[Independent derivation items]
    E --> F[Stay, movement, mode, blackout and daily slicing]
    F --> G{Successful?}
    G -- Yes --> H[Atomically publish complete result]
    G -- No --> I[Keep previous complete result]
    H --> J[Cards, journey connector and map]
```

Capture stores observations without interpreting them. Evidence selection identifies meaningful changes. Derivation interprets one interval at a time. Publication replaces visible data only after a complete successful transaction.

## 3. Capture

Been uses Android passive, fused, network, and GPS/GNSS providers alongside GMS fused location when available. GMS is an enhancement rather than the only fact source. Multiple deliveries of the same OS fix share one canonical location fact.

Locations are classified as Fresh, Cached, Duplicate, Failed, Delayed, or NotDispatched. Only suitable fresh locations can establish formal spatial evidence.

GMS activity, bounded activity samples, steps, significant motion, stored speed, and effective displacement are independent evidence. Activity and sensor classifications may request more capture and classify already-established movement, but cannot publish a journey or split a stay by themselves.

## 4. Stay state machine

```mermaid
stateDiagram-v2
    [*] --> UNANCHORED
    UNANCHORED --> CANDIDATE: first trusted fresh location
    CANDIDATE --> CONFIRMED: second co-located fresh location after 5 minutes
    CANDIDATE --> UNANCHORED: corroborated departure withdraws candidate
    CONFIRMED --> CONFIRMED: movement inside place region
    CONFIRMED --> COMPLETED: two corroborating outside fresh locations
    COMPLETED --> CANDIDATE: new outside anchor
```

A candidate requires a valid, non-mock fresh location with accuracy no worse than 100 m. Automatic confirmation needs two distinct fresh samples at least five minutes apart in the same boot, with accuracy-adjusted distance no greater than 50 m.

A confirmed stay owns its place interval. Walking inside a home, hotel, market, or office remains part of the stay. One outside fix, one geofence exit, or an outside fix plus gait cannot complete it. Correlated deliveries and coarse shared-input offsets do not count as independent evidence. Co-located outside support needs at least one fix better than the existing 25 m coarse-accuracy boundary; sustained outward progress can also corroborate departure. Online detection and replay share this rule. Completion uses the final trusted inside evidence.

## 5. Movement and mode inference

```mermaid
flowchart TD
    A[Activity or sensor classification] --> B{Spatial displacement established?}
    B -- No --> C[Keep as evidence only]
    B -- Yes --> D[Create movement interval]
    D --> E[Window activity, speed, distance, direction and quality]
    E --> F{Enough evidence?}
    F -- Yes --> G[Walking / running / bicycle / vehicle]
    F -- No --> H[Mode pending confirmation]
    G --> I[Merge adjacent compatible windows]
    H --> I
```

Movement existence and transport mode are separate decisions. A retained confirmed stay must first pass the shared spatial departure assessment. Observed displacement or credible recovered endpoints can then establish movement; activity helps classify its mode. Windows are approximately 90 seconds with overlap and may expand to five minutes for sparse evidence. Activity expires after five minutes. Short pauses between compatible modes can be bridged.

## 6. Positioning blackouts

Activity evidence alone does not invent a route. If credible recovered endpoints prove displacement, Been may publish an endpoint-inferred interval with minimum distance, approximate boundaries, dashed map geometry, and “part of route not recorded” copy. A blackout beginning inside a confirmed stay remains part of that stay unless spatial departure is later corroborated.

Sustained still evidence after gait can provide an approximate arrival time, but the recovered location creates only a candidate stay and still needs a second co-located fresh sample after five minutes.

## 7. Reliability and replay

Each stay or movement interval is an independent work item with a persisted evidence digest, state, retry policy, lease, and result revision. A worker handles at most 32 items or approximately eight seconds. Expired leases allow takeover after process death. One failed item retains its previous published result and does not block later intervals.

Results are conditionally locked. Unchanged final items are skipped; overlapping evidence, an algorithm upgrade, a user correction, or explicit rebuild invalidates only affected work. WorkManager is a best-effort trigger, not a clock or proof.

## 8. Daily slicing and corrections

Logical stays and movement can cross midnight, but published slices are split by local date. Slices share their logical episode and user place correction while contributing time and distance to the correct day.

Stay edits are stored separately from raw facts. Suppressing a false stay preferentially merges its time into the following movement with an approximate boundary. Transport corrections protect both mode and time range from later automatic recalculation.

## 9. Presentation

| Data | Current presentation |
| --- | --- |
| Manual check-in | Existing track card |
| Candidate stay | Internal only; excluded from the formal timeline |
| Ongoing stay | `HH:mm · Staying` |
| Completed stay | Arrival time and duration |
| Movement | Text on the journey connector, not a card or node |
| Observed route | Solid map line |
| Endpoint-inferred route | Dashed map line |
| Incomplete route | “Part of route not recorded” |
| Uncertain mode | “Mode pending confirmation” |
| Endpoint-only time | Duration undetermined; not counted as supported moving time |
| Approximate boundary | Approximate-time copy |

Accuracy, confidence, work states and diagnostic annotations remain in development logs or separate developer tools, never in the formal timeline or below its cards.

## 10. Platform limits and acceptance focus

- Android force-stop prevents background recovery until Been is opened again.
- ColorOS may delay WorkManager and location callbacks, so the algorithm cannot depend on exact timers.
- Without GMS and with the process dead, system location may continue while mode evidence becomes sparse or unknown.
- No positioning means no exact route; only endpoint-based minimum distance and inferred geometry are possible.
- Product GPX/FIT import, map matching, fine-grained public transport classification, Health Connect overlay, iOS, and cloud sync remain deferred.

Current acceptance should verify that indoor walking does not split a stay, departure requires corroborating outside locations, multimodal travel remains ordered and non-overlapping, short pauses do not become stays, blackout recovery remains truthful, and app/device restart cannot block fact capture or replay.


## Limited timeline composition (2026-11-26)

`JourneyDisplayEvent` retains original formal objects, IDs/revisions, ignored stays and user-edit relationships. It reads no raw observations and writes no database data. Maps continue consuming formal segments; algorithm and database versions do not change for this feature.

Within one day, exactly adjacent formal movements without an independent check-in barrier may form a journey. Modes remain separately clickable children in reverse chronological order. A contiguous ignored-stay chain prefers its directly adjacent following event, falling back to the preceding event. Movement on both sides may be grouped. Stay on both sides retains two visible cards and extends only the following presentation envelope. Edited stays do not accept extensions that could obscure user-specified timing. Without a valid neighbor, only the ignored card is hidden; no distant event is selected across missing time.

Independent visible stays, missing intervals, day boundaries and manual check-ins prevent automatic combination. Different logical stays are not automatically merged without explicit ignore intent. Existing daily slices remain daily.

Journey headings express elapsed time; mode rows retain formal child timing. Every edit callback receives the original formal source. Recorded distance, observed distance, supported movement time, ignored time and unresolved time remain distinct model fields. Technical fields are not added to ordinary UI.

Changed components: new `JourneyDisplayComposition.kt`, read-only projection in `LifeJourneyUi.kt`, timeline consumption in `MainActivity.kt`, new `JourneyDisplayCompositionTest.kt`, and the existing ignore-time regression adapted to the new presentation type. Core inference, publication, map and persistence interfaces are unchanged. Engineering outcomes are reported with delivery. Device observation remains required for ignore/undo, multimode editing, daily cards, long titles and large fonts; untested cases are not accepted.
