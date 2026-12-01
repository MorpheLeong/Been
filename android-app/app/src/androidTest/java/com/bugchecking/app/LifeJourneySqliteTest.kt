package com.bugchecking.app

import android.content.Context
import java.time.ZoneId
import java.util.UUID
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

class LifeJourneySqliteTest {
    companion object { lateinit var context: Context; lateinit var fixtureContext: Context }

    private val name = "journey-test-${UUID.randomUUID()}.db"
    private lateinit var db: PassportDb
    private lateinit var repository: LifeJourneyRepository
    private val base = 1_800_000_000_000L
    private val minute = 60_000L

    @Before fun open() {
        db = PassportDb(context, name)
        repository = LifeJourneyRepository(db)
    }

    @After fun close() {
        db.close()
        context.deleteDatabase(name)
    }

    private fun add(
        offset: Long, lat: Double = 31.23, sinceBootMinutes: Long = offset + 1,
        accuracy: Float = 10f, provider: String? = null,
    ): LocationSample {
        val sample = LocationSample(
            utcMillis = base + offset * minute,
            elapsedRealtimeNanos = sinceBootMinutes * minute * 1_000_000,
            latitude = lat, longitude = 121.47, horizontalAccuracyMeters = accuracy, provider = provider,
            source = LocationSampleSource.GPS,
        )
        return (repository.appendLocation(
            sample, sample.utcMillis, "test-boot", LocationIngestChannel.SYSTEM_GPS, LocationFreshness.FRESH,
        ) as LocationFactAppendResult.Stored).sample
    }

    private fun snapshot() = repository.replaySnapshot(base, base + 45 * minute)

    private fun evaluate(item: JourneyDerivationItem, input: JourneyReplaySnapshot) =
        DefaultIncrementalJourneyDeriver().derive(
            item, input, repository.evidenceForItem(item.id), base + 45 * minute, ZoneId.of("UTC"),
        ).copy(input = input, claimedItem = item)

    private fun seedQueueItem(id: String, start: Long, end: Long, anchor: Long? = null) {
        db.writableDatabase.execSQL("""INSERT INTO journey_derivation_item(
            id,kind,state,start_utc,end_utc,anchor_sample_id,result_id,algorithm_version,updated_at_utc)
            VALUES(?,'STAY','INVALIDATED',?,?,?,?,?,?)""",
            arrayOf<Any?>(id, start, end, anchor, anchor?.let { "stay-anchor-$it" }, JOURNEY_ALGORITHM_VERSION, start))
    }

    private fun evaluateGeneration(item: JourneyDerivationItem, now: Long): IncrementalDerivationEvaluation {
        val generation = repository.captureDerivationInput(item, now)
        val result = DefaultIncrementalJourneyDeriver().derive(item, generation.facts, generation.evidence,
            now, ZoneId.of("UTC"), generation.historicalCandidate)
        return result.copy(item = result.item.copy(evidenceDigest = generation.digest), input = generation.facts,
            claimedItem = item, generation = generation)
    }

    @Test fun incidentFixtureReplaces46ReferencesWith40AndConvergesAcrossWorkers() {
        val rows = fixtureContext.assets.open("queue-stale-dependencies.tsv").bufferedReader().readLines()
        for (row in rows.filter { it.isNotBlank() && !it.startsWith("#") }) {
            val parts = row.split('\t')
            val time = base + parts[1].toLong() * 1_000
            if (parts[0] == "LOCATION") {
                repository.appendLocation(LocationSample(utcMillis = time,
                    elapsedRealtimeNanos = (time - base + minute) * 1_000_000,
                    latitude = 10.0 + parts[2].toDouble() / 111_195.0, longitude = 20.0,
                    horizontalAccuracyMeters = 10f, source = LocationSampleSource.GPS), time,
                    "fixture-boot", LocationIngestChannel.SYSTEM_GPS, LocationFreshness.FRESH)
            } else repository.appendActivity(ActivityObservation(utcMillis = time,
                elapsedRealtimeNanos = (time - base + minute) * 1_000_000, type = MotionType.STILL,
                confidence = 90, source = ActivityObservationSource.GMS_SAMPLE))
        }
        val anchor = snapshot().locations.first()
        val id = "stay:stay-anchor-${anchor.id}"
        seedQueueItem(id, base, base + 1, anchor.id)
        val now = base + 45 * minute
        var claimed = repository.claimDueDerivationItems("seed", now, 1).single()
        val frozen = repository.captureDerivationInput(claimed, now)
        assertEquals(40, frozen.evidence.size)
        // Obsolete roles reproduce the six extra references without creating/deleting raw facts.
        val extras = frozen.evidence.take(6).map { it.copy(role = DerivationEvidenceRole.OUTSIDE) }
        for (extra in extras) db.writableDatabase.execSQL(
            "INSERT INTO journey_derivation_evidence VALUES(?,?,?,?,?)",
            arrayOf<Any?>(id, extra.factType.name, extra.factId, extra.role.name, extra.utcMillis))
        assertEquals(46, repository.evidenceForItem(id).size)
        repository.failDerivationItem(claimed, IllegalStateException("interrupted generation"), now)
        var runs = 0
        repeat(6) { pass ->
            val time = now + (pass + 2) * minute
            repository.selectAndPersistEvidence(snapshot(), time)
            val due = repository.claimDueDerivationItems("pass-$pass", time, 32)
            due.forEach { item ->
                val proposal = evaluateGeneration(item, time)
                if (item.id == id) {
                    runs++
                    assertEquals(40, proposal.generation!!.evidence.size)
                    assertEquals(proposal.generation.evidence.toSet(), repository.evidenceForItem(id).toSet())
                }
                repository.publish(proposal, time + 1)
            }
        }
        assertTrue("same closed input must converge, runs=$runs", runs in 1..2)
        assertEquals(26, snapshot().locations.size)
        assertEquals(14, snapshot().activities.size)
        assertFalse(repository.hasDueDerivationItems(now + 20 * minute))
        assertTrue(repository.segmentsBetween(base, now).any { it.kind == SegmentKind.STAY })
    }

    @Test fun schedulerProgressSurvivesReopenAndHistoryFailuresCannotStarveCurrent() {
        val now = base + 10 * 24 * 60 * minute
        seedQueueItem("history-a", base, base + minute)
        seedQueueItem("history-b", base, base + minute)
        seedQueueItem("recent-a", now - minute, now)
        seedQueueItem("recent-b", now - minute, now)
        val first = repository.claimDueDerivationItems("one", now, 1).single()
        assertTrue(first.id.startsWith("recent"))
        repository.failDerivationItem(first, IllegalStateException("injected"), now)
        db.close(); open()
        val second = repository.claimDueDerivationItems("two", now, 1).single()
        assertTrue(second.id.startsWith("recent"))
        repository.failDerivationItem(second, IllegalStateException("injected"), now)
        val third = repository.claimDueDerivationItems("three", now, 1).single()
        assertTrue(third.id.startsWith("history"))
        repository.failDerivationItem(third, IllegalStateException("persistent history failure"), now)
        // Once due, the unserved historical peer wins, rather than the oldest failing item.
        val next = repository.claimDueDerivationItems("four", now, 1).single()
        assertTrue(next.id.startsWith("history"))
        assertNotEquals(third.id, next.id)
        repository.failDerivationItem(next, IllegalStateException("injected"), now)
        val resumed = repository.claimDueDerivationItems("resumed", now + 2 * minute, 3)
        assertTrue(resumed.any { it.id.startsWith("recent") })
        assertTrue(resumed.any { it.id.startsWith("history") })
    }

    @Test fun frozenGenerationRejectsRelevantLateFactsButNotUnrelatedFutureFacts() {
        add(0); add(6)
        val now = base + 45 * minute
        repository.selectAndPersistEvidence(snapshot(), now)
        val item = repository.claimDueDerivationItems("frozen", now, 1).single()
        val proposal = evaluateGeneration(item, now)
        add(120, 31.25)
        repository.publish(proposal, now + 1)
        val before = repository.segmentsBetween(base, now)
        repository.invalidateRange(base, base + 7 * minute, now + 2)
        val next = repository.claimDueDerivationItems("late", now + 3, 32).single { it.id == item.id }
        val stale = evaluateGeneration(next, now + 3)
        add(3)
        assertThrows(IllegalStateException::class.java) { repository.publish(stale, now + 4) }
        assertEquals(before, repository.segmentsBetween(base, now))
        repository.failDerivationItem(next, IllegalStateException("stale input"), now + 4)
        assertEquals(4, repository.replaySnapshot(base, base + 130 * minute).locations.size)
    }

    @Test fun unchangedFailedInputKeepsBackoffDespiteSelectionAndAlgorithmChecks() {
        add(0); add(6)
        val now = base + 45 * minute
        repository.selectAndPersistEvidence(snapshot(), now)
        val item = repository.claimDueDerivationItems("failed", now, 1).single()
        repository.captureDerivationInput(item, now)
        repository.failDerivationItem(item, IllegalStateException("persistent"), now)
        repeat(4) {
            repository.invalidateForAlgorithm(JOURNEY_ALGORITHM_VERSION, now + it)
            repository.selectAndPersistEvidence(snapshot(), now + it)
            assertFalse(repository.hasDueDerivationItems(now + it))
        }
        assertTrue(repository.hasDueDerivationItems(now + 2 * minute))
    }

    @Test fun currentStayPublishesWhileBrokenHistoryRetriesAndLaterRecovers() {
        val historyStart = base - 10 * 24 * 60 * minute
        seedQueueItem("broken-history", historyStart, historyStart + minute)
        val anchor = add(0); add(6)
        var now = base + 45 * minute
        repository.selectAndPersistEvidence(snapshot(), now)
        repeat(3) { round ->
            if (round > 0) {
                add(6 + round * 10L)
                repository.selectAndPersistEvidence(snapshot(), now)
            }
            var published = false
            repeat(3) { opportunity ->
                if (!published) {
                    val job = repository.claimDueDerivationItems("round-$round-$opportunity", now, 1).single()
                    if (job.id == "broken-history") {
                        repository.failDerivationItem(job, IllegalStateException("injected history failure"), now)
                    } else {
                        // Discovery may also enqueue the independent interval between the
                        // historical item and the current stay. It must be allowed to run too.
                        repository.publish(evaluateGeneration(job, now), now + 1)
                        if (job.kind == DerivationItemKind.STAY) {
                            assertEquals(anchor.id, job.anchorSampleId)
                            published = true
                        } else assertEquals(DerivationItemKind.MOVEMENT, job.kind)
                    }
                }
            }
            assertTrue("current publication must receive a bounded opportunity", published)
            val visible = repository.segmentsBetween(base, now)
            assertEquals(1, visible.count { it.kind == SegmentKind.STAY })
            assertTrue(visible.single().isOngoing)
            repository.claimDueDerivationItems("history-$round", now, 1).singleOrNull()?.let { history ->
                assertEquals("broken-history", history.id)
                repository.failDerivationItem(history, IllegalStateException("injected history failure"), now)
            }
            now += 31 * minute
        }
        now += 6 * 60 * minute
        repository.selectAndPersistEvidence(snapshot(), now)
        val candidates = repository.claimDueDerivationItems("recovered", now, 32)
        val recovered = candidates.single { it.id == "broken-history" }
        repository.publish(evaluateGeneration(recovered, now), now + 1)
        assertTrue(repository.segmentsBetween(base, now).any { it.kind == SegmentKind.STAY })
        assertEquals(4, snapshot().locations.size)
    }

    @Test fun completedHistoryWindowRemainsBoundedInSqliteWhenCurrentFactsArrive() {
        val anchor = add(0); add(6)
        val end = base + 6 * minute
        val id = "stay:stay-anchor-${anchor.id}"
        seedQueueItem(id, base, end, anchor.id)
        db.writableDatabase.execSQL("""INSERT INTO visit_episode(id,anchor_sample_id,start_utc,end_utc,
            is_ongoing,confidence,algorithm_version,revision,derivation_item_id)
            VALUES(?,?,?,?,0,85,?,1,?)""", arrayOf<Any?>("stay-anchor-${anchor.id}", anchor.id, base,
                end, JOURNEY_ALGORITHM_VERSION, id))
        val now = base + 10 * 24 * 60 * minute
        add(10 * 24 * 60L, 31.25)
        val item = repository.claimDueDerivationItems("bounded", now, 1).single()
        val input = repository.captureDerivationInput(item, now)
        assertEquals(end + 20 * minute, input.facts.rangeEndUtcMillis)
        assertEquals(2, input.facts.locations.size)
        assertTrue(input.facts.locations.all { it.utcMillis <= end })
        repository.failDerivationItem(item, IllegalStateException("interrupted"), now)
        db.close(); open()
        val retry = repository.claimDueDerivationItems("bounded-again", now + 2 * minute, 1).single()
        val later = repository.captureDerivationInput(retry, now + 2 * minute)
        assertEquals(input.digest, later.digest)
        assertEquals(input.facts, later.facts)
    }

    @Test fun discoveryDoesNotReplayTheHistoricalQueueInsideItsWriteTransaction() {
        repeat(60) { index ->
            val start = base - (120 - index) * 24 * 60 * minute
            seedQueueItem("history-$index", start, start + minute)
        }
        val anchor = add(0); add(6)
        val now = base + 45 * minute
        repository.selectAndPersistEvidence(snapshot(), now)
        val captured = db.readableDatabase.rawQuery(
            "SELECT COUNT(*) FROM detector_checkpoint WHERE detector LIKE 'derivation-input:%'", null,
        ).use { it.moveToFirst(); it.getInt(0) }
        assertEquals("discovery must not freeze/replay all historical inputs", 0, captured)
        var visible = false
        repeat(3) { turn ->
            if (!visible) {
                val item = repository.claimDueDerivationItems("bounded-$turn", now, 1).single()
                repository.publish(evaluateGeneration(item, now), now + 1)
                visible = repository.segmentsBetween(base, now).any { it.kind == SegmentKind.STAY && it.episodeId == "stay-anchor-${anchor.id}" }
            }
        }
        assertTrue(visible)
        val next = add(16)
        assertTrue(repository.replaySnapshot(base, now).locations.any { it.id == next.id })
    }

    @Test fun linkedEventOutsidePhysicalWindowDoesNotReawakenAnUnchangedProvisionalItem() {
        val anchor = add(0)
        val id = "stay:stay-anchor-${anchor.id}"
        val now = base + 150 * minute
        seedQueueItem(id, base, base + 1, anchor.id)
        val eventId = repository.insertTrackingEvent(TrackingEvent(type = TrackingEventType.STAY_COMPLETED,
            utcMillis = base + 120 * minute, sampleId = anchor.id, stayId = "stay-anchor-${anchor.id}",
            reason = "late_processing_of_historical_boundary"))
        var executions = 0
        repeat(6) { round ->
            val time = now + round * minute
            repository.selectAndPersistEvidence(repository.replaySnapshot(base, time), time)
            repository.claimDueDerivationItems("outside-$round", time, 32).forEach { item ->
                val proposal = evaluateGeneration(item, time)
                assertEquals(id, item.id)
                assertTrue(proposal.generation!!.facts.rangeEndUtcMillis < base + 120 * minute)
                assertTrue(proposal.generation.facts.events.any { it.id == eventId })
                repository.publish(proposal, time + 1)
                executions++
            }
        }
        assertEquals("same linked event must be consumed once", 1, executions)
        assertFalse(repository.hasDueDerivationItems(now + 10 * minute))
        assertEquals(1, repository.replaySnapshot(base, now).locations.size)
        assertTrue(repository.segmentsBetween(base, now).isEmpty())
    }

    @Test fun installedBootReceiverAcceptsAnExplicitSameUidProbe() {
        val component = android.content.ComponentName(context, LifeTrackingBootReceiver::class.java)
        @Suppress("DEPRECATION")
        val receiver = context.packageManager.getReceiverInfo(component, 0)
        assertTrue(receiver.enabled)
        assertTrue(receiver.directBootAware)
        assertFalse(receiver.exported)
        assertEquals(android.content.pm.PackageManager.PERMISSION_GRANTED,
            context.checkSelfPermission(android.Manifest.permission.RECEIVE_BOOT_COMPLETED))

        val finished = java.util.concurrent.CountDownLatch(1)
        val probe = android.content.Intent("com.bugchecking.app.BOOT_RECEIVER_PROBE").setComponent(component)
        context.sendOrderedBroadcast(probe, null, object : android.content.BroadcastReceiver() {
            override fun onReceive(context: Context, intent: android.content.Intent) {
                finished.countDown()
            }
        }, null, android.app.Activity.RESULT_OK, null, null)
        assertTrue(finished.await(5, java.util.concurrent.TimeUnit.SECONDS))
    }

    @Test fun bootRecoveryStagesDeduplicateWithoutChangingStoredFacts() {
        val anchor = add(0)
        val oldBoot = "boot-count-23"
        val nextBoot = "boot-count-24"
        repeat(2) {
            repository.recordBootRecoveryOnce(TrackingEventType.SYSTEM_BOOT, oldBoot, "first_unlock")
            repository.recordBootRecoveryOnce(TrackingEventType.BOOT_RECOVERY_STARTED, oldBoot)
            repository.recordBootRecoveryOnce(
                TrackingEventType.BOOT_RECOVERY_FIRST_FRESH, oldBoot, "SYSTEM_GPS", anchor.id,
            )
        }
        db.close()
        open()
        assertTrue(repository.hasBootRecoveryEvent(TrackingEventType.BOOT_RECOVERY_STARTED, oldBoot))
        assertFalse(repository.hasBootRecoveryEvent(TrackingEventType.BOOT_RECOVERY_STARTED, nextBoot))
        val stages = setOf(TrackingEventType.SYSTEM_BOOT, TrackingEventType.BOOT_RECOVERY_STARTED,
            TrackingEventType.BOOT_RECOVERY_FIRST_FRESH)
        val events = repository.trackingEventsBetween(0, System.currentTimeMillis(), stages)
        assertEquals(stages.size, events.size)
        assertEquals(anchor.id, events.single { it.type == TrackingEventType.BOOT_RECOVERY_FIRST_FRESH }.sampleId)
        assertEquals(listOf(anchor), snapshot().locations)
    }

    @Test fun factsPersistWithNoInferenceAndReplayWithoutNewLocation() {
        val anchor = add(0)
        add(6)
        repository.appendActivity(ActivityObservation(
            utcMillis = base, elapsedRealtimeNanos = minute * 1_000_000,
            type = MotionType.STILL, confidence = 90, source = ActivityObservationSource.GMS_SAMPLE,
        ))
        assertTrue(repository.segmentsBetween(base, base + 45 * minute).isEmpty())
        assertEquals(2, snapshot().locations.size)
        assertEquals(1, snapshot().activities.size)
        repository.selectAndPersistEvidence(snapshot(), base + 45 * minute)
        val item = repository.claimDueDerivationItems("worker", base + 45 * minute, 1).single()
        repository.publish(evaluate(item, snapshot()), base + 45 * minute + 1)
        assertEquals(anchor.id, snapshot().locations.first().id)
        assertTrue(repository.segmentsBetween(base, base + 45 * minute).any { it.kind == SegmentKind.STAY })
    }

    @Test fun failedItemAllowsNextItemAndExpiredLeaseCanBeReclaimedAfterReopen() {
        add(0)
        add(30, 31.24)
        val now = base + 45 * minute
        repository.selectAndPersistEvidence(snapshot(), now)
        val failed = repository.claimDueDerivationItems("first", now, 1).single()
        repository.failDerivationItem(failed, IllegalStateException("injected"), now)
        val later = repository.claimDueDerivationItems("second", now, 1).single()
        assertNotEquals(failed.id, later.id)
        repository.publish(evaluate(later, snapshot()), now + 1)
        val interrupted = repository.claimDueDerivationItems("interrupted", now + 2 * minute, 1).single()
        db.close()
        open()
        val reclaimed = repository.claimDueDerivationItems("restart", now + 13 * minute, 32)
        assertTrue(reclaimed.any { it.id == interrupted.id })
        // Fair scheduling need not immediately choose the failed job ahead of unserved jobs.
        assertTrue(reclaimed.any { it.id == failed.id })
        assertTrue(reclaimed.all { it.leaseOwner == "restart" })
        assertEquals(reclaimed.size, reclaimed.map { it.id }.distinct().size)
    }

    @Test fun lateFactRejectsStalePublicationAndPreservesManualTrack() {
        add(0)
        add(6)
        val now = base + 45 * minute
        repository.selectAndPersistEvidence(snapshot(), now)
        val item = repository.claimDueDerivationItems("old", now, 1).single()
        val proposal = evaluate(item, snapshot())
        assertTrue(db.saveTrackOnce("manual-test", null, "Manual", 31.23, 121.47, base, 10f))
        add(3)
        assertThrows(IllegalStateException::class.java) { repository.publish(proposal, now + 1) }
        assertTrue(repository.segmentsBetween(base, now).isEmpty())
        assertEquals(1, db.tracks().size)
        assertEquals(3, snapshot().locations.size)
        assertEquals(1L, repository.derivationDiagnostics(now + 1).getValue("rejected_proposals"))
    }

    @Test fun correctionAndConfirmedStayTakePrecedenceAndEmptyReplayRetainsPublishedStay() {
        val now = base + 45 * minute
        publishCompetingMovements(listOf(0, 1))
        val corrected = repository.segmentsBetween(base, now).first()
        repository.correctMovement(corrected, MotionType.RUNNING, now)
        val start = base + 8 * minute
        val end = base + 12 * minute
        db.writableDatabase.execSQL(
            """INSERT INTO journey_derivation_item(id,kind,state,start_utc,end_utc,updated_at_utc)
                VALUES('stay-test','STAY','PENDING',?,?,?)""",
            arrayOf(start, end, now),
        )
        val item = repository.claimDueDerivationItems("stay", now, 1).single()
        val stay = JourneySegment("stay-test", start, end, SegmentKind.STAY, MotionType.STILL, 85, 0.0,
            JOURNEY_ALGORITHM_VERSION)
        repository.publish(IncrementalDerivationEvaluation(
            item.copy(state = DerivationItemState.FINALIZED, algorithmVersion = JOURNEY_ALGORITHM_VERSION,
                evidenceDigest = "stay-test"), segments = listOf(stay), input = snapshot(), claimedItem = item,
        ), now + 1)
        val timeline = repository.segmentsBetween(base, now).sortedBy(JourneySegment::startUtcMillis)
        assertEquals(MotionType.RUNNING, timeline.first().motionType)
        assertEquals(SegmentInferenceSource.USER_CORRECTION, timeline.first().inferenceSource)
        assertTrue(timeline.zipWithNext().all { (a, b) -> a.endUtcMillis <= b.startUtcMillis })
        repository.invalidateRange(start, end, now + 2)
        val retry = repository.claimDueDerivationItems("retry", now + 2, 32).single { it.id == item.id }
        repository.publish(IncrementalDerivationEvaluation(
            retry.copy(state = DerivationItemState.PROVISIONAL), input = snapshot(), claimedItem = retry,
        ), now + 3)
        assertEquals(timeline, repository.segmentsBetween(base, now).sortedBy(JourneySegment::startUtcMillis))
    }

    @Test fun fixedFactsReplayTwiceInIndependentDatabasesWithSamePublishedTimeline() {
        fun rebuild(reverse: Boolean): List<JourneySegment> {
            val anchor = add(0)
            add(6)
            val later = add(30, 31.24)
            add(36, 31.24)
            val now = base + 45 * minute
            val saved = listOf(anchor, later)
            saved.forEachIndexed { index, sample ->
                repository.insertTrackingEvent(TrackingEvent(
                    type = TrackingEventType.STAY_CONFIRMED_AUTOMATIC,
                    utcMillis = sample.utcMillis + 6 * minute,
                    sampleId = sample.id, stayId = "stay-anchor-${sample.id}",
                ))
                if (index == 0) repository.insertTrackingEvent(TrackingEvent(
                    type = TrackingEventType.STAY_COMPLETED,
                    utcMillis = later.utcMillis, sampleId = sample.id, stayId = "stay-anchor-${sample.id}",
                ))
            }
            repository.saveCorrection(JourneyCorrection(
                id = "protected-range", segmentId = "manual-transport", correctedMotionType = MotionType.BICYCLE,
                correctedStartUtcMillis = base + 12 * minute, correctedEndUtcMillis = base + 13 * minute,
                createdAtUtcMillis = now,
            ))
            val input = snapshot()
            assertEquals(
                DefaultJourneyDerivationEngine().derive(input, ZoneId.of("UTC")),
                DefaultJourneyDerivationEngine().derive(input.copy(
                    locations = (input.locations + input.locations.first()).reversed(),
                    activities = input.activities.reversed(), events = input.events.reversed(),
                ), ZoneId.of("UTC")),
            )
            repository.selectAndPersistEvidence(input, now)
            val items = repository.claimDueDerivationItems("replay", now, 32)
            val ordered = if (reverse) items.asReversed() else items
            ordered.forEach { item ->
                repository.publish(evaluate(item, input), now + 1)
            }
            assertFalse(repository.hasDueDerivationItems(now + 1))
            return repository.segmentsBetween(base, now).also { result ->
                assertTrue(result.count { it.kind == SegmentKind.STAY } >= 2)
                assertTrue(result.any { it.kind == SegmentKind.MOVEMENT })
            }
        }
        val first = rebuild(false)
        db.close()
        context.deleteDatabase(name)
        open()
        assertEquals(first, rebuild(true))
    }

    @Test fun replayIdCollisionPreservesPublishedLegAndPublishesOnlyUncoveredTime() {
        val forward = publishCompetingMovements(listOf(0, 1))
        db.close()
        context.deleteDatabase(name)
        open()
        val reversed = publishCompetingMovements(listOf(1, 0))
        assertEquals(forward, reversed)
        assertEquals(MotionType.BICYCLE, forward.last().motionType)
        assertEquals(base + 5 * minute, forward.first().endUtcMillis)
        assertEquals(base + 5 * minute, forward.last().startUtcMillis)
        assertEquals(base + 15 * minute, forward.last().endUtcMillis)
    }

    private fun publishCompetingMovements(order: List<Int>): List<JourneySegment> {
        val now = base + 45 * minute
        for (index in 0..1) {
            db.writableDatabase.execSQL(
                """INSERT INTO journey_derivation_item(id,kind,state,start_utc,end_utc,updated_at_utc)
                    VALUES(?,'MOVEMENT','PENDING',?,?,?)""",
                arrayOf<Any>("move-$index", base + index * 5 * minute, base + (index + 2) * 5 * minute, now),
            )
        }
        val items = repository.claimDueDerivationItems("worker", now, 2)
        order.forEach { index ->
            val item = items[index]
            val proposal = JourneySegment(
                "shared-id", item.startUtcMillis, item.endUtcMillis, SegmentKind.MOVEMENT,
                if (index == 0) MotionType.WALKING else MotionType.BICYCLE,
                if (index == 0) 70 else 90, 100.0, JOURNEY_ALGORITHM_VERSION,
                coverageSpans = listOf(MovementCoverageSpan(
                    "test-edge-$index", "shared-id", 0, item.startUtcMillis, item.endUtcMillis,
                    MovementCoverageType.OBSERVED_ROUTE, 80, observedDistanceMeters = 100.0,
                    geometry = listOf(GeoPoint(31.23,121.47),GeoPoint(31.231,121.47)),
                )),
            )
            repository.publish(
                IncrementalDerivationEvaluation(
                    item.copy(state = DerivationItemState.FINALIZED, algorithmVersion = JOURNEY_ALGORITHM_VERSION,
                        evidenceDigest = "test-digest"),
                    segments = listOf(proposal), input = snapshot(), claimedItem = item,
                ), now + 1,
            )
        }
        val segments = repository.segmentsBetween(base, now).sortedBy(JourneySegment::startUtcMillis)
        assertEquals(2, segments.size)
        assertEquals(50.0, segments.first().distanceMeters, 0.0)
        assertNotEquals(segments.first().id, segments.last().id)
        return segments
    }

    @Test fun staleCandidateHandsOffWhileCurrentFactsAdvanceAndHistoryPublishesIndependently() {
        val old = add(0)
        val initial = StayDetectionProcessor.evaluatePersistedEvidence(repository, fixedClock(0))
        assertEquals(old.id, initial.upserts.single().anchorSampleId)
        add(6)
        add(9, 31.24)
        add(11, 31.24)
        add(14, 31.25)
        add(16, 31.25)
        val current = add(70, 31.26)
        val before = repository.replaySnapshot(base, base + 70 * minute)
        StayDetectionProcessor.evaluatePersistedEvidence(repository, fixedClock(70))
        assertEquals(current.id, repository.activeStayDetection()?.anchorSampleId)
        val historicalId = "stay-anchor-${old.id}"
        val cutoff = assertHistoricalCutoff(historicalId)
        repository.selectAndPersistEvidence(repository.replaySnapshot(base, base + 70 * minute), base + 70 * minute)
        val historicalClaims = repository.claimDueDerivationItems("history", base + 70 * minute, 32)
        val history = historicalClaims.single { it.resultId == historicalId }
        // This test computes only the historical job. Do not hold live leases on the unrelated
        // current jobs: the selector must not steal an executing Worker's lease.
        historicalClaims.filter { it.id != history.id }.forEach {
            repository.failDerivationItem(it, IllegalStateException("unused test reservation"), base + 70 * minute)
        }
        val historyInput = repository.replaySnapshot(base, cutoff)
        val proposal = DefaultIncrementalJourneyDeriver().derive(history, historyInput,
            repository.evidenceForItem(history.id), base + 70 * minute, ZoneId.of("UTC"), historicalCandidate = true)
            .copy(input = historyInput, claimedItem = history)
        assertEquals(historicalId, proposal.episodes.single().id)

        db.close()
        open()
        add(76, 31.26)
        repository.appendActivity(ActivityObservation(
            utcMillis = base + 75 * minute, elapsedRealtimeNanos = 76 * minute * 1_000_000,
            type = MotionType.STILL, confidence = 90, source = ActivityObservationSource.GMS_SAMPLE,
        ))
        val now = base + 76 * minute
        repeat(2) { StayDetectionProcessor.evaluatePersistedEvidence(repository, fixedClock(76)) }
        val active = requireNotNull(repository.activeStayDetection())
        assertEquals(current.id, active.anchorSampleId)
        assertEquals(StayDetectionState.CONFIRMED_STAY, active.state)
        assertEquals(1, repository.trackingEventsBetween(base, now,
            setOf(TrackingEventType.CANDIDATE_HANDED_OFF)).size)
        assertEquals(1, repository.trackingEventsBetween(base + 70 * minute, now,
            setOf(TrackingEventType.STAY_CONFIRMED_AUTOMATIC)).size)
        assertEquals(before.locations, repository.replaySnapshot(base, base + 70 * minute).locations)

        val input = repository.replaySnapshot(base, now)
        repository.selectAndPersistEvidence(input, now)
        val recent = repository.claimDueDerivationItems("current", now, 32).single { it.resultId == active.id }
        val liveProposal = DefaultIncrementalJourneyDeriver().derive(
            recent, input, repository.evidenceForItem(recent.id), now, ZoneId.of("UTC"),
        ).copy(input = input, claimedItem = recent)
        repository.publish(liveProposal, now + 1)
        repository.publish(proposal, now + 2)
        val stays = repository.segmentsBetween(base, now + 2).filter { it.kind == SegmentKind.STAY }
        assertEquals(setOf(historicalId, active.id), stays.mapNotNull { it.episodeId }.toSet())
        assertTrue(stays.first { it.episodeId == historicalId }.endUtcMillis <= cutoff)
    }

    @Test fun outsideFixAfterRebootCanAnchorCurrentCandidateWithoutClearingHistory() {
        val old = add(0)
        StayDetectionProcessor.evaluatePersistedEvidence(repository, fixedClock(0))
        val fresh = add(12, 31.26, sinceBootMinutes = 1)
        StayDetectionProcessor.evaluatePersistedEvidence(repository, fixedClock(12))
        assertEquals(fresh.id, repository.activeStayDetection()?.anchorSampleId)
        assertEquals(StayDetectionState.CANDIDATE_STAY, repository.activeStayDetection()?.state)
        assertTrue(assertHistoricalCutoff("stay-anchor-${old.id}") < fresh.utcMillis)
        add(18, 31.26, sinceBootMinutes = 7)
        StayDetectionProcessor.evaluatePersistedEvidence(repository, fixedClock(18))
        assertEquals(fresh.id, repository.activeStayDetection()?.anchorSampleId)
        assertEquals(StayDetectionState.CONFIRMED_STAY, repository.activeStayDetection()?.state)
    }

    @Test fun confirmedStayKeepsItsIdentityAcrossMidnightAndReboot() {
        val anchor = add(950)
        StayDetectionProcessor.evaluatePersistedEvidence(repository, fixedClock(950))
        add(956)
        StayDetectionProcessor.evaluatePersistedEvidence(repository, fixedClock(956))
        val original = requireNotNull(repository.activeStayDetection())
        assertEquals(StayDetectionState.CONFIRMED_STAY, original.state)
        db.close()
        open()
        val firstAfterReboot = add(965, sinceBootMinutes = 2)
        StayDetectionProcessor.evaluatePersistedEvidence(repository, fixedClock(965))
        val continued = requireNotNull(repository.activeStayDetection())
        assertEquals(original.id, continued.id)
        assertEquals(anchor.id, continued.anchorSampleId)
        assertEquals(firstAfterReboot.id, continued.lastInsideSampleId)
        val timeline = DefaultJourneyDerivationEngine().derive(
            repository.replaySnapshot(anchor.utcMillis, firstAfterReboot.utcMillis), ZoneId.of("UTC"),
        )
        val slices = timeline.dailySegments.filter { it.episodeId == original.id }
        assertEquals(2, slices.size)
        assertEquals(base + 960 * minute, slices.first().endUtcMillis)
        assertTrue(slices.last().isOngoing)
    }

    private fun fixedClock(offset: Long) = object : StayClock {
        override fun utcMillis() = base + offset * minute
        override fun elapsedRealtimeNanos() = (offset + 1) * minute * 1_000_000
    }

    private fun assertHistoricalCutoff(stayId: String): Long =
        requireNotNull(repository.historicalCandidateCutoff(stayId))

    @Test fun retainedOffsetReviewReplacesCompletedBoundaryAndKeepsRawEvents() {
        val anchor = add(0)
        val inside = add(6)
        val outside = add(7, 31.23118, accuracy = 100f, provider = "fused")
        val repeated = add(17, outside.latitude, accuracy = 100f, provider = "fused")
        val stayId = "stay-anchor-${anchor.id}"
        repository.insertTrackingEvent(TrackingEvent(
            type = TrackingEventType.STAY_CONFIRMED_AUTOMATIC, utcMillis = inside.utcMillis,
            sampleId = anchor.id, stayId = stayId,
        ))
        val oldEnd = repository.insertTrackingEvent(TrackingEvent(
            type = TrackingEventType.STAY_COMPLETED, utcMillis = repeated.utcMillis + 1,
            sampleId = inside.id, stayId = stayId, reason = "outside_pair",
        ))
        val zone = ZoneId.of("UTC")
        fun publishReplay(minutes: Long): IncrementalDerivationEvaluation {
            val now = base + minutes * minute
            val input = repository.replaySnapshot(base, now)
            repository.selectAndPersistEvidence(input, now)
            val claimed = repository.claimDueDerivationItems("review-$minutes", now, 32)
                .single { it.resultId == stayId }
            val proposal = DefaultIncrementalJourneyDeriver().derive(
                claimed, input, repository.evidenceForItem(claimed.id), now, zone,
            ).copy(input = input, claimedItem = claimed)
            repository.publish(proposal, now + 1)
            return proposal
        }

        assertEquals(inside.utcMillis, publishReplay(18).episodes.single().endUtcMillis)
        val returned = add(19)
        add(21, 31.23077, accuracy = 8f, provider = "gps")
        add(22, 31.23144, accuracy = 8f, provider = "gps")
        val proposal = publishReplay(24)
        assertEquals(oldEnd, proposal.episodes.single().reviewedEndEventId)
        val published = repository.segmentsBetween(base, base + 25 * minute).single { it.episodeId == stayId }
        assertEquals(returned.utcMillis, published.endUtcMillis)
        val after = repository.replaySnapshot(base, base + 25 * minute)
        assertEquals(7, after.locations.size)
        assertEquals(inside.id, after.events.single { it.id == oldEnd }.sampleId)
        val protectionTime = base + 25 * minute
        repository.invalidateRange(anchor.utcMillis, returned.utcMillis, protectionTime)
        val leased = repository.claimDueDerivationItems("before-edit", protectionTime, 32)
            .single { it.resultId == stayId }
        val fromBeforeEdit = DefaultIncrementalJourneyDeriver().derive(
            leased, after, repository.evidenceForItem(leased.id), protectionTime, zone,
        ).copy(input = after, claimedItem = leased)
        repository.saveStayUserEdit(StayUserEdit(
            published.id, "Manual stay", anchor.utcMillis, anchor.latitude, anchor.longitude, 10f,
            stayDurationSeconds = (published.endUtcMillis - published.startUtcMillis) / 1000,
        ))
        assertThrows(IllegalStateException::class.java) { repository.publish(fromBeforeEdit, protectionTime + 1) }
        val protected = repository.replaySnapshot(base, base + 25 * minute)
        assertTrue(stayId in protected.protectedStayIds)
        assertTrue(protected.protectedTimeRanges.any { it.first == published.startUtcMillis && it.last == published.endUtcMillis })
    }

    @Test fun persistedIndoorDriftKeepsTheSameStayInOnlineAndReplay() {
        val anchor = add(0)
        val inside = add(6)
        add(8, 31.234)
        repository.appendActivity(ActivityObservation(
            utcMillis = base + 7 * minute, elapsedRealtimeNanos = 8 * minute * 1_000_000,
            type = MotionType.WALKING, confidence = 75, source = ActivityObservationSource.SYSTEM_STEP,
        ))
        val detector = DefaultStayDetector()
        fun clock(offset: Long) = object : StayClock {
            override fun utcMillis() = base + offset * minute
            override fun elapsedRealtimeNanos() = (offset + 1) * minute * 1_000_000
        }
        val candidate = detector.evaluate(StayDetectionSnapshot(null, listOf(anchor)), clock(0)).upserts.single()
        val confirmation = detector.evaluate(StayDetectionSnapshot(candidate, listOf(anchor, inside)), clock(6))
        repository.applyStayEvaluation(confirmation, clock(6).utcMillis(), clock(6).elapsedRealtimeNanos())
        val online = StayDetectionProcessor.evaluatePersistedEvidence(repository, clock(9))
        assertTrue(online.upserts.none { it.state == StayDetectionState.COMPLETED_STAY })
        assertTrue(repository.segmentsBetween(base, base + 45 * minute).isEmpty())
        val replay = DefaultJourneyDerivationEngine().derive(snapshot(), ZoneId.of("UTC"))
        assertTrue(replay.episodes.single { it.id == candidate.id }.isOngoing)
    }

    @Test fun narrowMovementWindowCarriesConfirmedStayAndRejectsIndoorEndpointProposal() {
        val anchor = add(0)
        add(6)
        add(18, accuracy = 100f, provider = "fused")
        add(28, lat = 31.232063, accuracy = 72.9f, provider = "fused")
        add(40)
        repository.insertTrackingEvent(TrackingEvent(
            type = TrackingEventType.STAY_CONFIRMED_AUTOMATIC, utcMillis = base + 6 * minute,
            sampleId = anchor.id, stayId = "stay-anchor-${anchor.id}",
        ))
        val input = repository.replaySnapshot(base + 18 * minute, base + 45 * minute)
        assertEquals(anchor.id, input.locations.first().id)
        assertTrue(input.events.any { it.sampleId == anchor.id })
        val replay = DefaultJourneyDerivationEngine().derive(input, ZoneId.of("UTC"))
        assertTrue(replay.episodes.single().isOngoing)
        assertTrue(replay.dailySegments.none { it.kind == SegmentKind.MOVEMENT })
        val now = base + 45 * minute
        db.writableDatabase.execSQL(
            """INSERT INTO journey_derivation_item(id,kind,state,start_utc,end_utc,updated_at_utc)
                VALUES('indoor-endpoint','MOVEMENT','PENDING',?,?,?)""",
            arrayOf(base + 18 * minute, base + 28 * minute, now),
        )
        val item = repository.claimDueDerivationItems("indoor", now, 1).single()
        val invalid = JourneySegment("indoor", base + 18 * minute, base + 28 * minute,
            SegmentKind.MOVEMENT, MotionType.WALKING, 35, 0.0, JOURNEY_ALGORITHM_VERSION)
        repository.publish(IncrementalDerivationEvaluation(
            item.copy(algorithmVersion = JOURNEY_ALGORITHM_VERSION, state = DerivationItemState.FINALIZED),
            segments = listOf(invalid), input = input, claimedItem = item,
        ), now + 1)
        assertTrue(repository.segmentsBetween(base, now).isEmpty())
        assertEquals(5, repository.replaySnapshot(base, now).locations.size)
    }

    @Test fun legacyAutomaticEndReopensOnlyWithEvidenceAndInsufficientReviewParksWithoutLooping() {
        val anchor = add(0)
        add(6)
        repository.insertTrackingEvent(TrackingEvent(
            type = TrackingEventType.STAY_CONFIRMED_AUTOMATIC, utcMillis = base + 6 * minute,
            sampleId = anchor.id, stayId = "stay-anchor-${anchor.id}",
        ))
        val id = "stay-anchor-${anchor.id}"
        val now = base + 45 * minute
        repository.selectAndPersistEvidence(snapshot(), now)
        fun publishStay(at: Long) {
            val item = repository.claimDueDerivationItems("review", at, 32).single { it.resultId == id }
            repository.publish(evaluate(item, snapshot()), at + 1)
        }
        publishStay(now)
        // Reproduce the automatic v17 materialized end without editing immutable events.
        for (table in listOf("visit_episode", "stay_proposal", "journey_segment")) {
            db.writableDatabase.execSQL("UPDATE $table SET end_utc=?,is_ongoing=0,algorithm_version=17",
                arrayOf(base + 18 * minute))
        }
        repository.invalidateRange(base, now, now + 2)
        publishStay(now + 2)
        assertFalse(repository.segmentsBetween(base, now).single().isOngoing)
        db.readableDatabase.rawQuery(
            "SELECT state,next_evaluation_utc,lease_owner FROM journey_derivation_item WHERE result_id=?",
            arrayOf(id),
        ).use { cursor ->
            assertTrue(cursor.moveToFirst())
            assertEquals("PROVISIONAL", cursor.getString(0))
            assertEquals(Long.MAX_VALUE, cursor.getLong(1))
            assertTrue(cursor.isNull(2))
        }
        add(30)
        add(40)
        repository.selectAndPersistEvidence(snapshot(), now + 4)
        publishStay(now + 4)
        assertTrue(repository.segmentsBetween(base, now).single().isOngoing)
        assertEquals(id, repository.segmentsBetween(base, now).single().episodeId)
        assertEquals(4, snapshot().locations.size)
    }

    private fun seedLegacyMovement(id: String = "review-travel"): JourneySegment {
        val now = base + 45 * minute
        db.writableDatabase.execSQL(
            """INSERT INTO journey_derivation_item(id,kind,state,start_utc,end_utc,updated_at_utc)
                VALUES(?,'MOVEMENT','PENDING',?,?,?)""",
            arrayOf<Any>(id,base+5*minute,base+15*minute,now),
        )
        val item = repository.claimDueDerivationItems("legacy-seed",now,32).single { it.id == id }
        val old = JourneySegment("old-$id",base+5*minute,base+15*minute,SegmentKind.MOVEMENT,
            MotionType.WALKING,80,0.0,JOURNEY_ALGORITHM_VERSION-1,minimumDistanceMeters=500.0,
            coverageSpans=listOf(MovementCoverageSpan("old-span-$id","old-$id",0,
                base+5*minute,base+15*minute,MovementCoverageType.ENDPOINT_INFERRED,80,
                minimumDistanceMeters=500.0)))
        repository.publish(IncrementalDerivationEvaluation(
            item.copy(state=DerivationItemState.FINALIZED,algorithmVersion=JOURNEY_ALGORITHM_VERSION),
            segments=listOf(old),input=snapshot(),claimedItem=item,
            disposition=DerivationDisposition.SUPPORTED,
        ),now+1)
        return repository.segmentsBetween(base,now).first { it.kind==SegmentKind.MOVEMENT }
    }

    private fun addContinuityProof(anchor: LocationSample) {
        add(6);add(20);add(25)
        repository.insertTrackingEvent(TrackingEvent(type=TrackingEventType.STAY_CONFIRMED_AUTOMATIC,
            utcMillis=base+6*minute,sampleId=anchor.id,stayId="stay-anchor-${anchor.id}"))
    }

    private fun reviewLegacy(at: Long): IncrementalDerivationEvaluation {
        repository.invalidateRange(base+5*minute,base+15*minute,at)
        val item=repository.claimDueDerivationItems("review-proof",at,32).single { it.id=="review-travel" }
        return evaluate(item,snapshot())
    }

    @Test fun positiveSpatialProofCanRetractOldAutoMovementWithoutDeletingFacts() {
        val anchor=add(0)
        seedLegacyMovement()
        addContinuityProof(anchor)
        val facts=snapshot()
        val proposal=reviewLegacy(base+46*minute)
        assertEquals(DerivationDisposition.REFUTED,proposal.disposition)
        repository.publish(proposal,base+46*minute+1)
        assertTrue(repository.segmentsBetween(base,base+45*minute).none { it.kind==SegmentKind.MOVEMENT })
        assertEquals(facts.locations,snapshot().locations)
        assertEquals(facts.events,snapshot().events)
        fun revision()=db.readableDatabase.rawQuery(
            "SELECT result_revision FROM journey_derivation_item WHERE id='review-travel'",null,
        ).use { assertTrue(it.moveToFirst());it.getInt(0) }
        assertEquals(1,revision())
        assertTrue(repository.trackingEventsBetween(base,base+47*minute,setOf(TrackingEventType.DERIVATION_COMPLETED)).any {
            it.reason?.contains("automatic_movement_refuted_by_spatial_stay")==true
        })
        val retry=reviewLegacy(base+48*minute)
        repository.publish(retry,base+48*minute+1)
        assertTrue(repository.segmentsBetween(base,base+45*minute).isEmpty())
        assertEquals(1,revision())
    }

    @Test fun insufficientReplayRetainsReasonableLegacyResultWithoutRetryPolling() {
        add(0)
        val old=seedLegacyMovement()
        val proposal=reviewLegacy(base+46*minute)
        assertEquals(DerivationDisposition.INSUFFICIENT,proposal.disposition)
        repository.publish(proposal,base+46*minute+1)
        assertEquals(listOf(old),repository.segmentsBetween(base,base+45*minute))
        assertFalse(repository.hasDueDerivationItems(base+60*minute))
    }

    @Test fun staleNegativeProposalCannotWithdrawANewerFactResult() {
        val anchor=add(0)
        val old=seedLegacyMovement()
        addContinuityProof(anchor)
        val proposal=reviewLegacy(base+46*minute)
        assertEquals(DerivationDisposition.REFUTED,proposal.disposition)
        add(10,31.235)
        assertThrows(IllegalStateException::class.java) {
            repository.publish(proposal,base+46*minute+1)
        }
        assertEquals(listOf(old),repository.segmentsBetween(base,base+45*minute))
    }

    @Test fun userModeCorrectionRemainsAuthoritativeDuringNegativeReview() {
        val anchor=add(0)
        val old=seedLegacyMovement()
        repository.correctMovement(old,MotionType.RUNNING,base+45*minute+2)
        addContinuityProof(anchor)
        val proposal=reviewLegacy(base+46*minute)
        assertEquals(DerivationDisposition.INSUFFICIENT,proposal.disposition)
        repository.publish(proposal,base+46*minute+1)
        val user=repository.segmentsBetween(base,base+45*minute)
            .single { it.inferenceSource==SegmentInferenceSource.USER_CORRECTION }
        assertEquals(MotionType.RUNNING,user.motionType)
    }

    @Test fun refutationAndStayPublicationConvergeInEitherExecutionOrder() {
        fun rebuild(reverse: Boolean): List<JourneySegment> {
            val anchor=add(0)
            seedLegacyMovement()
            addContinuityProof(anchor)
            val now=base+46*minute
            repository.selectAndPersistEvidence(snapshot(),now)
            repository.invalidateRange(base,base+30*minute,now)
            val items=repository.claimDueDerivationItems("order",now,32)
                .filter { it.id=="review-travel" || it.resultId=="stay-anchor-${anchor.id}" }
            assertEquals(2,items.size)
            val ordered=if(reverse) items.reversed() else items
            ordered.forEach { repository.publish(evaluate(it,snapshot()),now+1) }
            return repository.segmentsBetween(base,base+45*minute).also { result ->
                assertTrue(result.any { it.kind==SegmentKind.STAY })
                assertTrue(result.none { it.kind==SegmentKind.MOVEMENT })
            }
        }
        val first=rebuild(false)
        db.close()
        context.deleteDatabase(name)
        open()
        assertEquals(first,rebuild(true))
    }

    @Test fun v16MigrationPreservesPublishedMovementAndFacts() {
        add(0)
        val original = publishCompetingMovements(listOf(0, 1))
        db.writableDatabase.apply {
            execSQL("DROP TABLE movement_proposal_coverage")
            execSQL("DROP TABLE movement_proposal")
            version = 16
        }
        db.close()
        open()
        assertEquals(19, db.writableDatabase.version)
        assertEquals(original, repository.segmentsBetween(base, base + 45 * minute))
        assertEquals(1, snapshot().locations.size)
        db.readableDatabase.rawQuery("SELECT COUNT(*) FROM movement_proposal", null).use {
            assertTrue(it.moveToFirst())
            assertEquals(original.size, it.getInt(0))
        }
    }

    @Test fun overlappingConfirmedStaysConvergeAndKeepAllDailySlicesOfWinner() {
        val forward = publishCompetingStays(reverse = false)
        db.close()
        context.deleteDatabase(name)
        open()
        val reversed = publishCompetingStays(reverse = true)
        assertEquals(forward, reversed)
        assertEquals(listOf("stay-1-day-1", "stay-1-day-2"), forward)
    }

    private fun publishCompetingStays(reverse: Boolean): List<String> {
        val now = base + 45 * minute
        for (index in 0..1) {
            db.writableDatabase.execSQL(
                """INSERT INTO journey_derivation_item(id,kind,state,start_utc,end_utc,updated_at_utc)
                    VALUES(?,'STAY','PENDING',?,?,?)""",
                arrayOf<Any>("stay-$index", base + index * minute, base + 10 * minute, now),
            )
        }
        val items = repository.claimDueDerivationItems("test", now, 2)
        fun publish(item: JourneyDerivationItem) = repository.publish(
            IncrementalDerivationEvaluation(
                item.copy(algorithmVersion = JOURNEY_ALGORITHM_VERSION, state = DerivationItemState.FINALIZED),
                segments = listOf(item.startUtcMillis, base + 5 * minute, item.endUtcMillis)
                    .zipWithNext().mapIndexed { index, (start, end) ->
                        JourneySegment("${item.id}-day-${index + 1}", start, end,
                            SegmentKind.STAY, MotionType.STILL, if (item.id == "stay-1") 90 else 80,
                            0.0, JOURNEY_ALGORITHM_VERSION, episodeId = item.id)
                    },
                input = snapshot(), claimedItem = item,
            ), now + 1,
        )
        val order = if (reverse) items.asReversed() else items
        order.forEach { publish(it) }
        return repository.segmentsBetween(base, now).map(JourneySegment::id)
    }

    @Test fun migratedStaySliceMayBeProposedByAnotherOwnerWithoutDuplication() {
        val now = base + 45 * minute
        val logicalId = "shared-stay"
        val owners = listOf("stay:legacy", "stay:$logicalId")
        for (owner in owners) db.writableDatabase.execSQL(
            """INSERT INTO journey_derivation_item(id,kind,state,start_utc,end_utc,updated_at_utc)
                VALUES(?,'STAY','PENDING',?,?,?)""", arrayOf<Any>(owner, base, now - minute, now),
        )
        fun publish(item: JourneyDerivationItem) {
            val canonical = item.id == owners.last()
            val end = now - if (canonical) 2 * minute else minute
            val segment = JourneySegment(logicalId, base, end, SegmentKind.STAY, MotionType.STILL, 85, 0.0,
                JOURNEY_ALGORITHM_VERSION, episodeId = logicalId)
            repository.publish(IncrementalDerivationEvaluation(
                item.copy(algorithmVersion = JOURNEY_ALGORITHM_VERSION, state = DerivationItemState.FINALIZED,
                    resultId = logicalId, evidenceDigest = "tested"), segments = listOf(segment, segment),
                input = snapshot(), claimedItem = item,
            ), now + 1)
        }
        val acquired = repository.claimDueDerivationItems("test", now, 2)
        publish(acquired.single { it.id == owners.first() })
        db.writableDatabase.apply {
            execSQL("DROP INDEX idx_stay_proposal_item_slice")
            execSQL("CREATE UNIQUE INDEX idx_stay_proposal_id ON stay_proposal(id)")
            version = 18
        }
        db.close()
        open()
        publish(acquired.single { it.id == owners.last() })
        val stay = repository.segmentsBetween(base, now).single()
        assertEquals(logicalId, stay.id)
        assertEquals(owners.last(), stay.derivationItemId)
        assertEquals(now - 2 * minute, stay.endUtcMillis)
    }
}
