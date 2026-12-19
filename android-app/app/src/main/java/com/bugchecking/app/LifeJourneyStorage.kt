package com.bugchecking.app

import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase
import androidx.core.database.sqlite.transaction
import org.json.JSONArray
import org.json.JSONObject
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID

/**
 * Projects a cross-day `stay_episode_edit` onto an individual daily slice.
 * Place identity and suppression are shared across the episode, whereas slice-local
 * arrival time and duration must never bleed from one day's slice into another day's slice.
 */
internal fun resolveEpisodeSharedStayEdit(
    segmentId: String,
    segmentStartUtcMillis: Long,
    sharedEpisodeEdit: StayUserEdit,
    directSliceEdit: StayUserEdit?,
): StayUserEdit = sharedEpisodeEdit.copy(
    segmentId = segmentId,
    arrivalUtcMillis = directSliceEdit?.arrivalUtcMillis ?: segmentStartUtcMillis,
    stayDurationSeconds = directSliceEdit?.stayDurationSeconds,
)

internal fun createMovementProposalTables(db: SQLiteDatabase) {
    db.execSQL("CREATE TABLE IF NOT EXISTS movement_proposal AS SELECT * FROM journey_segment WHERE 0")
    db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS idx_movement_proposal_id ON movement_proposal(id)")
    db.execSQL("CREATE INDEX IF NOT EXISTS idx_movement_proposal_owner ON movement_proposal(derivation_item_id)")
    db.execSQL("CREATE TABLE IF NOT EXISTS movement_proposal_coverage AS SELECT * FROM movement_coverage_span WHERE 0")
    db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS idx_movement_proposal_coverage_id ON movement_proposal_coverage(id)")
    db.execSQL("""INSERT OR IGNORE INTO movement_proposal SELECT * FROM journey_segment
        WHERE kind='MOVEMENT' AND inference_source='ALGORITHM'""".trimIndent())
    db.execSQL("""INSERT OR IGNORE INTO movement_proposal_coverage SELECT c.* FROM movement_coverage_span c
        JOIN movement_proposal p ON p.id=c.segment_id""".trimIndent())
}

internal fun createStayProposalTable(db: SQLiteDatabase) {
    db.execSQL("CREATE TABLE IF NOT EXISTS stay_proposal AS SELECT * FROM journey_segment WHERE 0")
    upgradeStayProposalIdentity(db)
    db.execSQL("CREATE INDEX IF NOT EXISTS idx_stay_proposal_owner ON stay_proposal(derivation_item_id)")
    db.execSQL("INSERT OR IGNORE INTO stay_proposal SELECT * FROM journey_segment WHERE kind='STAY'")
}

internal fun upgradeStayProposalIdentity(db: SQLiteDatabase) {
    db.execSQL("DROP INDEX IF EXISTS idx_stay_proposal_id")
    db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS idx_stay_proposal_item_slice ON stay_proposal(IFNULL(derivation_item_id,''),id)")
}

internal fun createLifeJourneyTables(db: SQLiteDatabase) {
    db.execSQL(
        """CREATE TABLE IF NOT EXISTS life_tracking_settings(
            id INTEGER PRIMARY KEY CHECK(id=1),
            onboarding_seen INTEGER NOT NULL DEFAULT 0,
            passive_enabled INTEGER NOT NULL DEFAULT 0,
            passive_paused_until INTEGER,
            retention_days INTEGER NOT NULL DEFAULT 30,
            app_mode TEXT NOT NULL DEFAULT 'MANUAL_CHECK_IN'
        )""".trimIndent(),
    )
    db.execSQL("INSERT OR IGNORE INTO life_tracking_settings(id) VALUES(1)")
    db.execSQL(
        """CREATE TABLE IF NOT EXISTS tracking_session(
            id TEXT PRIMARY KEY,
            mode TEXT NOT NULL,
            state TEXT NOT NULL,
            started_at_utc INTEGER NOT NULL,
            ended_at_utc INTEGER,
            paused_at_utc INTEGER,
            accumulated_paused_ms INTEGER NOT NULL DEFAULT 0,
            updated_at_utc INTEGER NOT NULL
        )""".trimIndent(),
    )
    db.execSQL("CREATE INDEX IF NOT EXISTS idx_tracking_session_state ON tracking_session(state, updated_at_utc DESC)")
    db.execSQL(
        """CREATE TABLE IF NOT EXISTS location_sample(
            id INTEGER PRIMARY KEY AUTOINCREMENT,
            session_id TEXT,
            utc_millis INTEGER NOT NULL,
            elapsed_realtime_nanos INTEGER NOT NULL,
            latitude REAL NOT NULL,
            longitude REAL NOT NULL,
            horizontal_accuracy REAL NOT NULL,
            speed REAL,
            bearing REAL,
            altitude REAL,
            provider TEXT,
            source TEXT NOT NULL,
            is_mock INTEGER NOT NULL DEFAULT 0
        )""".trimIndent(),
    )
    db.execSQL("CREATE INDEX IF NOT EXISTS idx_location_sample_time ON location_sample(utc_millis)")
    db.execSQL("CREATE INDEX IF NOT EXISTS idx_location_sample_session ON location_sample(session_id, utc_millis)")
    db.execSQL(
        """CREATE TABLE IF NOT EXISTS activity_observation(
            id INTEGER PRIMARY KEY AUTOINCREMENT,
            utc_millis INTEGER NOT NULL,
            elapsed_realtime_nanos INTEGER NOT NULL,
            motion_type TEXT NOT NULL,
            confidence INTEGER NOT NULL,
            source TEXT NOT NULL,
            raw_type TEXT,
            received_at_utc INTEGER NOT NULL DEFAULT 0,
            boot_session_id TEXT,
            subscription_generation INTEGER NOT NULL DEFAULT 0
        )""".trimIndent(),
    )
    db.execSQL("CREATE INDEX IF NOT EXISTS idx_activity_observation_time ON activity_observation(utc_millis)")
    db.execSQL(
        """CREATE TABLE IF NOT EXISTS journey_segment(
            id TEXT PRIMARY KEY,
            start_utc INTEGER NOT NULL,
            end_utc INTEGER NOT NULL,
            kind TEXT NOT NULL,
            motion_type TEXT NOT NULL,
            confidence INTEGER NOT NULL,
            distance_meters REAL NOT NULL,
            algorithm_version INTEGER NOT NULL,
            revision INTEGER NOT NULL,
            inference_source TEXT NOT NULL,
            simplified_route TEXT NOT NULL DEFAULT '[]',
            is_ongoing INTEGER NOT NULL DEFAULT 0,
            episode_id TEXT,
            local_date TEXT,
            zone_id TEXT,
            derivation_item_id TEXT,
            minimum_distance_meters REAL NOT NULL DEFAULT 0,
            start_boundary_quality TEXT NOT NULL DEFAULT 'EXACT',
            end_boundary_quality TEXT NOT NULL DEFAULT 'EXACT'
        )""".trimIndent(),
    )
    db.execSQL("CREATE INDEX IF NOT EXISTS idx_journey_segment_time ON journey_segment(start_utc, end_utc)")
    db.execSQL(
        """CREATE TABLE IF NOT EXISTS movement_coverage_span(
            id TEXT PRIMARY KEY,
            segment_id TEXT NOT NULL,
            sequence INTEGER NOT NULL,
            start_utc INTEGER NOT NULL,
            end_utc INTEGER NOT NULL,
            coverage_type TEXT NOT NULL,
            confidence INTEGER NOT NULL,
            start_sample_id INTEGER,
            end_sample_id INTEGER,
            observed_distance_meters REAL NOT NULL DEFAULT 0,
            minimum_distance_meters REAL NOT NULL DEFAULT 0,
            start_boundary_quality TEXT NOT NULL DEFAULT 'EXACT',
            end_boundary_quality TEXT NOT NULL DEFAULT 'EXACT',
            geometry TEXT NOT NULL DEFAULT '[]'
        )""".trimIndent(),
    )
    db.execSQL("CREATE INDEX IF NOT EXISTS idx_movement_coverage_segment ON movement_coverage_span(segment_id,sequence)")
    db.execSQL(
        """CREATE TABLE IF NOT EXISTS segment_location(
            segment_id TEXT NOT NULL,
            sample_id INTEGER NOT NULL,
            sequence INTEGER NOT NULL,
            PRIMARY KEY(segment_id, sample_id)
        )""".trimIndent(),
    )
    db.execSQL(
        """CREATE TABLE IF NOT EXISTS stay_region(
            segment_id TEXT PRIMARY KEY,
            center_latitude REAL NOT NULL,
            center_longitude REAL NOT NULL,
            radius_meters REAL NOT NULL,
            place_name TEXT,
            place_match_state TEXT NOT NULL DEFAULT 'UNMATCHED'
        )""".trimIndent(),
    )
    db.execSQL(
        """CREATE TABLE IF NOT EXISTS checkin_segment_link(
            checkin_id INTEGER NOT NULL,
            segment_id TEXT NOT NULL,
            relation TEXT NOT NULL,
            score REAL NOT NULL,
            confirmed INTEGER NOT NULL DEFAULT 0,
            PRIMARY KEY(checkin_id, segment_id)
        )""".trimIndent(),
    )
    db.execSQL(
        """CREATE TABLE IF NOT EXISTS journey_correction(
            id TEXT PRIMARY KEY,
            segment_id TEXT NOT NULL,
            corrected_motion_type TEXT,
            corrected_place_name TEXT,
            corrected_start_utc INTEGER,
            corrected_end_utc INTEGER,
            created_at_utc INTEGER NOT NULL
        )""".trimIndent(),
    )
    db.execSQL("CREATE INDEX IF NOT EXISTS idx_journey_correction_segment ON journey_correction(segment_id, created_at_utc DESC)")
    db.execSQL(
        """CREATE TABLE IF NOT EXISTS daily_journey_summary(
            local_date TEXT NOT NULL,
            zone_id TEXT NOT NULL,
            distance_meters REAL NOT NULL,
            moving_millis INTEGER NOT NULL,
            stay_millis INTEGER NOT NULL,
            gap_millis INTEGER NOT NULL,
            simplified_route TEXT NOT NULL,
            algorithm_version INTEGER NOT NULL,
            updated_at_utc INTEGER NOT NULL,
            PRIMARY KEY(local_date, zone_id)
        )""".trimIndent(),
    )
    db.execSQL(
        """CREATE TABLE IF NOT EXISTS health_overlay(
            id TEXT PRIMARY KEY,
            start_utc INTEGER NOT NULL,
            end_utc INTEGER NOT NULL,
            active_calories_kcal REAL NOT NULL,
            source_package TEXT NOT NULL,
            source_record_id TEXT,
            updated_at_utc INTEGER NOT NULL
        )""".trimIndent(),
    )
    db.execSQL("CREATE INDEX IF NOT EXISTS idx_health_overlay_time ON health_overlay(start_utc, end_utc)")
    db.execSQL(
        """CREATE TABLE IF NOT EXISTS stay_user_edit(
            segment_id TEXT PRIMARY KEY,
            name TEXT NOT NULL,
            arrival_utc INTEGER NOT NULL,
            latitude REAL NOT NULL,
            longitude REAL NOT NULL,
            accuracy_meters REAL NOT NULL,
            provider TEXT NOT NULL,
            address TEXT,
            place_id TEXT,
            original_url TEXT,
            canonical_url TEXT,
            resolution_state TEXT NOT NULL,
            stay_duration_seconds INTEGER,
            suppressed INTEGER NOT NULL DEFAULT 0,
            updated_at_utc INTEGER NOT NULL
        )""".trimIndent(),
    )
    db.execSQL(
        """CREATE TABLE IF NOT EXISTS stay_detection(
            id TEXT PRIMARY KEY,
            anchor_sample_id INTEGER NOT NULL,
            state TEXT NOT NULL,
            confirmation_source TEXT,
            started_at_utc INTEGER NOT NULL,
            confirmed_at_utc INTEGER,
            completed_at_utc INTEGER,
            last_inside_sample_id INTEGER NOT NULL,
            last_inside_utc INTEGER NOT NULL,
            algorithm_version INTEGER NOT NULL,
            revision INTEGER NOT NULL
        )""".trimIndent(),
    )
    db.execSQL("CREATE INDEX IF NOT EXISTS idx_stay_detection_state_time ON stay_detection(state, started_at_utc DESC)")
    db.execSQL(
        """CREATE TABLE IF NOT EXISTS tracking_event(
            id INTEGER PRIMARY KEY AUTOINCREMENT,
            event_type TEXT NOT NULL,
            utc_millis INTEGER NOT NULL,
            elapsed_realtime_nanos INTEGER,
            sample_id INTEGER,
            activity_observation_id INTEGER,
            stay_id TEXT,
            reason TEXT
        )""".trimIndent(),
    )
    db.execSQL("CREATE INDEX IF NOT EXISTS idx_tracking_event_time ON tracking_event(utc_millis)")
    db.execSQL("CREATE INDEX IF NOT EXISTS idx_tracking_event_stay ON tracking_event(stay_id, utc_millis)")
    db.execSQL(
        """CREATE TABLE IF NOT EXISTS location_ingest_metadata(
            sample_id INTEGER PRIMARY KEY,
            received_at_utc INTEGER NOT NULL,
            boot_session_id TEXT NOT NULL,
            channel TEXT NOT NULL,
            freshness TEXT NOT NULL,
            fingerprint TEXT NOT NULL,
            subscription_generation INTEGER NOT NULL DEFAULT 0,
            request_profile TEXT
        )""".trimIndent(),
    )
    db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS idx_location_ingest_fingerprint ON location_ingest_metadata(fingerprint)")
    db.execSQL(
        """CREATE TABLE IF NOT EXISTS capture_channel_state(
            channel TEXT PRIMARY KEY,
            generation INTEGER NOT NULL,
            status TEXT NOT NULL,
            requested_at_utc INTEGER NOT NULL,
            accepted_at_utc INTEGER,
            last_delivery_utc INTEGER,
            last_fresh_utc INTEGER,
            deadline_utc INTEGER,
            boot_session_id TEXT,
            last_error TEXT
        )""".trimIndent(),
    )
    db.execSQL(
        """CREATE TABLE IF NOT EXISTS visit_episode(
            id TEXT PRIMARY KEY,
            anchor_sample_id INTEGER NOT NULL,
            start_utc INTEGER NOT NULL,
            end_utc INTEGER NOT NULL,
            is_ongoing INTEGER NOT NULL DEFAULT 0,
            confidence INTEGER NOT NULL,
            algorithm_version INTEGER NOT NULL,
            revision INTEGER NOT NULL DEFAULT 1,
            derivation_item_id TEXT
        )""".trimIndent(),
    )
    db.execSQL("CREATE INDEX IF NOT EXISTS idx_visit_episode_time ON visit_episode(start_utc,end_utc)")
    db.execSQL(
        """CREATE TABLE IF NOT EXISTS stay_episode_edit(
            episode_id TEXT PRIMARY KEY,
            name TEXT NOT NULL,
            arrival_utc INTEGER NOT NULL,
            latitude REAL NOT NULL,
            longitude REAL NOT NULL,
            accuracy_meters REAL NOT NULL,
            provider TEXT NOT NULL,
            address TEXT,
            place_id TEXT,
            original_url TEXT,
            canonical_url TEXT,
            resolution_state TEXT NOT NULL,
            stay_duration_seconds INTEGER,
            suppressed INTEGER NOT NULL DEFAULT 0,
            updated_at_utc INTEGER NOT NULL
        )""".trimIndent(),
    )
    db.execSQL(
        """CREATE TABLE IF NOT EXISTS journey_derivation_run(
            id TEXT PRIMARY KEY,
            algorithm_version INTEGER NOT NULL,
            range_start_utc INTEGER NOT NULL,
            range_end_utc INTEGER NOT NULL,
            location_high_water_id INTEGER NOT NULL,
            activity_high_water_id INTEGER NOT NULL,
            status TEXT NOT NULL,
            started_at_utc INTEGER NOT NULL,
            completed_at_utc INTEGER,
            error TEXT
        )""".trimIndent(),
    )
    db.execSQL("CREATE INDEX IF NOT EXISTS idx_derivation_run_status ON journey_derivation_run(status,started_at_utc)")
    db.execSQL(
        """CREATE TABLE IF NOT EXISTS detector_checkpoint(
            detector TEXT PRIMARY KEY,
            algorithm_version INTEGER NOT NULL,
            boot_session_id TEXT NOT NULL,
            last_location_id INTEGER NOT NULL,
            last_activity_id INTEGER NOT NULL,
            state TEXT NOT NULL,
            updated_at_utc INTEGER NOT NULL
        )""".trimIndent(),
    )
    db.execSQL(
        """CREATE TABLE IF NOT EXISTS journey_derivation_state(
            id INTEGER PRIMARY KEY CHECK(id=1),
            rebuild_required INTEGER NOT NULL DEFAULT 1,
            active_run_id TEXT,
            last_location_id INTEGER NOT NULL DEFAULT 0,
            last_activity_id INTEGER NOT NULL DEFAULT 0
        )""".trimIndent(),
    )
    db.execSQL("INSERT OR IGNORE INTO journey_derivation_state(id) VALUES(1)")
    db.execSQL(
        """CREATE TABLE IF NOT EXISTS journey_derivation_item(
            id TEXT PRIMARY KEY,
            kind TEXT NOT NULL,
            state TEXT NOT NULL,
            start_utc INTEGER NOT NULL,
            end_utc INTEGER NOT NULL,
            anchor_sample_id INTEGER,
            result_id TEXT,
            algorithm_version INTEGER NOT NULL DEFAULT 0,
            evidence_digest TEXT NOT NULL DEFAULT '',
            next_evaluation_utc INTEGER,
            attempt_count INTEGER NOT NULL DEFAULT 0,
            last_error TEXT,
            lease_owner TEXT,
            lease_expires_utc INTEGER,
            result_revision INTEGER NOT NULL DEFAULT 0,
            updated_at_utc INTEGER NOT NULL
        )""".trimIndent(),
    )
    db.execSQL("CREATE INDEX IF NOT EXISTS idx_derivation_item_due ON journey_derivation_item(state,next_evaluation_utc,lease_expires_utc)")
    db.execSQL("CREATE INDEX IF NOT EXISTS idx_derivation_item_time ON journey_derivation_item(start_utc,end_utc)")
    db.execSQL(
        """CREATE TABLE IF NOT EXISTS journey_derivation_evidence(
            item_id TEXT NOT NULL,
            fact_type TEXT NOT NULL,
            fact_id INTEGER NOT NULL,
            role TEXT NOT NULL,
            utc_millis INTEGER NOT NULL,
            PRIMARY KEY(item_id,fact_type,fact_id,role)
        )""".trimIndent(),
    )
    db.execSQL("CREATE INDEX IF NOT EXISTS idx_derivation_evidence_item ON journey_derivation_evidence(item_id,utc_millis)")
    db.execSQL(
        """CREATE TABLE IF NOT EXISTS journey_derivation_cursor(
            id INTEGER PRIMARY KEY CHECK(id=1),
            location_id INTEGER NOT NULL DEFAULT 0,
            activity_id INTEGER NOT NULL DEFAULT 0,
            event_id INTEGER NOT NULL DEFAULT 0
        )""".trimIndent(),
    )
    db.execSQL("INSERT OR IGNORE INTO journey_derivation_cursor(id) VALUES(1)")
}

internal fun migrateLifeJourneyV12(db: SQLiteDatabase) {
    createLifeJourneyTables(db)
    fun columns(table: String) = db.rawQuery("PRAGMA table_info($table)", null).use { cursor ->
        buildSet { while (cursor.moveToNext()) add(cursor.getString(cursor.getColumnIndexOrThrow("name"))) }
    }
    if ("app_mode" !in columns("life_tracking_settings")) {
        db.execSQL("ALTER TABLE life_tracking_settings ADD COLUMN app_mode TEXT NOT NULL DEFAULT 'MANUAL_CHECK_IN'")
    }
    if ("is_ongoing" !in columns("journey_segment")) {
        db.execSQL("ALTER TABLE journey_segment ADD COLUMN is_ongoing INTEGER NOT NULL DEFAULT 0")
    }
    createLifeJourneyTables(db)
}

internal fun migrateLifeJourneyV13(db: SQLiteDatabase) {
    createLifeJourneyTables(db)
}

internal fun migrateLifeJourneyV14(db: SQLiteDatabase) {
    val segmentColumns = db.rawQuery("PRAGMA table_info(journey_segment)", null).use { cursor ->
        buildSet { while (cursor.moveToNext()) add(cursor.getString(cursor.getColumnIndexOrThrow("name"))) }
    }
    if ("episode_id" !in segmentColumns) db.execSQL("ALTER TABLE journey_segment ADD COLUMN episode_id TEXT")
    if ("local_date" !in segmentColumns) db.execSQL("ALTER TABLE journey_segment ADD COLUMN local_date TEXT")
    if ("zone_id" !in segmentColumns) db.execSQL("ALTER TABLE journey_segment ADD COLUMN zone_id TEXT")
    createLifeJourneyTables(db)
    db.execSQL("UPDATE journey_derivation_state SET rebuild_required=1 WHERE id=1")
}

internal fun migrateLifeJourneyV15(db: SQLiteDatabase) {
    fun columns(table: String) = db.rawQuery("PRAGMA table_info($table)", null).use { cursor ->
        buildSet { while (cursor.moveToNext()) add(cursor.getString(cursor.getColumnIndexOrThrow("name"))) }
    }
    if ("derivation_item_id" !in columns("journey_segment")) {
        db.execSQL("ALTER TABLE journey_segment ADD COLUMN derivation_item_id TEXT")
    }
    if ("derivation_item_id" !in columns("visit_episode")) {
        db.execSQL("ALTER TABLE visit_episode ADD COLUMN derivation_item_id TEXT")
    }
    createLifeJourneyTables(db)
    val now = System.currentTimeMillis()
    db.execSQL(
        """INSERT OR IGNORE INTO journey_derivation_item(
            id,kind,state,start_utc,end_utc,anchor_sample_id,result_id,algorithm_version,
            evidence_digest,next_evaluation_utc,attempt_count,result_revision,updated_at_utc)
            SELECT 'stay:'||id,'STAY',CASE WHEN is_ongoing=1 THEN 'ACCEPTED' ELSE 'FINALIZED' END,
                start_utc,end_utc,anchor_sample_id,id,algorithm_version,'legacy-v14',?,0,revision,?
            FROM visit_episode""".trimIndent(),
        arrayOf(now, now),
    )
    db.execSQL(
        """UPDATE visit_episode SET derivation_item_id='stay:'||id
            WHERE derivation_item_id IS NULL""".trimIndent(),
    )
    db.execSQL(
        """INSERT OR IGNORE INTO journey_derivation_item(
            id,kind,state,start_utc,end_utc,result_id,algorithm_version,evidence_digest,
            next_evaluation_utc,attempt_count,result_revision,updated_at_utc)
            SELECT 'movement:'||id,'MOVEMENT',CASE WHEN is_ongoing=1 THEN 'ACCEPTED' ELSE 'FINALIZED' END,
                start_utc,end_utc,id,algorithm_version,'legacy-v14',?,0,revision,?
            FROM journey_segment WHERE kind='MOVEMENT'""".trimIndent(),
        arrayOf(now, now),
    )
    db.execSQL(
        """UPDATE journey_segment SET derivation_item_id=CASE
            WHEN kind='STAY' AND episode_id IS NOT NULL THEN 'stay:'||episode_id
            WHEN kind='MOVEMENT' THEN 'movement:'||id ELSE derivation_item_id END
            WHERE derivation_item_id IS NULL""".trimIndent(),
    )
    db.execSQL(
        """UPDATE journey_derivation_item SET state='INVALIDATED',next_evaluation_utc=0,
            lease_owner=NULL,lease_expires_utc=NULL,updated_at_utc=?
            WHERE algorithm_version<>?""".trimIndent(),
        arrayOf<Any>(now, JOURNEY_ALGORITHM_VERSION),
    )
    db.execSQL("UPDATE journey_derivation_cursor SET location_id=0,activity_id=0,event_id=0 WHERE id=1")
    db.execSQL("UPDATE journey_derivation_state SET rebuild_required=1,active_run_id=NULL WHERE id=1")
}

internal fun migrateLifeJourneyV16(db: SQLiteDatabase) {
    fun columns(table: String) = db.rawQuery("PRAGMA table_info($table)", null).use { cursor ->
        buildSet { while (cursor.moveToNext()) add(cursor.getString(cursor.getColumnIndexOrThrow("name"))) }
    }
    val activity = columns("activity_observation")
    if ("received_at_utc" !in activity) db.execSQL("ALTER TABLE activity_observation ADD COLUMN received_at_utc INTEGER NOT NULL DEFAULT 0")
    if ("boot_session_id" !in activity) db.execSQL("ALTER TABLE activity_observation ADD COLUMN boot_session_id TEXT")
    if ("subscription_generation" !in activity) db.execSQL("ALTER TABLE activity_observation ADD COLUMN subscription_generation INTEGER NOT NULL DEFAULT 0")
    val ingest = columns("location_ingest_metadata")
    if ("subscription_generation" !in ingest) db.execSQL("ALTER TABLE location_ingest_metadata ADD COLUMN subscription_generation INTEGER NOT NULL DEFAULT 0")
    if ("request_profile" !in ingest) db.execSQL("ALTER TABLE location_ingest_metadata ADD COLUMN request_profile TEXT")
    val segment = columns("journey_segment")
    if ("minimum_distance_meters" !in segment) db.execSQL("ALTER TABLE journey_segment ADD COLUMN minimum_distance_meters REAL NOT NULL DEFAULT 0")
    if ("start_boundary_quality" !in segment) db.execSQL("ALTER TABLE journey_segment ADD COLUMN start_boundary_quality TEXT NOT NULL DEFAULT 'EXACT'")
    if ("end_boundary_quality" !in segment) db.execSQL("ALTER TABLE journey_segment ADD COLUMN end_boundary_quality TEXT NOT NULL DEFAULT 'EXACT'")
    createLifeJourneyTables(db)
    val now = System.currentTimeMillis()
    db.execSQL(
        """UPDATE journey_derivation_item SET state='INVALIDATED',next_evaluation_utc=0,
            lease_owner=NULL,lease_expires_utc=NULL,updated_at_utc=?
            WHERE algorithm_version<>?""".trimIndent(),
        arrayOf<Any>(now, JOURNEY_ALGORITHM_VERSION),
    )
    db.execSQL("UPDATE journey_derivation_cursor SET location_id=0,activity_id=0,event_id=0 WHERE id=1")
    db.execSQL("UPDATE journey_derivation_state SET rebuild_required=1,active_run_id=NULL WHERE id=1")
}

class LifeJourneyRepository(private val db: PassportDb) : TimelineRepository, JourneyFactStore,
    DerivationWorkRepository, JourneyResultPublisher, DerivationInvalidator {
    @Synchronized
    fun settings(): LifeTrackingSettings = db.readableDatabase.rawQuery(
        "SELECT onboarding_seen,passive_enabled,passive_paused_until,retention_days,app_mode FROM life_tracking_settings WHERE id=1",
        null,
    ).use { cursor ->
        if (!cursor.moveToFirst()) LifeTrackingSettings() else LifeTrackingSettings(
            onboardingSeen = cursor.getInt(0) != 0,
            passiveEnabled = cursor.getInt(1) != 0,
            passivePausedUntilUtcMillis = if (cursor.isNull(2)) null else cursor.getLong(2),
            retentionDays = cursor.getInt(3).coerceIn(1, 365),
            appMode = enumOrUnknown(cursor.getString(4), AppTrackingMode.MANUAL_CHECK_IN),
        )
    }

    @Synchronized
    fun setAppMode(mode: AppTrackingMode) {
        db.writableDatabase.execSQL(
            "UPDATE life_tracking_settings SET app_mode=?,passive_enabled=CASE WHEN ?='MANUAL_CHECK_IN' THEN 0 ELSE passive_enabled END,passive_paused_until=NULL WHERE id=1",
            arrayOf(mode.name, mode.name),
        )
    }

    @Synchronized
    fun setOnboardingSeen(seen: Boolean = true) {
        db.writableDatabase.execSQL(
            "UPDATE life_tracking_settings SET onboarding_seen=? WHERE id=1",
            arrayOf(if (seen) 1 else 0),
        )
    }

    @Synchronized
    fun setPassiveEnabled(enabled: Boolean) {
        db.writableDatabase.execSQL(
            "UPDATE life_tracking_settings SET passive_enabled=?,passive_paused_until=NULL WHERE id=1",
            arrayOf(if (enabled) 1 else 0),
        )
    }

    @Synchronized
    fun setPassivePausedUntil(untilUtcMillis: Long?) {
        db.writableDatabase.execSQL(
            "UPDATE life_tracking_settings SET passive_paused_until=? WHERE id=1",
            arrayOf(untilUtcMillis),
        )
    }

    @Synchronized
    fun startActiveSession(nowUtcMillis: Long = System.currentTimeMillis()): TrackingSession {
        activeSession()?.let { return it }
        val session = TrackingSession(
            id = UUID.randomUUID().toString(),
            mode = RecordingMode.ACTIVE,
            state = TrackingSessionState.RECORDING,
            startedAtUtcMillis = nowUtcMillis,
            updatedAtUtcMillis = nowUtcMillis,
        )
        db.writableDatabase.insertOrThrow("tracking_session", null, session.toValues())
        return session
    }

    @Synchronized
    fun activeSession(): TrackingSession? = db.readableDatabase.rawQuery(
        """SELECT id,mode,state,started_at_utc,ended_at_utc,paused_at_utc,
            accumulated_paused_ms,updated_at_utc FROM tracking_session
            WHERE state IN ('RECORDING','PAUSED') ORDER BY started_at_utc DESC LIMIT 1""".trimIndent(),
        null,
    ).use { cursor -> if (cursor.moveToFirst()) cursor.toTrackingSession() else null }

    @Synchronized
    fun session(id: String): TrackingSession? = db.readableDatabase.rawQuery(
        """SELECT id,mode,state,started_at_utc,ended_at_utc,paused_at_utc,
            accumulated_paused_ms,updated_at_utc FROM tracking_session WHERE id=? LIMIT 1""".trimIndent(),
        arrayOf(id),
    ).use { cursor -> if (cursor.moveToFirst()) cursor.toTrackingSession() else null }

    @Synchronized
    fun pauseSession(id: String, nowUtcMillis: Long = System.currentTimeMillis()): Boolean =
        db.writableDatabase.update(
            "tracking_session",
            ContentValues().apply {
                put("state", TrackingSessionState.PAUSED.name)
                put("paused_at_utc", nowUtcMillis)
                put("updated_at_utc", nowUtcMillis)
            },
            "id=? AND state=?",
            arrayOf(id, TrackingSessionState.RECORDING.name),
        ) > 0

    @Synchronized
    fun resumeSession(id: String, nowUtcMillis: Long = System.currentTimeMillis()): Boolean {
        val current = session(id) ?: return false
        if (current.state != TrackingSessionState.PAUSED) return false
        val pausedAt = current.pausedAtUtcMillis ?: nowUtcMillis
        return db.writableDatabase.update(
            "tracking_session",
            ContentValues().apply {
                put("state", TrackingSessionState.RECORDING.name)
                putNull("paused_at_utc")
                put("accumulated_paused_ms", current.accumulatedPausedMillis + (nowUtcMillis - pausedAt).coerceAtLeast(0L))
                put("updated_at_utc", nowUtcMillis)
            },
            "id=? AND state=?",
            arrayOf(id, TrackingSessionState.PAUSED.name),
        ) > 0
    }

    @Synchronized
    fun completeSession(id: String, nowUtcMillis: Long = System.currentTimeMillis()): Boolean {
        val current = session(id) ?: return false
        if (current.state == TrackingSessionState.COMPLETED) return true
        val pausedExtra = if (current.state == TrackingSessionState.PAUSED) {
            (nowUtcMillis - (current.pausedAtUtcMillis ?: nowUtcMillis)).coerceAtLeast(0L)
        } else 0L
        return db.writableDatabase.update(
            "tracking_session",
            ContentValues().apply {
                put("state", TrackingSessionState.COMPLETED.name)
                put("ended_at_utc", nowUtcMillis)
                putNull("paused_at_utc")
                put("accumulated_paused_ms", current.accumulatedPausedMillis + pausedExtra)
                put("updated_at_utc", nowUtcMillis)
            },
            "id=?",
            arrayOf(id),
        ) > 0
    }

    @Synchronized
    fun insertLocationSample(sample: LocationSample): Long {
        require(sample.isValid())
        return db.writableDatabase.insertOrThrow("location_sample", null, sample.toValues())
    }

    @Synchronized
    fun insertActivityObservation(observation: ActivityObservation): Long =
        db.writableDatabase.insertOrThrow("activity_observation", null, observation.toValues())

    @Synchronized
    internal fun insertCaptureActivity(observation: ActivityObservation, replayed: Boolean): Long {
        if (replayed) {
            db.readableDatabase.rawQuery("""SELECT id FROM activity_observation WHERE utc_millis=?
                AND elapsed_realtime_nanos IS ? AND motion_type=? AND source=? AND raw_type IS ?
                ORDER BY id LIMIT 1""".trimIndent(), arrayOf(observation.utcMillis.toString(),
                observation.elapsedRealtimeNanos?.toString(), observation.type.name, observation.source.name, observation.rawType)).use {
                if (it.moveToFirst()) return it.getLong(0)
            }
        }
        return insertActivityObservation(observation)
    }
    override fun appendActivity(observation: ActivityObservation): Long = insertActivityObservation(observation)

    @Synchronized
    fun insertTrackingEvent(event: TrackingEvent): Long =
        db.writableDatabase.insertOrThrow("tracking_event", null, event.toValues())

    @Synchronized
    fun hasBootRecoveryEvent(type: TrackingEventType, bootKey: String): Boolean =
        db.readableDatabase.rawQuery(
            "SELECT 1 FROM tracking_event WHERE event_type=? AND (reason=? OR reason LIKE ?) LIMIT 1",
            arrayOf(type.name, bootKey, "$bootKey|%"),
        ).use(android.database.Cursor::moveToFirst)

    @Synchronized
    fun recordBootRecoveryOnce(type: TrackingEventType, bootKey: String, detail: String? = null, sampleId: Long? = null) {
        db.writableDatabase.transaction {
            if (!hasBootRecoveryEvent(type, bootKey)) {
                insertOrThrow("tracking_event", null, TrackingEvent(
                    type = type,
                    utcMillis = System.currentTimeMillis(),
                    elapsedRealtimeNanos = android.os.SystemClock.elapsedRealtimeNanos(),
                    sampleId = sampleId,
                    reason = if (detail == null) bootKey else "$bootKey|$detail",
                ).toValues())
            }
        }
    }

    @Synchronized
    fun beginCaptureSubscription(channel: String, deadlineUtcMillis: Long, bootSessionId: String): Long =
        db.writableDatabase.transaction {
            val generation = rawQuery(
                "SELECT generation FROM capture_channel_state WHERE channel=?",
                arrayOf(channel),
            ).use { cursor -> if (cursor.moveToFirst()) cursor.getLong(0) + 1L else 1L }
            insertWithOnConflict("capture_channel_state", null, ContentValues().apply {
                put("channel", channel); put("generation", generation); put("status", "REQUESTED")
                put("requested_at_utc", System.currentTimeMillis()); putNull("accepted_at_utc")
                put("deadline_utc", deadlineUtcMillis); put("boot_session_id", bootSessionId); putNull("last_error")
            }, SQLiteDatabase.CONFLICT_REPLACE)
            insertOrThrow("tracking_event", null, TrackingEvent(
                type = TrackingEventType.SUBSCRIPTION_REQUESTED,
                utcMillis = System.currentTimeMillis(),
                reason = "$channel:generation=$generation",
            ).toValues())
            generation
        }

    @Synchronized
    fun acceptCaptureSubscription(channel: String, generation: Long) {
        val now = System.currentTimeMillis()
        db.writableDatabase.transaction {
            update("capture_channel_state", ContentValues().apply {
                put("status", "ACCEPTED"); put("accepted_at_utc", now); putNull("last_error")
            }, "channel=? AND generation=?", arrayOf(channel, generation.toString()))
            insertOrThrow("tracking_event", null, TrackingEvent(
                type = TrackingEventType.SUBSCRIPTION_ACCEPTED, utcMillis = now,
                reason = "$channel:generation=$generation",
            ).toValues())
        }
    }

    @Synchronized
    fun failCaptureSubscription(channel: String, generation: Long, error: String) {
        val now = System.currentTimeMillis()
        db.writableDatabase.transaction {
            update("capture_channel_state", ContentValues().apply {
                put("status", "FAILED"); put("last_error", error)
            }, "channel=? AND generation=?", arrayOf(channel, generation.toString()))
            insertOrThrow("tracking_event", null, TrackingEvent(
                type = TrackingEventType.SUBSCRIPTION_FAILED, utcMillis = now,
                reason = "$channel:generation=$generation:$error",
            ).toValues())
        }
    }

    @Synchronized
    fun recordCaptureDelivery(channel: String, fresh: Boolean, deliveredAtUtcMillis: Long) {
        db.writableDatabase.execSQL(
            """UPDATE capture_channel_state SET status='DELIVERING',last_delivery_utc=?,
                last_fresh_utc=CASE WHEN ?=1 THEN ? ELSE last_fresh_utc END,last_error=NULL WHERE channel=?""".trimIndent(),
            arrayOf<Any>(deliveredAtUtcMillis, if (fresh) 1 else 0, deliveredAtUtcMillis, channel),
        )
    }

    @Synchronized
    fun isCaptureChannelHealthy(channel: String): Boolean = db.readableDatabase.rawQuery(
        "SELECT status FROM capture_channel_state WHERE channel=? LIMIT 1",
        arrayOf(channel),
    ).use { cursor ->
        cursor.moveToFirst() && cursor.getString(0) in setOf("ACCEPTED", "DELIVERING")
    }

    override fun appendSystemEvent(event: TrackingEvent): Long = insertTrackingEvent(event)

    @Synchronized
    override fun appendLocation(
        sample: LocationSample,
        receivedAtUtcMillis: Long,
        bootSessionId: String,
        channel: LocationIngestChannel,
        freshness: LocationFreshness,
    ): LocationFactAppendResult {
        require(sample.isValid())
        val fingerprint = locationFingerprint(sample, bootSessionId)
        return db.writableDatabase.transaction {
            val duplicateId = rawQuery(
                "SELECT sample_id FROM location_ingest_metadata WHERE fingerprint=? LIMIT 1",
                arrayOf(fingerprint),
            ).use { cursor -> if (cursor.moveToFirst()) cursor.getLong(0) else null }
            if (duplicateId != null) {
                insertOrThrow("tracking_event", null, TrackingEvent(
                    type = TrackingEventType.LOCATION_DUPLICATE,
                    utcMillis = receivedAtUtcMillis,
                    elapsedRealtimeNanos = sample.elapsedRealtimeNanos,
                    sampleId = duplicateId,
                    reason = channel.name,
                ).toValues())
                return@transaction LocationFactAppendResult.Duplicate(duplicateId)
            }
            val id = insertOrThrow("location_sample", null, sample.toValues())
            val saved = sample.copy(id = id)
            insertOrThrow("location_ingest_metadata", null, ContentValues().apply {
                put("sample_id", id)
                put("received_at_utc", receivedAtUtcMillis)
                put("boot_session_id", bootSessionId)
                put("channel", channel.name)
                put("freshness", freshness.name)
                put("fingerprint", fingerprint)
            })
            insertOrThrow("tracking_event", null, TrackingEvent(
                type = if (freshness == LocationFreshness.CACHED) TrackingEventType.LOCATION_CACHED else TrackingEventType.LOCATION_FRESH,
                utcMillis = receivedAtUtcMillis,
                elapsedRealtimeNanos = saved.elapsedRealtimeNanos,
                sampleId = id,
                reason = "${channel.name}:${saved.provider.orEmpty()}",
            ).toValues())
            LocationFactAppendResult.Stored(saved, freshness)
        }
    }

    @Synchronized
    fun insertFreshLocationSample(sample: LocationSample): LocationSample {
        return when (val result = appendLocation(
            sample = sample,
            receivedAtUtcMillis = sample.utcMillis,
            bootSessionId = bootSessionId(sample),
            channel = LocationIngestChannel.UNKNOWN,
            freshness = LocationFreshness.FRESH,
        )) {
            is LocationFactAppendResult.Stored -> result.sample
            is LocationFactAppendResult.Duplicate -> locationSample(result.canonicalSampleId) ?: error("Missing canonical location")
        }
    }

    @Synchronized
    internal fun <T> onlineStayTransaction(block: () -> T): T = db.writableDatabase.transaction { block() }

    internal fun handOffCandidate(candidate: StayDetection, cutoffUtcMillis: Long, now: Long, elapsed: Long) {
        val itemId = "stay:${candidate.id}"
        db.writableDatabase.apply {
            insertWithOnConflict("journey_derivation_item", null, JourneyDerivationItem(
                id = itemId,
                kind = DerivationItemKind.STAY,
                state = DerivationItemState.INVALIDATED,
                startUtcMillis = candidate.startedAtUtcMillis,
                endUtcMillis = cutoffUtcMillis.coerceAtLeast(candidate.startedAtUtcMillis),
                anchorSampleId = candidate.anchorSampleId,
                resultId = candidate.id,
                algorithmVersion = JOURNEY_ALGORITHM_VERSION,
                updatedAtUtcMillis = now,
            ).toValues(), SQLiteDatabase.CONFLICT_IGNORE)
            // Invalidate already claimed proposals while keeping the last published result.
            execSQL(
                """UPDATE journey_derivation_item SET state='INVALIDATED',end_utc=MAX(start_utc,?),
                    next_evaluation_utc=NULL,lease_owner=NULL,lease_expires_utc=NULL,updated_at_utc=?
                    WHERE id=?""".trimIndent(),
                arrayOf<Any>(cutoffUtcMillis, now, itemId),
            )
            insertOrThrow("tracking_event", null, TrackingEvent(
                type = TrackingEventType.CANDIDATE_HANDED_OFF,
                utcMillis = now,
                elapsedRealtimeNanos = elapsed,
                sampleId = candidate.anchorSampleId,
                stayId = candidate.id,
                reason = cutoffUtcMillis.toString(),
            ).toValues())
            delete("stay_detection", "id=? AND state='CANDIDATE_STAY'", arrayOf(candidate.id))
        }
    }

    internal fun historicalCandidateCutoff(stayId: String? = null): Long? {
        val suffix = if (stayId == null) "" else " AND stay_id=?"
        val args = listOfNotNull(TrackingEventType.CANDIDATE_HANDED_OFF.name, stayId).toTypedArray()
        return db.readableDatabase.rawQuery(
            "SELECT reason FROM tracking_event WHERE event_type=?$suffix ORDER BY id DESC LIMIT 1", args,
        ).use { if (it.moveToFirst()) it.getString(0)?.toLongOrNull() else null }
    }

    @Synchronized
    fun activeStayDetection(): StayDetection? = db.readableDatabase.rawQuery(
        """SELECT id,anchor_sample_id,state,confirmation_source,started_at_utc,confirmed_at_utc,
            completed_at_utc,last_inside_sample_id,last_inside_utc,algorithm_version,revision
            FROM stay_detection WHERE state IN ('CANDIDATE_STAY','CONFIRMED_STAY')
            ORDER BY started_at_utc DESC LIMIT 1""".trimIndent(),
        null,
    ).use { cursor -> if (cursor.moveToFirst()) cursor.toStayDetection() else null }

    @Synchronized
    fun activeConfirmedStayAnchor(): LocationSample? {
        val active = activeStayDetection() ?: return null
        if (active.state != StayDetectionState.CONFIRMED_STAY) return null
        return locationSample(active.anchorSampleId)
    }

    @Synchronized
    fun stayDetection(id: String): StayDetection? = db.readableDatabase.rawQuery(
        """SELECT id,anchor_sample_id,state,confirmation_source,started_at_utc,confirmed_at_utc,
            completed_at_utc,last_inside_sample_id,last_inside_utc,algorithm_version,revision
            FROM stay_detection WHERE id=? LIMIT 1""".trimIndent(),
        arrayOf(id),
    ).use { cursor -> if (cursor.moveToFirst()) cursor.toStayDetection() else null }

    @Synchronized
    fun candidateStayDetections(startUtcMillis: Long, endUtcMillis: Long): List<StayDetection> =
        db.readableDatabase.rawQuery(
            """SELECT id,anchor_sample_id,state,confirmation_source,started_at_utc,confirmed_at_utc,
                completed_at_utc,last_inside_sample_id,last_inside_utc,algorithm_version,revision
                FROM stay_detection WHERE started_at_utc BETWEEN ? AND ? AND
                    (state='CANDIDATE_STAY' OR (state IN ('CONFIRMED_STAY','COMPLETED_STAY')
                        AND NOT EXISTS (SELECT 1 FROM journey_segment
                            WHERE kind='STAY' AND (id=stay_detection.id OR episode_id=stay_detection.id))))
                ORDER BY started_at_utc""".trimIndent(),
            arrayOf(startUtcMillis.toString(), endUtcMillis.toString()),
        ).use { cursor -> buildList { while (cursor.moveToNext()) add(cursor.toStayDetection()) } }

    @Synchronized
    fun stayDetectionsBetween(startUtcMillis: Long, endUtcMillis: Long): List<StayDetection> =
        db.readableDatabase.rawQuery(
            """SELECT id,anchor_sample_id,state,confirmation_source,started_at_utc,confirmed_at_utc,
                completed_at_utc,last_inside_sample_id,last_inside_utc,algorithm_version,revision
                FROM stay_detection WHERE started_at_utc BETWEEN ? AND ? ORDER BY started_at_utc""".trimIndent(),
            arrayOf(startUtcMillis.toString(), endUtcMillis.toString()),
        ).use { cursor -> buildList { while (cursor.moveToNext()) add(cursor.toStayDetection()) } }

    @Synchronized
    fun locationSample(id: Long): LocationSample? = db.readableDatabase.rawQuery(
        """SELECT id,session_id,utc_millis,elapsed_realtime_nanos,latitude,longitude,
            horizontal_accuracy,speed,bearing,altitude,provider,source,is_mock
            FROM location_sample WHERE id=? LIMIT 1""".trimIndent(),
        arrayOf(id.toString()),
    ).use { cursor -> if (cursor.moveToFirst()) cursor.toLocationSample() else null }

    @Synchronized
    fun freshSamplesBetween(startUtcMillis: Long, endUtcMillis: Long): List<LocationSample> =
        db.readableDatabase.rawQuery(
            """SELECT ls.id,ls.session_id,ls.utc_millis,ls.elapsed_realtime_nanos,ls.latitude,ls.longitude,
                ls.horizontal_accuracy,ls.speed,ls.bearing,ls.altitude,ls.provider,ls.source,ls.is_mock
                FROM location_sample ls JOIN tracking_event te ON te.sample_id=ls.id
                WHERE te.event_type='LOCATION_FRESH' AND ls.utc_millis BETWEEN ? AND ?
                GROUP BY ls.id ORDER BY ls.utc_millis,ls.id""".trimIndent(),
            arrayOf(startUtcMillis.toString(), endUtcMillis.toString()),
        ).use { cursor -> buildList { while (cursor.moveToNext()) add(cursor.toLocationSample()) } }

    @Synchronized
    fun dismissedAnchorSampleIds(): Set<Long> = db.readableDatabase.rawQuery(
        "SELECT sample_id FROM tracking_event WHERE event_type='CANDIDATE_DISMISSED' AND sample_id IS NOT NULL",
        null,
    ).use { cursor -> buildSet { while (cursor.moveToNext()) add(cursor.getLong(0)) } }

    @Synchronized
    fun trackingEventsBetween(
        startUtcMillis: Long,
        endUtcMillis: Long,
        types: Set<TrackingEventType>,
    ): List<TrackingEvent> {
        if (types.isEmpty()) return emptyList()
        val placeholders = types.joinToString(",") { "?" }
        return db.readableDatabase.rawQuery(
            """SELECT id,event_type,utc_millis,elapsed_realtime_nanos,sample_id,
                activity_observation_id,stay_id,reason FROM tracking_event
                WHERE utc_millis BETWEEN ? AND ? AND event_type IN ($placeholders) ORDER BY utc_millis,id""".trimIndent(),
            arrayOf(startUtcMillis.toString(), endUtcMillis.toString(), *types.map { it.name }.toTypedArray()),
        ).use { cursor -> buildList { while (cursor.moveToNext()) add(cursor.toTrackingEvent()) } }
    }

    @Synchronized
    fun applyStayEvaluation(
        evaluation: StayDetectionEvaluation,
        nowUtcMillis: Long,
        nowElapsedRealtimeNanos: Long,
    ) {
        db.writableDatabase.transaction {
            evaluation.deleteIds.forEach { delete("stay_detection", "id=?", arrayOf(it)) }
            evaluation.upserts.forEach { detection ->
                insertWithOnConflict("stay_detection", null, detection.toValues(), SQLiteDatabase.CONFLICT_REPLACE)
            }
            evaluation.transitions.forEach { transition ->
                insertOrThrow("tracking_event", null, TrackingEvent(
                    type = transition.type,
                    utcMillis = nowUtcMillis,
                    elapsedRealtimeNanos = nowElapsedRealtimeNanos,
                    sampleId = transition.sampleId,
                    stayId = transition.stayId,
                    reason = transition.reason,
                ).toValues())
            }
        }
    }

    @Synchronized
    fun confirmCandidateByUser(id: String, nowUtcMillis: Long = System.currentTimeMillis()): Boolean {
        val current = stayDetection(id) ?: return false
        if (current.state != StayDetectionState.CANDIDATE_STAY) return current.state == StayDetectionState.CONFIRMED_STAY
        val elapsed = android.os.SystemClock.elapsedRealtimeNanos()
        val clock = object : StayClock {
            override fun utcMillis() = nowUtcMillis
            override fun elapsedRealtimeNanos() = elapsed
        }
        applyStayEvaluation(
            DefaultStayDetector().confirmByUser(current, clock),
            nowUtcMillis,
            elapsed,
        )
        return true
    }

    @Synchronized
    fun dismissCandidate(id: String, nowUtcMillis: Long = System.currentTimeMillis()): Boolean {
        val current = stayDetection(id) ?: return false
        if (current.state != StayDetectionState.CANDIDATE_STAY) return false
        val ignoredSamples = freshSamplesBetween(current.startedAtUtcMillis, nowUtcMillis)
        db.writableDatabase.transaction {
            delete("stay_detection", "id=?", arrayOf(id))
            ignoredSamples.ifEmpty { listOfNotNull(locationSample(current.anchorSampleId)) }.forEach { sample ->
                insertOrThrow("tracking_event", null, TrackingEvent(
                    type = TrackingEventType.CANDIDATE_DISMISSED,
                    utcMillis = nowUtcMillis,
                    elapsedRealtimeNanos = android.os.SystemClock.elapsedRealtimeNanos(),
                    sampleId = sample.id,
                    stayId = id,
                    reason = "user",
                ).toValues())
            }
        }
        return true
    }

    @Synchronized
    fun samplesBetween(startUtcMillis: Long, endUtcMillis: Long): List<LocationSample> =
        db.readableDatabase.rawQuery(
            """SELECT id,session_id,utc_millis,elapsed_realtime_nanos,latitude,longitude,
                horizontal_accuracy,speed,bearing,altitude,provider,source,is_mock
                FROM location_sample WHERE utc_millis BETWEEN ? AND ? ORDER BY utc_millis""".trimIndent(),
            arrayOf(startUtcMillis.toString(), endUtcMillis.toString()),
        ).use { cursor -> buildList { while (cursor.moveToNext()) add(cursor.toLocationSample()) } }

    @Synchronized
    fun samplesForSession(sessionId: String): List<LocationSample> = db.readableDatabase.rawQuery(
        """SELECT id,session_id,utc_millis,elapsed_realtime_nanos,latitude,longitude,
            horizontal_accuracy,speed,bearing,altitude,provider,source,is_mock
            FROM location_sample WHERE session_id=? ORDER BY utc_millis""".trimIndent(),
        arrayOf(sessionId),
    ).use { cursor -> buildList { while (cursor.moveToNext()) add(cursor.toLocationSample()) } }

    @Synchronized
    fun observationsBetween(startUtcMillis: Long, endUtcMillis: Long): List<ActivityObservation> =
        db.readableDatabase.rawQuery(
            """SELECT id,utc_millis,elapsed_realtime_nanos,motion_type,confidence,source,raw_type,
                received_at_utc,boot_session_id,subscription_generation
                FROM activity_observation WHERE utc_millis BETWEEN ? AND ? ORDER BY utc_millis,id""".trimIndent(),
            arrayOf(startUtcMillis.toString(), endUtcMillis.toString()),
        ).use { cursor -> buildList { while (cursor.moveToNext()) add(cursor.toActivityObservation()) } }

    @Synchronized
    fun replaySnapshot(startUtcMillis: Long, endUtcMillis: Long): JourneyReplaySnapshot =
        db.readableDatabase.transaction { readReplaySnapshot(startUtcMillis, endUtcMillis) }

    private fun readReplaySnapshot(startUtcMillis: Long, endUtcMillis: Long): JourneyReplaySnapshot {
        // A work-item window may start inside a confirmed stay. Carry forward the
        // retained anchor and facts so a movement item cannot bypass departure validation.
        val priorAnchor = db.readableDatabase.rawQuery(
            """SELECT anchor.utc_millis FROM tracking_event confirmation
                JOIN location_sample anchor ON anchor.id=confirmation.sample_id
                WHERE confirmation.event_type IN ('STAY_CONFIRMED_AUTOMATIC','STAY_CONFIRMED_USER')
                  AND anchor.utc_millis<?
                  AND NOT EXISTS (
                    SELECT 1 FROM tracking_event completion JOIN location_sample inside ON inside.id=completion.sample_id
                    WHERE completion.event_type='STAY_COMPLETED' AND completion.stay_id=confirmation.stay_id
                      AND inside.utc_millis<? AND COALESCE(completion.reason,'')<>'outside_pair'
                  )
                ORDER BY anchor.utc_millis DESC,confirmation.id DESC LIMIT 1""".trimIndent(),
            arrayOf(startUtcMillis.toString(), startUtcMillis.toString()),
        ).use { if (it.moveToFirst()) it.getLong(0) else startUtcMillis }
        // Continuity caches contribute only a fact-range hint, never a decision. An older
        // still-confirmed anchor must not be hidden by a newer competing confirmation.
        val continuityAnchor = db.readableDatabase.rawQuery(
            """SELECT MIN(utc_millis) FROM location_sample WHERE utc_millis<? AND id IN (
                SELECT anchor_sample_id FROM stay_detection WHERE state='CONFIRMED_STAY'
                UNION SELECT anchor_sample_id FROM visit_episode WHERE is_ongoing=1)""".trimIndent(),
            arrayOf(startUtcMillis.toString()),
        ).use { if (it.moveToFirst() && !it.isNull(0)) it.getLong(0) else startUtcMillis }
        val contextStart = minOf(priorAnchor, continuityAnchor)
        val locations = freshSamplesBetween(contextStart, endUtcMillis)
        val activities = observationsBetween(contextStart, endUtcMillis)
        val events = trackingEventsBetween(
            contextStart,
            endUtcMillis,
            setOf(
                TrackingEventType.STAY_CONFIRMED_AUTOMATIC,
                TrackingEventType.STAY_CONFIRMED_USER,
                TrackingEventType.STAY_COMPLETED,
                TrackingEventType.GEOFENCE_ENTER,
                TrackingEventType.GEOFENCE_EXIT,
                TrackingEventType.SYSTEM_BOOT,
            ),
        )
        val protectedStays = db.readableDatabase.rawQuery(
            """SELECT episode_id FROM stay_episode_edit
                UNION SELECT segment_id FROM stay_user_edit""".trimIndent(), null,
        ).use { cursor -> buildSet {
            while (cursor.moveToNext()) add(cursor.getString(0).substringBefore('@'))
        } }
        val protectedRanges = db.readableDatabase.rawQuery(
            """SELECT start_utc,end_utc FROM (
                SELECT corrected_start_utc AS start_utc,corrected_end_utc AS end_utc FROM journey_correction
                WHERE corrected_motion_type IS NOT NULL AND segment_id NOT LIKE 'gap-fill:%'
                UNION SELECT arrival_utc,arrival_utc+MAX(1,COALESCE(stay_duration_seconds,0)*1000) FROM stay_episode_edit
                UNION SELECT arrival_utc,arrival_utc+MAX(1,COALESCE(stay_duration_seconds,0)*1000) FROM stay_user_edit
            ) WHERE start_utc<CAST(? AS INTEGER) AND end_utc>CAST(? AS INTEGER) ORDER BY 1,2""".trimIndent(),
            arrayOf(endUtcMillis.toString(), contextStart.toString()),
        ).use { cursor -> buildList {
            while (cursor.moveToNext()) add(cursor.getLong(0)..cursor.getLong(1))
        } }
        return JourneyReplaySnapshot(
            rangeStartUtcMillis = startUtcMillis,
            rangeEndUtcMillis = endUtcMillis,
            locationHighWaterId = locations.maxOfOrNull(LocationSample::id) ?: 0L,
            activityHighWaterId = activities.maxOfOrNull(ActivityObservation::id) ?: 0L,
            locations = locations,
            activities = activities,
            events = events,
            protectedStayIds = protectedStays,
            protectedTimeRanges = protectedRanges,
        )
    }

    @Synchronized
    fun retainedFactStartUtcMillis(fallbackUtcMillis: Long): Long = db.readableDatabase.rawQuery(
        "SELECT MIN(utc_millis) FROM location_sample",
        null,
    ).use { cursor ->
        if (cursor.moveToFirst() && !cursor.isNull(0)) cursor.getLong(0) else fallbackUtcMillis
    }

    @Synchronized
    fun expandedIncrementalStartUtcMillis(requestedStartUtcMillis: Long): Long = db.readableDatabase.rawQuery(
        "SELECT MIN(start_utc) FROM visit_episode WHERE start_utc<? AND end_utc>=?",
        arrayOf(requestedStartUtcMillis.toString(), requestedStartUtcMillis.toString()),
    ).use { cursor ->
        if (cursor.moveToFirst() && !cursor.isNull(0)) minOf(requestedStartUtcMillis, cursor.getLong(0))
        else requestedStartUtcMillis
    }

    @Synchronized
    fun derivationRebuildRequired(): Boolean = db.readableDatabase.rawQuery(
        "SELECT rebuild_required FROM journey_derivation_state WHERE id=1",
        null,
    ).use { cursor -> !cursor.moveToFirst() || cursor.getInt(0) != 0 }

    fun hasOlderDerivationItems(): Boolean = db.readableDatabase.rawQuery(
        "SELECT 1 FROM journey_derivation_item WHERE algorithm_version<>? LIMIT 1",
        arrayOf(JOURNEY_ALGORITHM_VERSION.toString()),
    ).use(android.database.Cursor::moveToFirst)

    // The global discovery cursor may advance while an item is leased. Its persisted input
    // watermark must still drive a continuation after publication or process recovery.
    private fun hasUnpublishedOngoingLocationProgress(endUtcMillis: Long): Boolean {
        val marks = db.readableDatabase.rawQuery(
            """SELECT c.last_location_id,c.state FROM visit_episode v
                JOIN journey_derivation_item i ON i.id=v.derivation_item_id
                JOIN detector_checkpoint c ON c.detector='derivation-input:'||i.id
                WHERE v.is_ongoing=1 AND c.algorithm_version=?
                AND NOT EXISTS(SELECT 1 FROM tracking_event e
                    WHERE e.event_type='CANDIDATE_HANDED_OFF' AND e.stay_id=v.id)""",
            arrayOf(JOURNEY_ALGORITHM_VERSION.toString()),
        ).use { c -> buildList { while (c.moveToNext()) {
            val end = runCatching { JSONObject(c.getString(1)).getLong("end") }.getOrNull()
            if (end != null) add(c.getLong(0) to end)
        } } }
        return marks.any { (locationId, end) ->
            db.readableDatabase.rawQuery(
                """SELECT 1 FROM location_sample l WHERE l.id>? AND l.utc_millis>? AND l.utc_millis<=?
                    AND EXISTS(SELECT 1 FROM tracking_event e
                        WHERE e.sample_id=l.id AND e.event_type='LOCATION_FRESH') LIMIT 1""",
                arrayOf(locationId.toString(), end.toString(), endUtcMillis.toString()),
            ).use(android.database.Cursor::moveToFirst)
        }
    }

    fun hasUnselectedFactsBetween(startUtcMillis: Long, endUtcMillis: Long): Boolean {
        val cursor = derivationCursor()
        return db.readableDatabase.rawQuery(
            """SELECT EXISTS(SELECT 1 FROM tracking_event JOIN location_sample ON location_sample.id=sample_id
                WHERE event_type='LOCATION_FRESH' AND sample_id>? AND location_sample.utc_millis BETWEEN ? AND ?)
                OR EXISTS(SELECT 1 FROM activity_observation WHERE id>? AND utc_millis BETWEEN ? AND ?)
                OR EXISTS(SELECT 1 FROM tracking_event WHERE id>? AND utc_millis BETWEEN ? AND ?
                    AND event_type IN ('STAY_CONFIRMED_AUTOMATIC','STAY_CONFIRMED_USER',
                        'STAY_COMPLETED','GEOFENCE_ENTER','GEOFENCE_EXIT','SYSTEM_BOOT'))""".trimIndent(),
            arrayOf(
                cursor.locationId.toString(), startUtcMillis.toString(), endUtcMillis.toString(),
                cursor.activityId.toString(), startUtcMillis.toString(), endUtcMillis.toString(),
                cursor.eventId.toString(), startUtcMillis.toString(), endUtcMillis.toString(),
            ),
        ).use { it.moveToFirst() && it.getInt(0) != 0 } || hasUnpublishedOngoingLocationProgress(endUtcMillis)
    }

    @Synchronized
    fun requiresFullDerivation(algorithmVersion: Int): Boolean = db.readableDatabase.rawQuery(
        """SELECT s.rebuild_required,
            (SELECT algorithm_version FROM journey_derivation_run WHERE status='SUCCEEDED'
             ORDER BY completed_at_utc DESC LIMIT 1)
            FROM journey_derivation_state s WHERE s.id=1""".trimIndent(),
        null,
    ).use { cursor ->
        !cursor.moveToFirst() || cursor.getInt(0) != 0 || cursor.isNull(1) || cursor.getInt(1) != algorithmVersion
    }

    @Synchronized
    fun isDerivationCurrent(
        locationHighWaterId: Long,
        activityHighWaterId: Long,
        algorithmVersion: Int,
        evaluationUtcMillis: Long,
    ): Boolean = db.readableDatabase.rawQuery(
        """SELECT s.rebuild_required,s.last_location_id,s.last_activity_id,
            r.algorithm_version,r.range_end_utc
            FROM journey_derivation_state s LEFT JOIN journey_derivation_run r
            ON r.id=(SELECT id FROM journey_derivation_run WHERE status='SUCCEEDED'
                     ORDER BY completed_at_utc DESC LIMIT 1)
            WHERE s.id=1""".trimIndent(),
        null,
    ).use { cursor ->
        cursor.moveToFirst() && cursor.getInt(0) == 0 &&
            cursor.getLong(1) == locationHighWaterId && cursor.getLong(2) == activityHighWaterId &&
            !cursor.isNull(3) && cursor.getInt(3) == algorithmVersion &&
            evaluationUtcMillis - cursor.getLong(4) in 0L..60_000L
    }

    @Synchronized
    fun requestDerivationRebuild() {
        db.writableDatabase.execSQL("UPDATE journey_derivation_state SET rebuild_required=1 WHERE id=1")
    }

    @Synchronized
    fun detectorCheckpoint(detector: String = "stay"): DetectorCheckpoint? = db.readableDatabase.rawQuery(
        """SELECT detector,algorithm_version,boot_session_id,last_location_id,last_activity_id,state,updated_at_utc
            FROM detector_checkpoint WHERE detector=? LIMIT 1""".trimIndent(),
        arrayOf(detector),
    ).use { cursor -> if (cursor.moveToFirst()) DetectorCheckpoint(
        detector = cursor.getString(0),
        algorithmVersion = cursor.getInt(1),
        bootSessionId = cursor.getString(2),
        lastLocationId = cursor.getLong(3),
        lastActivityId = cursor.getLong(4),
        state = cursor.getString(5),
        updatedAtUtcMillis = cursor.getLong(6),
    ) else null }

    @Synchronized
    fun saveDetectorCheckpoint(value: DetectorCheckpoint) {
        db.writableDatabase.insertWithOnConflict("detector_checkpoint", null, ContentValues().apply {
            put("detector", value.detector)
            put("algorithm_version", value.algorithmVersion)
            put("boot_session_id", value.bootSessionId)
            put("last_location_id", value.lastLocationId)
            put("last_activity_id", value.lastActivityId)
            put("state", value.state)
            put("updated_at_utc", value.updatedAtUtcMillis)
        }, SQLiteDatabase.CONFLICT_REPLACE)
    }

    @Synchronized
    override fun derivationCursor(): JourneyDerivationCursor = db.readableDatabase.rawQuery(
        "SELECT location_id,activity_id,event_id FROM journey_derivation_cursor WHERE id=1",
        null,
    ).use { cursor ->
        if (cursor.moveToFirst()) JourneyDerivationCursor(cursor.getLong(0), cursor.getLong(1), cursor.getLong(2))
        else JourneyDerivationCursor()
    }

    private fun derivationItems(): List<JourneyDerivationItem> = db.readableDatabase.rawQuery(
        """SELECT id,kind,state,start_utc,end_utc,anchor_sample_id,result_id,algorithm_version,
            evidence_digest,next_evaluation_utc,attempt_count,last_error,lease_owner,lease_expires_utc,
            result_revision,updated_at_utc FROM journey_derivation_item ORDER BY start_utc,id""".trimIndent(),
        null,
    ).use { cursor -> buildList { while (cursor.moveToNext()) add(cursor.toJourneyDerivationItem()) } }

    // These namespaced checkpoints are disposable queue caches, never raw facts or stay state.
    private fun queueState(): JSONObject = runCatching {
        JSONObject(detectorCheckpoint("derivation-queue")?.state ?: "{}")
    }.getOrElse { JSONObject() }

    private fun saveQueueState(state: JSONObject, now: Long) = saveDetectorCheckpoint(DetectorCheckpoint(
        "derivation-queue", JOURNEY_ALGORITHM_VERSION, "queue", 0, 0, state.toString(), now,
    ))

    private fun inputManifest(id: String): JSONObject? = runCatching {
        detectorCheckpoint("derivation-input:$id")?.takeIf { it.algorithmVersion == JOURNEY_ALGORITHM_VERSION }
            ?.let { JSONObject(it.state) }
    }.getOrNull()

    private fun rememberInput(input: DerivationInputSnapshot) = saveDetectorCheckpoint(DetectorCheckpoint(
        "derivation-input:${input.item.id}", JOURNEY_ALGORITHM_VERSION, "input",
        input.facts.locationHighWaterId, input.facts.activityHighWaterId,
        JSONObject().put("start", input.facts.rangeStartUtcMillis).put("end", input.facts.rangeEndUtcMillis)
            .put("digest", input.digest).put("event", input.facts.events.maxOfOrNull(TrackingEvent::id) ?: 0L)
            .toString(), input.calculationUtcMillis,
    ))

    private fun editFingerprint(): String = stableDerivationHash(buildString {
        // Include values, not only edit IDs: editing an already-protected record invalidates a proposal.
        for (table in listOf("stay_episode_edit", "stay_user_edit", "journey_correction")) {
            append(table)
            val query = if (table == "journey_correction") {
                "SELECT * FROM journey_correction WHERE segment_id NOT LIKE 'gap-fill:%' ORDER BY 1"
            } else {
                "SELECT * FROM $table ORDER BY 1"
            }
            db.readableDatabase.rawQuery(query, null).use { c ->
                while (c.moveToNext()) for (column in 0 until c.columnCount) {
                    val value = if (c.isNull(column)) null else c.getString(column)
                    append('|').append(value?.length ?: -1).append(':').append(value)
                }
            }
        }
    })

    private fun windowFor(item: JourneyDerivationItem, now: Long): DerivationWindow {
        val episode = if (item.kind == DerivationItemKind.STAY) db.readableDatabase.rawQuery(
            "SELECT end_utc,is_ongoing FROM visit_episode WHERE id=? LIMIT 1",
            arrayOf(item.resultId.orEmpty()),
        ).use { if (it.moveToFirst()) it.getLong(0) to (it.getInt(1) != 0) else null } else null
        val cutoff = item.resultId?.let(::historicalCandidateCutoff)
        val completedEnd = episode?.takeUnless { it.second }?.first
        // A later linked fact may legitimately reopen/revise a completed episode. It is a scope
        // hint only; the shared detector and publisher still have to prove the revision.
        val linkedBoundary = if (item.kind == DerivationItemKind.STAY) db.readableDatabase.rawQuery(
            """SELECT MAX(utc_millis) FROM location_sample WHERE id IN (
                SELECT last_inside_sample_id FROM stay_detection WHERE id=? AND state='CONFIRMED_STAY'
                UNION SELECT sample_id FROM tracking_event WHERE stay_id=? AND event_type='STAY_COMPLETED')""",
            arrayOf(item.resultId.orEmpty(), item.resultId.orEmpty()),
        ).use { if (it.moveToFirst() && !it.isNull(0)) it.getLong(0) else null } else null
        val boundedEnd = listOfNotNull(completedEnd, linkedBoundary).maxOrNull()
        val ongoing = episode?.second == true || (episode == null && item.kind == DerivationItemKind.STAY &&
            item.state == DerivationItemState.ACCEPTED)
        return DerivationWindowPolicy.resolve(item, now, if (ongoing) null else boundedEnd, ongoing, cutoff)
    }

    private fun readDerivationFacts(item: JourneyDerivationItem, start: Long, end: Long): JourneyReplaySnapshot {
        val facts = readReplaySnapshot(start, end)
        if (item.kind != DerivationItemKind.STAY || item.resultId == null) return facts
        // Processing time can be far outside the physical interval. A linked event which can
        // invalidate this item must also be included in its canonical input, without reading
        // every location up to that event's processing time.
        val linked = db.readableDatabase.rawQuery(
            """SELECT id,event_type,utc_millis,elapsed_realtime_nanos,sample_id,activity_observation_id,stay_id,reason
                FROM tracking_event WHERE stay_id=? AND event_type IN (
                'STAY_CONFIRMED_AUTOMATIC','STAY_CONFIRMED_USER','STAY_COMPLETED',
                'GEOFENCE_ENTER','GEOFENCE_EXIT','SYSTEM_BOOT') ORDER BY utc_millis,id""",
            arrayOf(item.resultId),
        ).use { c -> buildList { while (c.moveToNext()) add(c.toTrackingEvent()) } }
        return facts.copy(events = (facts.events + linked).distinctBy(TrackingEvent::id)
            .sortedWith(compareBy<TrackingEvent> { it.utcMillis }.thenBy { it.id }))
    }

    private fun freezeInput(item: JourneyDerivationItem, now: Long): DerivationInputSnapshot {
        val window = windowFor(item, now)
        val facts = readDerivationFacts(item, window.startUtcMillis, window.endUtcMillis)
        val evidence = canonicalDerivationEvidence(item, facts)
        val edits = editFingerprint()
        val digest = derivationInputDigest(facts, "$edits|${evidenceDigest(evidence, JOURNEY_ALGORITHM_VERSION)}",
            JOURNEY_ALGORITHM_VERSION)
        return DerivationInputSnapshot(item, facts, evidence, digest, edits, now,
            item.resultId?.let(::historicalCandidateCutoff) != null)
    }

    private fun SQLiteDatabase.replaceEvidence(input: DerivationInputSnapshot) {
        delete("journey_derivation_evidence", "item_id=?", arrayOf(input.item.id))
        input.evidence.forEach { insertOrThrow("journey_derivation_evidence", null, it.toValues()) }
        rememberInput(input)
    }

    /** One transaction captures scope, immutable facts, corrections and dependencies for a claim. */
    @Synchronized
    fun captureDerivationInput(claimed: JourneyDerivationItem, now: Long): DerivationInputSnapshot =
        db.writableDatabase.transaction {
            check(derivationItems().firstOrNull { it.id == claimed.id } == claimed && claimed.leaseOwner != null &&
                (claimed.leaseExpiresUtcMillis ?: 0L) > now) { "stale_claim:${claimed.id}" }
            freezeInput(claimed, now).also { input ->
                replaceEvidence(input)
                insertOrThrow("tracking_event", null, TrackingEvent(
                    type = TrackingEventType.DERIVATION_STARTED, utcMillis = now,
                    reason = "input_frozen|item=${claimed.id}|algorithm=$JOURNEY_ALGORITHM_VERSION" +
                        "|range=${input.facts.rangeStartUtcMillis}..${input.facts.rangeEndUtcMillis}" +
                        "|digest=${input.digest}|dependencies=${input.evidence.size}",
                ).toValues())
            }
        }

    @Synchronized
    override fun selectAndPersistEvidence(snapshot: JourneyReplaySnapshot, nowUtcMillis: Long): Int =
        db.writableDatabase.transaction {
            val before = derivationItems().associateBy(JourneyDerivationItem::id)
            val historicalCutoffs = rawQuery(
                "SELECT stay_id,reason FROM tracking_event WHERE event_type=? ORDER BY id",
                arrayOf(TrackingEventType.CANDIDATE_HANDED_OFF.name),
            ).use { c -> buildMap {
                while (c.moveToNext()) {
                    val id = c.getString(0) ?: continue
                    val cutoff = c.getString(1)?.toLongOrNull() ?: continue
                    put(id, cutoff)
                }
            } }
            // Re-read inside the transaction: discovery, cursor and dependencies see one database generation.
            val discovery = readReplaySnapshot(snapshot.rangeStartUtcMillis, snapshot.rangeEndUtcMillis)
            val ongoingIds = rawQuery(
                "SELECT derivation_item_id FROM visit_episode WHERE is_ongoing=1 AND derivation_item_id IS NOT NULL", null,
            ).use { c -> buildSet { while (c.moveToNext()) add(c.getString(0)) } }
            val selected = DefaultJourneyEvidenceSelector(historicalCutoffs = historicalCutoffs,
                compareEvidenceDigests = false).select(discovery, before.values.toList(), derivationCursor(), nowUtcMillis)
            var changes = 0
            val cursor = derivationCursor()
            selected.items.forEach { candidate ->
                val previous = before[candidate.id]
                // Discovery does not reconstruct every historical input under one global writer lock.
                // Canonical selection + replacement belongs to the per-claim capture transaction.
                if (previous?.leaseOwner != null && (previous.leaseExpiresUtcMillis ?: 0L) > nowUtcMillis) return@forEach
                val checkpoint = detectorCheckpoint("derivation-input:${candidate.id}")
                val manifest = inputManifest(candidate.id)
                val rangeStart = manifest?.takeIf { it.has("start") }?.optLong("start")
                    ?: (candidate.startUtcMillis - DerivationWindowPolicy.CONTEXT_MILLIS)
                val rangeEnd = effectiveEvidenceInvalidationRangeEnd(
                    candidate = candidate,
                    manifestEndUtcMillis = manifest?.takeIf { it.has("end") }?.optLong("end"),
                    historicalCutoffUtcMillis = historicalCutoffs[candidate.resultId],
                    nowUtcMillis = nowUtcMillis,
                )
                val locationMark = checkpoint?.lastLocationId ?: cursor.locationId
                val activityMark = checkpoint?.lastActivityId ?: cursor.activityId
                val eventMark = manifest?.optLong("event") ?: cursor.eventId
                // A frozen manifest bounds the previous calculation, not future progress of an
                // ongoing stay. Only admitted fresh location facts can request its extension.
                val ongoingProgress = candidate.id in ongoingIds && candidate.resultId !in historicalCutoffs &&
                    manifest != null && discovery.locations.any {
                        it.id > locationMark && it.utcMillis > rangeEnd && it.utcMillis <= nowUtcMillis
                    }
                val changed = ongoingProgress || discovery.locations.any { it.id > locationMark && it.utcMillis in rangeStart..rangeEnd } ||
                    discovery.activities.any { it.id > activityMark && it.utcMillis in rangeStart..rangeEnd } ||
                    discovery.events.any { it.id > eventMark && (it.utcMillis in rangeStart..rangeEnd ||
                        (candidate.resultId != null && it.stayId == candidate.resultId)) }
                val missingInput = manifest == null && previous?.state in setOf(
                    DerivationItemState.ACCEPTED, DerivationItemState.FINALIZED)
                val next = when {
                    previous == null -> candidate.copy(leaseOwner = null, leaseExpiresUtcMillis = null)
                    !changed && !missingInput -> previous
                    else -> candidate.copy(state = DerivationItemState.INVALIDATED,
                        nextEvaluationUtcMillis = null, attemptCount = 0, lastError = null,
                        leaseOwner = null, leaseExpiresUtcMillis = null, updatedAtUtcMillis = nowUtcMillis)
                }
                if (previous != next) {
                    changes++
                    insertWithOnConflict("journey_derivation_item", null, next.toValues(), SQLiteDatabase.CONFLICT_REPLACE)
                }
            }
            update("journey_derivation_cursor", ContentValues().apply {
                put("location_id", selected.cursor.locationId); put("activity_id", selected.cursor.activityId)
                put("event_id", selected.cursor.eventId)
            }, "id=1", null)
            changes
        }

    @Synchronized
    override fun claimDueDerivationItems(owner: String, nowUtcMillis: Long, limit: Int): List<JourneyDerivationItem> {
        require(limit in 1..32)
        return db.writableDatabase.transaction {
            val candidates = rawQuery(
                """SELECT id,kind,state,start_utc,end_utc,anchor_sample_id,result_id,algorithm_version,
                    evidence_digest,next_evaluation_utc,attempt_count,last_error,lease_owner,lease_expires_utc,
                    result_revision,updated_at_utc FROM journey_derivation_item
                    WHERE (state IN ('PENDING','PROVISIONAL','INVALIDATED','RETRYABLE_FAILURE')
                        OR (state IN ('ACCEPTED','FINALIZED') AND evidence_digest=''))
                    AND (next_evaluation_utc IS NULL OR next_evaluation_utc<=?)
                    AND (lease_owner IS NULL OR lease_expires_utc IS NULL OR lease_expires_utc<=?)""".trimIndent(),
                arrayOf(nowUtcMillis.toString(), nowUtcMillis.toString()),
            ).use { c -> buildList { while (c.moveToNext()) add(c.toJourneyDerivationItem()) } }.toMutableList()
            val state = queueState()
            val served = state.optJSONObject("served") ?: JSONObject()
            var turn = state.optInt("turn", 0)
            var sequence = state.optLong("sequence", 0)
            val recentStart = nowUtcMillis - 2L * 24 * 60 * 60_000
            val ongoingIds = rawQuery("SELECT derivation_item_id FROM visit_episode WHERE is_ongoing=1", null)
                .use { c -> buildSet { while (c.moveToNext()) if (!c.isNull(0)) add(c.getString(0)) } }
            fun recent(item: JourneyDerivationItem) = item.endUtcMillis >= recentStart ||
                item.state == DerivationItemState.ACCEPTED || item.id in ongoingIds
            val claimed = buildList {
                repeat(limit) {
                    val useRecent = chooseDerivationLane(turn, candidates.any(::recent), candidates.any { !recent(it) })
                    val item = candidates.filter { recent(it) == useRecent }.minWithOrNull(
                        compareBy<JourneyDerivationItem> { served.optLong(it.id, 0) }
                            .thenBy { it.updatedAtUtcMillis }.thenBy { it.id },
                    ) ?: return@repeat
                    val expires = nowUtcMillis + 10 * 60_000L
                    update("journey_derivation_item", ContentValues().apply {
                        put("lease_owner", owner); put("lease_expires_utc", expires); put("updated_at_utc", nowUtcMillis)
                    }, "id=?", arrayOf(item.id))
                    add(item.copy(leaseOwner = owner, leaseExpiresUtcMillis = expires, updatedAtUtcMillis = nowUtcMillis))
                    candidates.remove(item)
                    served.put(item.id, ++sequence)
                    insertOrThrow("tracking_event", null, TrackingEvent(
                        type = TrackingEventType.DERIVATION_STARTED, utcMillis = nowUtcMillis,
                        reason = "claimed|item=${item.id}|lane=${if (useRecent) "recent" else "history"}" +
                            "|sequence=$sequence|lease_until=$expires",
                    ).toValues())
                    turn = (turn + 1) % 3
                }
            }
            state.put("served", served).put("turn", turn).put("sequence", sequence)
            saveQueueState(state, nowUtcMillis)
            claimed
        }
    }

    @Synchronized
    override fun evidenceForItem(itemId: String): List<JourneyDerivationEvidence> = db.readableDatabase.rawQuery(
        """SELECT item_id,fact_type,fact_id,role,utc_millis FROM journey_derivation_evidence
            WHERE item_id=? ORDER BY utc_millis,fact_type,fact_id""".trimIndent(),
        arrayOf(itemId),
    ).use { cursor -> buildList {
        while (cursor.moveToNext()) add(JourneyDerivationEvidence(
            itemId = cursor.getString(0), factType = enumOrUnknown(cursor.getString(1), DerivationFactType.EVENT),
            factId = cursor.getLong(2), role = enumOrUnknown(cursor.getString(3), DerivationEvidenceRole.BOUNDARY),
            utcMillis = cursor.getLong(4),
        ))
    } }

    @Synchronized
    override fun completeDerivationItem(evaluation: IncrementalDerivationEvaluation, nowUtcMillis: Long) {
        publish(evaluation, nowUtcMillis)
    }

    @Synchronized
    override fun publish(evaluation: IncrementalDerivationEvaluation, nowUtcMillis: Long) {
        try {
        db.writableDatabase.transaction {
            val item = evaluation.item
            val current = rawQuery(
                """SELECT id,kind,state,start_utc,end_utc,anchor_sample_id,result_id,algorithm_version,
                    evidence_digest,next_evaluation_utc,attempt_count,last_error,lease_owner,lease_expires_utc,
                    result_revision,updated_at_utc FROM journey_derivation_item WHERE id=?""".trimIndent(),
                arrayOf(item.id),
            ).use { cursor -> if (cursor.moveToFirst()) cursor.toJourneyDerivationItem() else null }
            check(current != null && current.leaseOwner != null && current.leaseOwner == item.leaseOwner &&
                (current.leaseExpiresUtcMillis ?: 0L) > nowUtcMillis &&
                item.algorithmVersion == JOURNEY_ALGORITHM_VERSION && current == evaluation.claimedItem
            ) { "stale_claim:${item.id}" }
            val input = requireNotNull(evaluation.input)
            evaluation.generation?.let { generation ->
                check(generation.item == current && generation.facts == input &&
                    generation.editFingerprint == editFingerprint() &&
                    generation.evidence.toSet() == evidenceForItem(item.id).toSet() &&
                    generation.digest == inputManifest(item.id)?.optString("digest") &&
                    item.evidenceDigest == generation.digest) { "stale_input:generation:${item.id}" }
            }
            val historicalCutoff = current.resultId?.let { historicalCandidateCutoff(it) }
            check(historicalCutoff == null || input.rangeEndUtcMillis <= historicalCutoff) {
                "stale_input:historical_scope:${item.id}"
            }
            val currentInput = evaluation.generation?.let {
                readDerivationFacts(it.item, input.rangeStartUtcMillis, input.rangeEndUtcMillis)
            } ?: readReplaySnapshot(input.rangeStartUtcMillis, input.rangeEndUtcMillis)
            check(currentInput == input) {
                "stale_input:${item.id}"
            }
            val previousEnd = if (item.kind == DerivationItemKind.STAY) rawQuery(
                "SELECT end_utc,algorithm_version FROM visit_episode WHERE id=? AND is_ongoing=0 LIMIT 1",
                arrayOf(item.resultId ?: ""),
            ).use { if (it.moveToFirst()) it.getLong(0) to it.getInt(1) else null } else null
            val preserveCompleted = wouldDegradeCompletedStay(previousEnd != null, evaluation.episodes) &&
                evaluation.episodes.none {
                    previousEnd != null && previousEnd.second < JOURNEY_ALGORITHM_VERSION &&
                        canReopenCompletedStay(it, previousEnd.first, input)
                }
            val movementProposals = evaluation.segments.filter { it.kind == SegmentKind.MOVEMENT }
            val allowedMovements = movementProposals.filter { movementRespectsConfirmedStays(it, input) }
            val blockedMovement = movementProposals.isNotEmpty() && allowedMovements.isEmpty()
            val refuted = item.kind == DerivationItemKind.MOVEMENT &&
                evaluation.disposition == DerivationDisposition.REFUTED && movementProposals.isEmpty() &&
                canRefuteMovementRange(input, item.startUtcMillis, item.endUtcMillis)
            val retractedIds = if (refuted) rawQuery(
                "SELECT id FROM movement_proposal WHERE derivation_item_id=? AND inference_source='ALGORITHM'",
                arrayOf(item.id),
            ).use { cursor -> buildList { while (cursor.moveToNext()) add(cursor.getString(0)) } } else emptyList()
            if (refuted) {
                for (id in retractedIds) {
                    delete("movement_proposal_coverage", "segment_id=?", arrayOf(id))
                    delete("movement_proposal", "id=? AND inference_source='ALGORITHM'", arrayOf(id))
                }
                reconcilePublishedMovements(nowUtcMillis)
            }
            val accepted = if (preserveCompleted || blockedMovement) item.copy(
                state = DerivationItemState.PROVISIONAL,
                resultRevision = current.resultRevision,
                nextEvaluationUtcMillis = Long.MAX_VALUE,
            ) else if (refuted && retractedIds.isNotEmpty()) item.copy(
                resultRevision = current.resultRevision + 1,
            ) else item
            if (!preserveCompleted && (evaluation.episodes.isNotEmpty() || evaluation.segments.isNotEmpty())) {
                if (item.kind == DerivationItemKind.STAY) {
                    evaluation.episodes.forEach { episode ->
                        insertWithOnConflict("visit_episode", null, episode.copy(derivationItemId = item.id).toValues(),
                            SQLiteDatabase.CONFLICT_REPLACE)
                    }
                    replaceStayProposals(item, evaluation.segments.filter { it.kind == SegmentKind.STAY })
                    reconcilePublishedStays(nowUtcMillis)
                }
                replaceMovementProposals(item.id, allowedMovements)
                reconcilePublishedMovements(nowUtcMillis)
            }
            insertWithOnConflict("journey_derivation_item", null, accepted.copy(
                leaseOwner = null, leaseExpiresUtcMillis = null, updatedAtUtcMillis = nowUtcMillis,
            ).toValues(), SQLiteDatabase.CONFLICT_REPLACE)
            insertOrThrow("tracking_event", null, TrackingEvent(
                type = TrackingEventType.DERIVATION_COMPLETED,
                utcMillis = nowUtcMillis,
                stayId = item.resultId.takeIf { item.kind == DerivationItemKind.STAY },
                reason = "item=${item.id}|range=${input.rangeStartUtcMillis}..${input.rangeEndUtcMillis}" +
                    "|location=${input.locationHighWaterId}|activity=${input.activityHighWaterId}" +
                    "|event=${input.events.maxOfOrNull(TrackingEvent::id) ?: 0L}|digest=${item.evidenceDigest}" +
                    "|dependencies=${evaluation.generation?.evidence?.size ?: evidenceForItem(item.id).size}" +
                    "|algorithm=${accepted.algorithmVersion}|revision=${accepted.resultRevision}|state=${accepted.state}" +
                    "|reviewed_end_events=${evaluation.episodes.mapNotNull(VisitEpisode::reviewedEndEventId).joinToString(",")}" +
                    "|reason=${when {
                        refuted -> "automatic_movement_refuted_by_spatial_stay"
                        preserveCompleted -> "completed_stay_retained_insufficient_continuity"
                        blockedMovement -> "movement_retained_unproven_departure"
                        evaluation.segments.isEmpty() -> "insufficient_evidence_retained"
                        previousEnd != null && evaluation.episodes.any(VisitEpisode::isOngoing) -> "legacy_end_reopened"
                        else -> "reconciled_proposal"
                    }}" +
                    "|disposition=${evaluation.disposition}|retracted=${retractedIds.sorted().joinToString(",")}" +
                    "|unresolved=${evaluation.unresolvedRanges.joinToString(",") { "${it.first}..${it.last}" }}" +
                    "|proposed=${evaluation.segments.joinToString(",") { it.id }}",
            ).toValues())
            execSQL(
                """UPDATE journey_derivation_state SET rebuild_required=CASE WHEN EXISTS(
                    SELECT 1 FROM journey_derivation_item
                    WHERE algorithm_version<>$JOURNEY_ALGORITHM_VERSION
                       OR state IN ('INVALIDATED','RETRYABLE_FAILURE')
                ) THEN 1 ELSE 0 END WHERE id=1""".trimIndent(),
            )
        }
        } catch (error: IllegalStateException) {
            if (error.message?.startsWith("stale_") == true) insertTrackingEvent(TrackingEvent(
                type = TrackingEventType.DERIVATION_FAILED, utcMillis = nowUtcMillis,
                reason = "proposal_rejected|${error.message}",
            ))
            throw error
        }
    }

    private fun SQLiteDatabase.replaceStayProposals(item: JourneyDerivationItem, segments: List<JourneySegment>) {
        if (segments.isEmpty()) return
        delete("stay_proposal", "derivation_item_id=?", arrayOf(item.id))
        val logicalId = item.resultId
        if (logicalId != null) delete("stay_proposal",
            "derivation_item_id IS NULL AND (id=? OR episode_id=?)", arrayOf(logicalId, logicalId))
        val uniqueSlices = segments.sortedWith(
            compareByDescending<JourneySegment> { it.revision }.thenByDescending { it.confidence }
                .thenBy { it.startUtcMillis }.thenByDescending { it.endUtcMillis },
        ).distinctBy(JourneySegment::id)
        for (segment in uniqueSlices) {
            insertOrThrow("stay_proposal", null, segment.copy(derivationItemId = item.id).toValues())
        }
    }

    private fun SQLiteDatabase.reconcilePublishedStays(nowUtcMillis: Long) {
        val pinned = rawQuery(
            """SELECT segment_id FROM stay_user_edit WHERE suppressed=0
                UNION SELECT episode_id FROM stay_episode_edit WHERE suppressed=0
                UNION SELECT stay_id FROM tracking_event WHERE event_type='STAY_CONFIRMED_USER'""".trimIndent(), null,
        ).use { cursor -> buildSet {
            while (cursor.moveToNext()) if (!cursor.isNull(0)) add(cursor.getString(0))
        } }
        val occupied = rawQuery(
            """SELECT start_utc,end_utc FROM journey_segment WHERE kind='MOVEMENT' AND inference_source='USER_CORRECTION'
                UNION SELECT corrected_start_utc,corrected_end_utc FROM journey_correction
                WHERE corrected_motion_type IS NOT NULL AND segment_id NOT LIKE 'gap-fill:%'
                    AND corrected_start_utc IS NOT NULL
                    AND corrected_end_utc IS NOT NULL""".trimIndent(), null,
        ).use { cursor -> buildList { while (cursor.moveToNext()) add(cursor.getLong(0) to cursor.getLong(1)) } }.toMutableList()
        val proposals = readSegments(this, "stay_proposal", Long.MIN_VALUE, Long.MAX_VALUE)
        val byEpisodeAndOwner = proposals.groupBy { (it.episodeId ?: it.id) to it.derivationItemId }
        val preferred = byEpisodeAndOwner.entries.groupBy { it.key.first }.values.map { alternatives ->
            alternatives.sortedWith(
                compareByDescending<Map.Entry<Pair<String, String?>, List<JourneySegment>>> {
                    it.key.second == "stay:${it.key.first}"
                }.thenByDescending { it.value.maxOf(JourneySegment::algorithmVersion) }
                    .thenByDescending { it.value.maxOf(JourneySegment::confidence) }
                    .thenBy { it.key.second.orEmpty() },
            ).first()
        }
        val next = preferred.sortedWith(
            compareByDescending<Map.Entry<Pair<String, String?>, List<JourneySegment>>> { (key, slices) ->
                val id = key.first
                id in pinned || slices.any { it.id in pinned || it.inferenceSource == SegmentInferenceSource.USER_CORRECTION }
            }.thenByDescending { it.value.maxOf(JourneySegment::confidence) }
                .thenByDescending { it.value.maxOf(JourneySegment::algorithmVersion) }
                .thenBy { it.value.minOf(JourneySegment::startUtcMillis) }
                .thenBy { it.key.first }.thenBy { it.key.second.orEmpty() },
        ).flatMap { (_, slices) ->
            // A stay's daily slices share its identity. Choose the episode as a unit.
            if (slices.any { slice -> occupied.any { (start, end) ->
                    start < slice.endUtcMillis && end > slice.startUtcMillis
                } }) emptyList()
            else slices.also { group -> group.forEach { occupied += it.startUtcMillis to it.endUtcMillis } }
        }.associateBy(JourneySegment::id)
        next.values.filter { it.episodeId != null }.groupBy { it.episodeId }.forEach { (episodeId, slices) ->
            val first = slices.minBy(JourneySegment::startUtcMillis)
            val last = slices.maxBy(JourneySegment::endUtcMillis)
            update("visit_episode", ContentValues().apply {
                put("start_utc", first.startUtcMillis); put("end_utc", last.endUtcMillis)
                put("is_ongoing", if (last.isOngoing) 1 else 0)
                put("confidence", first.confidence); put("algorithm_version", first.algorithmVersion)
                put("revision", first.revision); put("derivation_item_id", first.derivationItemId)
            }, "id=?", arrayOf(requireNotNull(episodeId)))
        }
        val existing = readSegments(this, "journey_segment", Long.MIN_VALUE, Long.MAX_VALUE)
            .filter { it.kind == SegmentKind.STAY }.associateBy(JourneySegment::id)
        val removed = existing.keys - next.keys
        val changed = next.values.filter { existing[it.id] != it }
        for (id in removed) {
            delete("movement_coverage_span", "segment_id=?", arrayOf(id))
            delete("segment_location", "segment_id=?", arrayOf(id))
            delete("stay_region", "segment_id=?", arrayOf(id))
            delete("checkin_segment_link", "segment_id=?", arrayOf(id))
            delete("journey_segment", "id=?", arrayOf(id))
        }
        for (segment in changed) {
            insertWithOnConflict("journey_segment", null, segment.toValues(), SQLiteDatabase.CONFLICT_REPLACE)
            segment.simplifiedRoute.firstOrNull()?.let { center ->
                insertWithOnConflict("stay_region", null, ContentValues().apply {
                    put("segment_id", segment.id)
                    put("center_latitude", center.latitude); put("center_longitude", center.longitude)
                    put("radius_meters", StayDetectionConfig().stayRadiusMeters)
                    put("place_match_state", "UNMATCHED")
                }, SQLiteDatabase.CONFLICT_IGNORE)
            }
            val anchor = rawQuery("SELECT anchor_sample_id FROM visit_episode WHERE id=?",
                arrayOf(segment.episodeId ?: segment.id)).use { if (it.moveToFirst()) it.getLong(0) else null }
            if (anchor != null) {
                if (DeveloperFeatureGate.lifeJourneyEnabled) {
                    val accuracy = rawQuery("SELECT horizontal_accuracy FROM location_sample WHERE id=?",
                        arrayOf(anchor.toString())).use { if (it.moveToFirst()) it.getFloat(0) else null }
                    android.util.Log.d("BeenJourney", "stay=${segment.episodeId ?: segment.id}|" +
                        formatLifeJourneyDeveloperAnnotation(accuracy, segment.confidence))
                }
                delete("segment_location", "segment_id=?", arrayOf(segment.id))
                insertOrThrow("segment_location", null, ContentValues().apply {
                    put("segment_id", segment.id); put("sample_id", anchor); put("sequence", 0)
                })
            }
        }
        if (removed.isNotEmpty() || changed.isNotEmpty()) insertOrThrow("tracking_event", null, TrackingEvent(
            type = TrackingEventType.DERIVATION_COMPLETED, utcMillis = nowUtcMillis,
            reason = "stay_reconciled|superseded=${removed.sorted().joinToString(",")}|" +
                "published=${changed.map(JourneySegment::id).sorted().joinToString(",")}",
        ).toValues())
    }

    private fun SQLiteDatabase.replaceMovementProposals(owner: String, segments: List<JourneySegment>) {
        if (segments.isEmpty()) return
        execSQL("""DELETE FROM movement_proposal_coverage WHERE segment_id IN
            (SELECT id FROM movement_proposal WHERE derivation_item_id=?)""", arrayOf(owner))
        delete("movement_proposal", "derivation_item_id=?", arrayOf(owner))
        segments.forEach { segment ->
            val proposal = segment.copy(id = "$owner:${segment.id}", derivationItemId = owner)
            insertOrThrow("movement_proposal", null, proposal.toValues())
            proposal.coverageSpans.forEachIndexed { index, span ->
                insertOrThrow("movement_proposal_coverage", null,
                    span.copy(id = "${proposal.id}:coverage:$index", segmentId = proposal.id, sequence = index).toValues())
            }
        }
    }

    private fun SQLiteDatabase.reconcilePublishedMovements(nowUtcMillis: Long) {
        val proposals = readSegments(this, "movement_proposal", Long.MIN_VALUE, Long.MAX_VALUE)
            .let { attachCoverageSpans(it, "movement_proposal_coverage") }
        val protected = rawQuery(
            """SELECT start_utc,end_utc FROM journey_segment WHERE kind='STAY' OR
                (kind='MOVEMENT' AND inference_source='USER_CORRECTION')
                UNION SELECT corrected_start_utc,corrected_end_utc FROM journey_correction
                WHERE corrected_motion_type IS NOT NULL AND segment_id NOT LIKE 'gap-fill:%'
                    AND corrected_start_utc IS NOT NULL
                    AND corrected_end_utc IS NOT NULL""".trimIndent(), null,
        ).use { cursor -> buildList { while (cursor.moveToNext()) add(cursor.getLong(0) to cursor.getLong(1)) } }
        val next = reconcileMovementProposals(proposals, protected).associateBy(JourneySegment::id)
        val existing = readSegments(this, "journey_segment", Long.MIN_VALUE, Long.MAX_VALUE)
            .filter { it.kind == SegmentKind.MOVEMENT && it.inferenceSource == SegmentInferenceSource.ALGORITHM }
            .let { attachCoverageSpans(it) }.associateBy(JourneySegment::id)
        val replacedIds = existing.keys - next.keys
        val changedIds = mutableListOf<String>()
        for (id in replacedIds) {
            delete("movement_coverage_span", "segment_id=?", arrayOf(id))
            delete("segment_location", "segment_id=?", arrayOf(id))
            delete("journey_segment", "id=?", arrayOf(id))
        }
        for (segment in next.values) {
            val normalized = segment.copy(coverageSpans = segment.coverageSpans.mapIndexed { index, span ->
                span.copy(id = "${segment.id}:coverage:$index", segmentId = segment.id, sequence = index)
            })
            if (existing[segment.id] == normalized) continue
            changedIds += segment.id
            insertWithOnConflict("journey_segment", null, normalized.toValues(), SQLiteDatabase.CONFLICT_REPLACE)
            replaceCoverage(normalized)
        }
        if (replacedIds.isNotEmpty() || changedIds.isNotEmpty()) {
            insertOrThrow("tracking_event", null, TrackingEvent(
                type = TrackingEventType.DERIVATION_COMPLETED, utcMillis = nowUtcMillis,
                reason = "timeline_changed|evidence_priority_or_protected_interval|" +
                    "superseded=${replacedIds.sorted().joinToString(",")}|" +
                    "published=${changedIds.sorted().joinToString(",")}",
            ).toValues())
        }
    }

    fun derivationDiagnostics(nowUtcMillis: Long): Map<String, Long> {
        val sql = """SELECT
            COALESCE((SELECT MAX(received_at_utc) FROM location_ingest_metadata),0),
            COALESCE((SELECT MAX(MAX(utc_millis,received_at_utc)) FROM activity_observation),0),
            (SELECT COUNT(*) FROM journey_derivation_item WHERE state IN ('PENDING','PROVISIONAL','INVALIDATED','RETRYABLE_FAILURE')),
            COALESCE((SELECT MIN(updated_at_utc) FROM journey_derivation_item WHERE state IN ('PENDING','PROVISIONAL','INVALIDATED','RETRYABLE_FAILURE')),0),
            (SELECT COUNT(*) FROM journey_derivation_item WHERE state='PROVISIONAL' AND end_utc>?),
            (SELECT COUNT(*) FROM journey_derivation_item WHERE state='PROVISIONAL' AND end_utc<=? AND end_utc>?),
            (SELECT COUNT(*) FROM journey_derivation_item WHERE state='PROVISIONAL' AND end_utc<=?),
            (SELECT COUNT(*) FROM tracking_event WHERE reason LIKE 'proposal_rejected|%')""".trimIndent()
        val day = nowUtcMillis - 86_400_000L
        val week = nowUtcMillis - 7 * 86_400_000L
        return db.readableDatabase.rawQuery(sql, arrayOf(day, day, week, week).map(Long::toString).toTypedArray()).use {
            check(it.moveToFirst())
            val oldest = it.getLong(3)
            mapOf("last_location_write" to it.getLong(0), "last_activity_write" to it.getLong(1),
                "pending" to it.getLong(2), "oldest_wait_ms" to if (oldest == 0L) 0 else (nowUtcMillis - oldest).coerceAtLeast(0),
                "provisional_under_day" to it.getLong(4), "provisional_day_to_week" to it.getLong(5),
                "provisional_week_or_more" to it.getLong(6), "rejected_proposals" to it.getLong(7))
        }
    }

    @Synchronized
    override fun failDerivationItem(item: JourneyDerivationItem, error: Throwable, nowUtcMillis: Long) {
        val attempt = item.attemptCount + 1
        val updated = db.writableDatabase.update("journey_derivation_item", ContentValues().apply {
            put("state", DerivationItemState.RETRYABLE_FAILURE.name); put("attempt_count", attempt)
            put("last_error", error.stackTraceToString().take(2_000))
            put("next_evaluation_utc", nowUtcMillis + retryDelayMillis(item.attemptCount))
            putNull("lease_owner"); putNull("lease_expires_utc"); put("updated_at_utc", nowUtcMillis)
        }, "id=? AND lease_owner=?", arrayOf(item.id, item.leaseOwner.orEmpty()))
        if (updated == 1) insertTrackingEvent(TrackingEvent(
            type = TrackingEventType.DERIVATION_FAILED,
            utcMillis = nowUtcMillis,
            stayId = item.resultId.takeIf { item.kind == DerivationItemKind.STAY },
            reason = "item=${item.id}|algorithm=${item.algorithmVersion}|attempt=$attempt" +
                "|retry_after=${nowUtcMillis + retryDelayMillis(item.attemptCount)}" +
                "|digest=${inputManifest(item.id)?.optString("digest")}|${error.message}",
        ))
    }

    @Synchronized
    override fun hasDueDerivationItems(nowUtcMillis: Long): Boolean = db.readableDatabase.rawQuery(
        """SELECT 1 FROM journey_derivation_item WHERE (state IN ('PENDING','PROVISIONAL','INVALIDATED','RETRYABLE_FAILURE')
            OR (state IN ('ACCEPTED','FINALIZED') AND evidence_digest=''))
            AND (next_evaluation_utc IS NULL OR next_evaluation_utc<=?)
            AND (lease_owner IS NULL OR lease_expires_utc IS NULL OR lease_expires_utc<=?) LIMIT 1""".trimIndent(),
        arrayOf(nowUtcMillis.toString(), nowUtcMillis.toString()),
    ).use(android.database.Cursor::moveToFirst)

    @Synchronized
    override fun invalidateForAlgorithm(algorithmVersion: Int, nowUtcMillis: Long): Int = db.writableDatabase.update(
        "journey_derivation_item",
        ContentValues().apply {
            put("state", DerivationItemState.INVALIDATED.name); putNull("next_evaluation_utc")
            put("algorithm_version", algorithmVersion)
            put("attempt_count", 0); putNull("last_error"); putNull("lease_owner"); putNull("lease_expires_utc")
            put("updated_at_utc", nowUtcMillis)
        },
        "algorithm_version<>?", arrayOf(algorithmVersion.toString()),
    )

    @Synchronized
    override fun invalidateRange(startUtcMillis: Long, endUtcMillis: Long, nowUtcMillis: Long): Int = db.writableDatabase.update(
        "journey_derivation_item",
        ContentValues().apply {
            put("state", DerivationItemState.INVALIDATED.name); putNull("next_evaluation_utc")
            put("attempt_count", 0); putNull("last_error"); putNull("lease_owner"); putNull("lease_expires_utc")
            put("updated_at_utc", nowUtcMillis)
        },
        "start_utc<=? AND end_utc>=?", arrayOf(endUtcMillis.toString(), startUtcMillis.toString()),
    )

    @Synchronized
    override fun segmentsForDay(date: LocalDate, zoneId: ZoneId): List<JourneySegment> {
        val start = date.atStartOfDay(zoneId).toInstant().toEpochMilli()
        val end = date.plusDays(1).atStartOfDay(zoneId).toInstant().toEpochMilli() - 1
        return segmentsBetween(start, end)
    }

    @Synchronized
    fun segmentsBetween(startUtcMillis: Long, endUtcMillis: Long): List<JourneySegment> =
        readSegments(db.readableDatabase, "journey_segment", startUtcMillis, endUtcMillis)
            .let { attachCoverageSpans(it) }

    private fun readSegments(database: SQLiteDatabase, table: String, start: Long, end: Long): List<JourneySegment> =
        database.rawQuery(
            """SELECT id,start_utc,end_utc,kind,motion_type,confidence,distance_meters,
                algorithm_version,revision,inference_source,simplified_route,is_ongoing,
                episode_id,local_date,zone_id,derivation_item_id,minimum_distance_meters,
                start_boundary_quality,end_boundary_quality FROM $table
                WHERE start_utc<=? AND end_utc>=? ORDER BY start_utc""".trimIndent(),
            arrayOf(end.toString(), start.toString()),
        ).use { cursor -> buildList { while (cursor.moveToNext()) add(cursor.toJourneySegment()) } }

    private fun attachCoverageSpans(segments: List<JourneySegment>, table: String = "movement_coverage_span"): List<JourneySegment> {
        if (segments.isEmpty()) return segments
        val ids = segments.map(JourneySegment::id)
        val spans = ids.chunked(500).flatMap { chunk ->
            val placeholders = chunk.joinToString(",") { "?" }
            db.readableDatabase.rawQuery(
            """SELECT id,segment_id,sequence,start_utc,end_utc,coverage_type,confidence,
                start_sample_id,end_sample_id,observed_distance_meters,minimum_distance_meters,
                start_boundary_quality,end_boundary_quality,geometry
                FROM $table WHERE segment_id IN ($placeholders)
                ORDER BY segment_id,sequence""".trimIndent(),
            chunk.toTypedArray(),
        ).use { cursor -> buildList { while (cursor.moveToNext()) add(cursor.toMovementCoverageSpan()) } }
        }.groupBy(MovementCoverageSpan::segmentId)
        return segments.map { it.copy(coverageSpans = spans[it.id].orEmpty()) }
    }

    @Synchronized
    fun stayRegions(segmentIds: Collection<String>): Map<String, StayRegion> {
        if (segmentIds.isEmpty()) return emptyMap()
        val placeholders = segmentIds.joinToString(",") { "?" }
        return db.readableDatabase.rawQuery(
            """SELECT segment_id,center_latitude,center_longitude,radius_meters,place_name,place_match_state
                FROM stay_region WHERE segment_id IN ($placeholders)""".trimIndent(),
            segmentIds.toTypedArray(),
        ).use { cursor -> buildMap {
            while (cursor.moveToNext()) put(
                cursor.getString(0),
                StayRegion(cursor.getString(0), cursor.getDouble(1), cursor.getDouble(2), cursor.getDouble(3), cursor.getString(4), cursor.getString(5)),
            )
        } }
    }

    @Synchronized
    fun stayAnchorAccuracies(segmentIds: Collection<String>): Map<String, Float> {
        if (segmentIds.isEmpty()) return emptyMap()
        val placeholders = segmentIds.joinToString(",") { "?" }
        return db.readableDatabase.rawQuery(
            """SELECT sl.segment_id,ls.horizontal_accuracy
                FROM segment_location sl
                JOIN location_sample ls ON ls.id=sl.sample_id
                WHERE sl.segment_id IN ($placeholders)
                ORDER BY sl.segment_id,sl.sequence""".trimIndent(),
            segmentIds.toTypedArray(),
        ).use { cursor -> buildMap {
            while (cursor.moveToNext()) putIfAbsent(cursor.getString(0), cursor.getFloat(1))
        } }
    }

    @Synchronized
    fun replaceCheckInLinks(links: List<CheckInSegmentLink>, segmentIds: Collection<String>) {
        db.writableDatabase.transaction {
            segmentIds.forEach { delete("checkin_segment_link", "segment_id=?", arrayOf(it)) }
            links.forEach { link -> insertWithOnConflict("checkin_segment_link", null, link.toValues(), SQLiteDatabase.CONFLICT_REPLACE) }
        }
    }

    @Synchronized
    fun saveCorrection(correction: JourneyCorrection) {
        db.writableDatabase.insertWithOnConflict(
            "journey_correction",
            null,
            correction.toValues(),
            SQLiteDatabase.CONFLICT_REPLACE,
        )
    }

    @Synchronized
    fun correctMovement(segment: JourneySegment, motionType: MotionType, nowUtcMillis: Long = System.currentTimeMillis()) {
        require(segment.kind == SegmentKind.MOVEMENT)
        db.writableDatabase.transaction {
            insertWithOnConflict(
                "journey_correction",
                null,
                JourneyCorrection(
                    id = "movement-correction-${segment.id}-$nowUtcMillis",
                    segmentId = segment.id,
                    correctedMotionType = motionType,
                    correctedStartUtcMillis = segment.startUtcMillis,
                    correctedEndUtcMillis = segment.endUtcMillis,
                    createdAtUtcMillis = nowUtcMillis,
                ).toValues(),
                SQLiteDatabase.CONFLICT_REPLACE,
            )
            update(
                "journey_segment",
                ContentValues().apply {
                    put("motion_type", motionType.name)
                    put("confidence", 100)
                    put("inference_source", SegmentInferenceSource.USER_CORRECTION.name)
                    put("revision", segment.revision + 1)
                },
                "id=? AND kind='MOVEMENT'",
                arrayOf(segment.id),
            )
        }
    }

    @Synchronized
    fun stayUserEdits(segmentIds: Collection<String>): Map<String, StayUserEdit> {
        if (segmentIds.isEmpty()) return emptyMap()
        val placeholders = segmentIds.joinToString(",") { "?" }
        val direct = db.readableDatabase.rawQuery(
            """SELECT segment_id,name,arrival_utc,latitude,longitude,accuracy_meters,provider,address,
                place_id,original_url,canonical_url,resolution_state,stay_duration_seconds,suppressed,updated_at_utc
                FROM stay_user_edit WHERE segment_id IN ($placeholders)""".trimIndent(),
            segmentIds.toTypedArray(),
        ).use { cursor -> buildMap {
            while (cursor.moveToNext()) put(cursor.getString(0), StayUserEdit(
                segmentId = cursor.getString(0), name = cursor.getString(1), arrivalUtcMillis = cursor.getLong(2),
                latitude = cursor.getDouble(3), longitude = cursor.getDouble(4), accuracyMeters = cursor.getFloat(5),
                provider = enumOrUnknown(cursor.getString(6), PlaceProvider.MANUAL), address = cursor.getString(7),
                placeId = cursor.getString(8), originalUrl = cursor.getString(9), canonicalUrl = cursor.getString(10),
                resolutionState = enumOrUnknown(cursor.getString(11), PlaceResolutionState.MANUAL_CONFIRMATION),
                stayDurationSeconds = if (cursor.isNull(12)) null else cursor.getLong(12),
                suppressed = cursor.getInt(13) != 0, updatedAtUtcMillis = cursor.getLong(14),
            ))
        } }
        val segmentMetaById = db.readableDatabase.rawQuery(
            "SELECT id,episode_id,start_utc FROM journey_segment WHERE id IN ($placeholders) AND episode_id IS NOT NULL",
            segmentIds.toTypedArray(),
        ).use { cursor -> buildMap { while (cursor.moveToNext()) put(cursor.getString(0), cursor.getString(1) to cursor.getLong(2)) } }
        val episodeIds = segmentMetaById.values.map { it.first }.toSet()
        if (episodeIds.isEmpty()) return direct
        val episodePlaceholders = episodeIds.joinToString(",") { "?" }
        val shared = db.readableDatabase.rawQuery(
            """SELECT episode_id,name,arrival_utc,latitude,longitude,accuracy_meters,provider,address,
                place_id,original_url,canonical_url,resolution_state,stay_duration_seconds,suppressed,updated_at_utc
                FROM stay_episode_edit WHERE episode_id IN ($episodePlaceholders)""".trimIndent(),
            episodeIds.toTypedArray(),
        ).use { cursor -> buildMap {
            while (cursor.moveToNext()) put(cursor.getString(0), StayUserEdit(
                segmentId = cursor.getString(0), name = cursor.getString(1), arrivalUtcMillis = cursor.getLong(2),
                latitude = cursor.getDouble(3), longitude = cursor.getDouble(4), accuracyMeters = cursor.getFloat(5),
                provider = enumOrUnknown(cursor.getString(6), PlaceProvider.MANUAL), address = cursor.getString(7),
                placeId = cursor.getString(8), originalUrl = cursor.getString(9), canonicalUrl = cursor.getString(10),
                resolutionState = enumOrUnknown(cursor.getString(11), PlaceResolutionState.MANUAL_CONFIRMATION),
                stayDurationSeconds = if (cursor.isNull(12)) null else cursor.getLong(12),
                suppressed = cursor.getInt(13) != 0, updatedAtUtcMillis = cursor.getLong(14),
            ))
        } }
        return buildMap {
            segmentIds.forEach { segmentId ->
                val meta = segmentMetaById[segmentId]
                if (meta != null) {
                    val (episodeId, segmentStartUtc) = meta
                    shared[episodeId]?.let { episodeEdit ->
                        put(
                            segmentId,
                            resolveEpisodeSharedStayEdit(
                                segmentId = segmentId,
                                segmentStartUtcMillis = segmentStartUtc,
                                sharedEpisodeEdit = episodeEdit,
                                directSliceEdit = direct[segmentId],
                            ),
                        )
                        return@forEach
                    }
                }
                direct[segmentId]?.let { put(segmentId, it) }
            }
        }
    }

    @Synchronized
    fun saveStayUserEdit(value: StayUserEdit) {
        val values = ContentValues().apply {
            put("segment_id", value.segmentId); put("name", value.name.trim()); put("arrival_utc", value.arrivalUtcMillis)
            put("latitude", value.latitude); put("longitude", value.longitude); put("accuracy_meters", value.accuracyMeters)
            put("provider", value.provider.name); put("address", value.address); put("place_id", value.placeId)
            put("original_url", value.originalUrl); put("canonical_url", value.canonicalUrl)
            put("resolution_state", value.resolutionState.name)
            if (value.stayDurationSeconds == null) putNull("stay_duration_seconds") else put("stay_duration_seconds", value.stayDurationSeconds)
            put("suppressed", if (value.suppressed) 1 else 0); put("updated_at_utc", value.updatedAtUtcMillis)
        }
        db.writableDatabase.transaction {
            insertWithOnConflict("stay_user_edit", null, values, SQLiteDatabase.CONFLICT_REPLACE)
            val episode = rawQuery(
                """SELECT js.episode_id,ve.start_utc FROM journey_segment js
                    LEFT JOIN visit_episode ve ON ve.id=js.episode_id WHERE js.id=? LIMIT 1""".trimIndent(),
                arrayOf(value.segmentId),
            ).use { cursor -> if (cursor.moveToFirst() && !cursor.isNull(0)) cursor.getString(0) to cursor.getLong(1) else null }
            if (episode != null) {
                insertWithOnConflict("stay_episode_edit", null, ContentValues(values).apply {
                    remove("segment_id")
                    put("episode_id", episode.first)
                    put("arrival_utc", episode.second)
                    // Slice durations belong to individual daily slices, never shared across days.
                    putNull("stay_duration_seconds")
                }, SQLiteDatabase.CONFLICT_REPLACE)
            }
        }
    }

    @Synchronized
    fun suppressStay(segment: JourneySegment, region: StayRegion?) {
        val existing = stayUserEdits(listOf(segment.id))[segment.id]
        saveStayUserEdit(existing?.copy(suppressed = true, updatedAtUtcMillis = System.currentTimeMillis()) ?: StayUserEdit(
            segmentId = segment.id, name = region?.placeName ?: "停留", arrivalUtcMillis = segment.startUtcMillis,
            latitude = region?.centerLatitude ?: segment.simplifiedRoute.firstOrNull()?.latitude ?: 0.0,
            longitude = region?.centerLongitude ?: segment.simplifiedRoute.firstOrNull()?.longitude ?: 0.0,
            accuracyMeters = region?.radiusMeters?.toFloat() ?: 0f, suppressed = true,
        ))
    }

    fun suppressMovement(segment: JourneySegment) {
        val existing = stayUserEdits(listOf(segment.id))[segment.id]
        saveStayUserEdit(existing?.copy(suppressed = true, updatedAtUtcMillis = System.currentTimeMillis()) ?: StayUserEdit(
            segmentId = segment.id,
            name = "",
            arrivalUtcMillis = segment.startUtcMillis,
            latitude = segment.simplifiedRoute.firstOrNull()?.latitude ?: 0.0,
            longitude = segment.simplifiedRoute.firstOrNull()?.longitude ?: 0.0,
            accuracyMeters = 0f,
            suppressed = true,
        ))
    }

    @Synchronized
    fun correctionsForSegment(segmentId: String): List<JourneyCorrection> = db.readableDatabase.rawQuery(
        """SELECT id,segment_id,corrected_motion_type,corrected_place_name,corrected_start_utc,
            corrected_end_utc,created_at_utc FROM journey_correction WHERE segment_id=? ORDER BY created_at_utc""".trimIndent(),
        arrayOf(segmentId),
    ).use { cursor -> buildList {
        while (cursor.moveToNext()) add(
            JourneyCorrection(
                id = cursor.getString(0),
                segmentId = cursor.getString(1),
                correctedMotionType = cursor.getString(2)?.let(MotionType::valueOf),
                correctedPlaceName = cursor.getString(3),
                correctedStartUtcMillis = if (cursor.isNull(4)) null else cursor.getLong(4),
                correctedEndUtcMillis = if (cursor.isNull(5)) null else cursor.getLong(5),
                createdAtUtcMillis = cursor.getLong(6),
            ),
        )
    } }

    @Synchronized
    fun movementCorrectionRangesBetween(startUtcMillis: Long, endUtcMillis: Long): List<LongRange> =
        db.readableDatabase.rawQuery(
            """SELECT corrected_start_utc,corrected_end_utc FROM journey_correction
                WHERE corrected_motion_type IS NOT NULL AND segment_id NOT LIKE 'gap-fill:%'
                AND corrected_start_utc IS NOT NULL AND corrected_end_utc IS NOT NULL
                AND corrected_start_utc<? AND corrected_end_utc>? ORDER BY corrected_start_utc""".trimIndent(),
            arrayOf(endUtcMillis.toString(), startUtcMillis.toString()),
        ).use { cursor -> buildList {
            while (cursor.moveToNext()) add(cursor.getLong(0)..cursor.getLong(1))
        } }

    @Synchronized
    fun gapFillsBetween(startUtcMillis: Long, endUtcMillis: Long): List<JourneyCorrection> =
        db.readableDatabase.rawQuery(
            """SELECT id,segment_id,corrected_motion_type,corrected_place_name,corrected_start_utc,
                corrected_end_utc,created_at_utc FROM journey_correction
                WHERE segment_id LIKE 'gap-fill:%'
                AND corrected_motion_type IS NOT NULL
                AND corrected_start_utc IS NOT NULL AND corrected_end_utc IS NOT NULL
                AND corrected_start_utc<=? AND corrected_end_utc>=?
                ORDER BY corrected_start_utc,created_at_utc""".trimIndent(),
            arrayOf(endUtcMillis.toString(), startUtcMillis.toString()),
        ).use { cursor -> buildList {
            while (cursor.moveToNext()) {
                val motion = runCatching { MotionType.valueOf(cursor.getString(2)) }.getOrNull() ?: continue
                add(
                    JourneyCorrection(
                        id = cursor.getString(0),
                        segmentId = cursor.getString(1),
                        correctedMotionType = motion,
                        correctedPlaceName = cursor.getString(3),
                        correctedStartUtcMillis = cursor.getLong(4),
                        correctedEndUtcMillis = cursor.getLong(5),
                        createdAtUtcMillis = cursor.getLong(6),
                    ),
                )
            }
        } }

    @Synchronized
    fun saveGapFill(
        startUtcMillis: Long,
        endUtcMillis: Long,
        motionType: MotionType,
        nowUtcMillis: Long = System.currentTimeMillis(),
    ): JourneyCorrection {
        require(endUtcMillis > startUtcMillis) { "gap fill end must exceed start: $startUtcMillis..$endUtcMillis" }
        require(motionType in ManualGapFillModeOptions) { "unsupported gap fill mode: $motionType" }
        val key = gapFillSegmentId(startUtcMillis, endUtcMillis)
        val correction = JourneyCorrection(
            id = key,
            segmentId = key,
            correctedMotionType = motionType,
            correctedPlaceName = null,
            correctedStartUtcMillis = startUtcMillis,
            correctedEndUtcMillis = endUtcMillis,
            createdAtUtcMillis = nowUtcMillis,
        )
        db.writableDatabase.insertWithOnConflict(
            "journey_correction",
            null,
            correction.toValues(),
            SQLiteDatabase.CONFLICT_REPLACE,
        )
        return correction
    }

    @Synchronized
    fun updateGapFillMode(
        correctionSegmentId: String,
        motionType: MotionType,
        nowUtcMillis: Long = System.currentTimeMillis(),
    ): Boolean {
        if (!correctionSegmentId.startsWith(GAP_FILL_SEGMENT_PREFIX)) return false
        require(motionType in ManualGapFillModeOptions) { "unsupported gap fill mode: $motionType" }
        val updated = db.writableDatabase.update(
            "journey_correction",
            ContentValues().apply {
                put("corrected_motion_type", motionType.name)
                put("created_at_utc", nowUtcMillis)
            },
            "segment_id=? AND segment_id LIKE 'gap-fill:%'",
            arrayOf(correctionSegmentId),
        )
        return updated > 0
    }

    @Synchronized
    fun deleteGapFill(correctionSegmentId: String): Boolean {
        if (!correctionSegmentId.startsWith(GAP_FILL_SEGMENT_PREFIX)) return false
        return db.writableDatabase.delete(
            "journey_correction",
            "segment_id=? AND segment_id LIKE 'gap-fill:%'",
            arrayOf(correctionSegmentId),
        ) > 0
    }

    @Synchronized
    fun upsertDailySummary(summary: DailyJourneySummary) {
        db.writableDatabase.insertWithOnConflict(
            "daily_journey_summary",
            null,
            summary.toValues(),
            SQLiteDatabase.CONFLICT_REPLACE,
        )
    }

    @Synchronized
    fun upsertHealthOverlays(overlays: List<HealthOverlay>) {
        db.writableDatabase.transaction {
            overlays.forEach { insertWithOnConflict("health_overlay", null, it.toValues(), SQLiteDatabase.CONFLICT_REPLACE) }
        }
    }

    @Synchronized
    fun healthOverlaysBetween(startUtcMillis: Long, endUtcMillis: Long): List<HealthOverlay> =
        db.readableDatabase.rawQuery(
            """SELECT id,start_utc,end_utc,active_calories_kcal,source_package,source_record_id,updated_at_utc
                FROM health_overlay WHERE start_utc<=? AND end_utc>=? ORDER BY start_utc""".trimIndent(),
            arrayOf(endUtcMillis.toString(), startUtcMillis.toString()),
        ).use { cursor -> buildList {
            while (cursor.moveToNext()) add(
                HealthOverlay(cursor.getString(0), cursor.getLong(1), cursor.getLong(2), cursor.getDouble(3), cursor.getString(4), cursor.getString(5), cursor.getLong(6)),
            )
        } }

    @Synchronized
    fun pruneRawData(nowUtcMillis: Long = System.currentTimeMillis()): Int {
        if (derivationRebuildRequired()) return 0
        val cutoff = nowUtcMillis - settings().retentionDays * 24L * 60L * 60L * 1000L
        return db.writableDatabase.transaction {
            val expiredLocations = """SELECT id FROM location_sample WHERE utc_millis<?
                AND id NOT IN (SELECT anchor_sample_id FROM stay_detection WHERE state IN ('CANDIDATE_STAY','CONFIRMED_STAY'))
                AND id NOT IN (SELECT last_inside_sample_id FROM stay_detection WHERE state='CONFIRMED_STAY')""".trimIndent()
            delete("journey_derivation_evidence", "fact_type='LOCATION' AND fact_id IN ($expiredLocations)", arrayOf(cutoff.toString()))
            delete("journey_derivation_evidence", "fact_type='ACTIVITY' AND fact_id IN (SELECT id FROM activity_observation WHERE utc_millis<?)", arrayOf(cutoff.toString()))
            delete("journey_derivation_evidence", "fact_type='EVENT' AND fact_id IN (SELECT id FROM tracking_event WHERE utc_millis<?)", arrayOf(cutoff.toString()))
            delete("segment_location", "sample_id IN ($expiredLocations)", arrayOf(cutoff.toString()))
            delete("location_ingest_metadata", "sample_id IN ($expiredLocations)", arrayOf(cutoff.toString()))
            val locations = delete("location_sample", "id IN ($expiredLocations)", arrayOf(cutoff.toString()))
            val activities = delete("activity_observation", "utc_millis<?", arrayOf(cutoff.toString()))
            delete("tracking_event", """utc_millis<? AND NOT EXISTS (
                SELECT 1 FROM stay_detection active WHERE active.state IN ('CANDIDATE_STAY','CONFIRMED_STAY')
                AND (active.anchor_sample_id=tracking_event.sample_id OR active.id=tracking_event.stay_id)
            )""".trimIndent(), arrayOf(cutoff.toString()))
            locations + activities
        }
    }

    @Synchronized
    fun deleteDay(date: LocalDate, zoneId: ZoneId = ZoneId.systemDefault()) {
        val start = date.atStartOfDay(zoneId).toInstant().toEpochMilli()
        val end = date.plusDays(1).atStartOfDay(zoneId).toInstant().toEpochMilli() - 1
        db.writableDatabase.transaction {
            val bounds = arrayOf(end.toString(), start.toString())
            execSQL("""DELETE FROM movement_proposal_coverage WHERE segment_id IN
                (SELECT id FROM movement_proposal WHERE start_utc<=? AND end_utc>=?)""", bounds)
            delete("movement_proposal", "start_utc<=? AND end_utc>=?", bounds)
            delete("stay_proposal", "start_utc<=? AND end_utc>=?", bounds)
            val derivationIds = rawQuery(
                "SELECT id FROM journey_derivation_item WHERE start_utc<=? AND end_utc>=?",
                arrayOf(end.toString(), start.toString()),
            ).use { cursor -> buildList { while (cursor.moveToNext()) add(cursor.getString(0)) } }
            derivationIds.forEach { itemId ->
                delete("journey_derivation_evidence", "item_id=?", arrayOf(itemId))
                delete("journey_derivation_item", "id=?", arrayOf(itemId))
            }
            val ids = rawQuery(
                "SELECT id FROM journey_segment WHERE start_utc<=? AND end_utc>=?",
                arrayOf(end.toString(), start.toString()),
            ).use { cursor -> buildList { while (cursor.moveToNext()) add(cursor.getString(0)) } }
            ids.forEach { id ->
                delete("movement_coverage_span", "segment_id=?", arrayOf(id))
                delete("segment_location", "segment_id=?", arrayOf(id))
                delete("stay_region", "segment_id=?", arrayOf(id))
                delete("checkin_segment_link", "segment_id=?", arrayOf(id))
                delete("journey_correction", "segment_id=?", arrayOf(id))
                delete("stay_user_edit", "segment_id=?", arrayOf(id))
                delete("journey_segment", "id=?", arrayOf(id))
            }
            delete("tracking_session", "started_at_utc BETWEEN ? AND ?", arrayOf(start.toString(), end.toString()))
            delete("stay_detection", "started_at_utc BETWEEN ? AND ?", arrayOf(start.toString(), end.toString()))
            delete("tracking_event", "utc_millis BETWEEN ? AND ?", arrayOf(start.toString(), end.toString()))
            delete("location_ingest_metadata", "sample_id IN (SELECT id FROM location_sample WHERE utc_millis BETWEEN ? AND ?)", arrayOf(start.toString(), end.toString()))
            delete("location_sample", "utc_millis BETWEEN ? AND ?", arrayOf(start.toString(), end.toString()))
            delete("activity_observation", "utc_millis BETWEEN ? AND ?", arrayOf(start.toString(), end.toString()))
            delete("stay_episode_edit", "episode_id IN (SELECT id FROM visit_episode WHERE start_utc<=? AND end_utc>=?)", arrayOf(end.toString(), start.toString()))
            delete("visit_episode", "start_utc<=? AND end_utc>=?", arrayOf(end.toString(), start.toString()))
            delete("health_overlay", "start_utc<=? AND end_utc>=?", arrayOf(end.toString(), start.toString()))
            delete("daily_journey_summary", "local_date=? AND zone_id=?", arrayOf(date.toString(), zoneId.id))
            delete(
                "journey_correction",
                "segment_id LIKE 'gap-fill:%' AND corrected_start_utc<=? AND corrected_end_utc>=?",
                arrayOf(end.toString(), start.toString()),
            )
            execSQL("UPDATE journey_derivation_state SET rebuild_required=1 WHERE id=1")
        }
    }

    @Synchronized
    fun deleteAllLifeJourneyData() {
        db.writableDatabase.transaction {
            listOf(
                "movement_coverage_span", "segment_location", "stay_region", "checkin_segment_link", "journey_correction", "stay_user_edit",
                "stay_episode_edit", "visit_episode", "location_ingest_metadata", "capture_channel_state", "detector_checkpoint", "journey_derivation_run",
                "journey_derivation_evidence", "journey_derivation_item", "movement_proposal_coverage", "movement_proposal", "stay_proposal",
                "journey_segment", "location_sample", "activity_observation", "daily_journey_summary",
                "health_overlay", "tracking_session", "stay_detection", "tracking_event",
            ).forEach { delete(it, null, null) }
            execSQL("UPDATE journey_derivation_state SET rebuild_required=1,active_run_id=NULL,last_location_id=0,last_activity_id=0 WHERE id=1")
            execSQL("UPDATE journey_derivation_cursor SET location_id=0,activity_id=0,event_id=0 WHERE id=1")
            execSQL("UPDATE life_tracking_settings SET passive_enabled=0,passive_paused_until=NULL WHERE id=1")
        }
    }
}

private val LIFE_JOURNEY_BACKUP_TABLES = listOf(
    "life_tracking_settings", "tracking_session", "location_sample", "activity_observation",
    "journey_segment", "segment_location", "stay_region", "checkin_segment_link",
    "journey_correction", "stay_user_edit", "daily_journey_summary", "health_overlay",
)

internal fun exportLifeJourneyBackup(db: SQLiteDatabase): JSONObject = JSONObject().apply {
    put("format", 1)
    put("tables", JSONObject().apply {
        LIFE_JOURNEY_BACKUP_TABLES.forEach { table ->
            put(table, JSONArray().apply {
                db.rawQuery("SELECT * FROM $table", null).use { cursor ->
                    while (cursor.moveToNext()) put(JSONObject().apply {
                        cursor.columnNames.forEachIndexed { index, column ->
                            when (cursor.getType(index)) {
                                android.database.Cursor.FIELD_TYPE_NULL -> put(column, JSONObject.NULL)
                                android.database.Cursor.FIELD_TYPE_INTEGER -> put(column, cursor.getLong(index))
                                android.database.Cursor.FIELD_TYPE_FLOAT -> put(column, cursor.getDouble(index))
                                android.database.Cursor.FIELD_TYPE_STRING -> put(column, cursor.getString(index))
                                android.database.Cursor.FIELD_TYPE_BLOB -> error("生活轨迹备份不支持二进制字段：$table.$column")
                            }
                        }
                    })
                }
            })
        }
    })
}

internal fun restoreLifeJourneyBackup(db: SQLiteDatabase, root: JSONObject) {
    require(root.optInt("format", 0) == 1) { "不支持的生活轨迹备份格式" }
    db.delete("movement_proposal_coverage", null, null)
    db.delete("movement_proposal", null, null)
    db.delete("stay_proposal", null, null)
    createLifeJourneyTables(db)
    val tables = root.getJSONObject("tables")
    LIFE_JOURNEY_BACKUP_TABLES.asReversed().forEach { db.delete(it, null, null) }
    LIFE_JOURNEY_BACKUP_TABLES.forEach { table ->
        val rows = tables.optJSONArray(table) ?: JSONArray()
        repeat(rows.length()) { index ->
            val row = rows.getJSONObject(index)
            val values = ContentValues()
            row.keys().forEach { column ->
                if (row.isNull(column)) values.putNull(column) else when (val value = row.get(column)) {
                    is Int -> values.put(column, value)
                    is Long -> values.put(column, value)
                    is Double -> values.put(column, value)
                    is String -> values.put(column, value)
                    is Boolean -> values.put(column, if (value) 1 else 0)
                    else -> error("生活轨迹备份字段类型无效：$table.$column")
                }
            }
            db.insertOrThrow(table, null, values)
        }
    }
    createMovementProposalTables(db)
    createStayProposalTable(db)
    db.execSQL("INSERT OR IGNORE INTO life_tracking_settings(id) VALUES(1)")
    db.delete("journey_derivation_evidence", null, null)
    db.delete("journey_derivation_item", null, null)
    db.execSQL("UPDATE journey_derivation_cursor SET location_id=0,activity_id=0,event_id=0 WHERE id=1")
    db.execSQL("UPDATE journey_derivation_state SET rebuild_required=1,active_run_id=NULL,last_location_id=0,last_activity_id=0 WHERE id=1")
}

private fun TrackingSession.toValues() = ContentValues().apply {
    put("id", id); put("mode", mode.name); put("state", state.name); put("started_at_utc", startedAtUtcMillis)
    if (endedAtUtcMillis == null) putNull("ended_at_utc") else put("ended_at_utc", endedAtUtcMillis)
    if (pausedAtUtcMillis == null) putNull("paused_at_utc") else put("paused_at_utc", pausedAtUtcMillis)
    put("accumulated_paused_ms", accumulatedPausedMillis); put("updated_at_utc", updatedAtUtcMillis)
}

private fun LocationSample.toValues() = ContentValues().apply {
    if (sessionId == null) putNull("session_id") else put("session_id", sessionId)
    put("utc_millis", utcMillis); put("elapsed_realtime_nanos", elapsedRealtimeNanos)
    put("latitude", latitude); put("longitude", longitude); put("horizontal_accuracy", horizontalAccuracyMeters)
    if (speedMetersPerSecond == null) putNull("speed") else put("speed", speedMetersPerSecond)
    if (bearingDegrees == null) putNull("bearing") else put("bearing", bearingDegrees)
    if (altitudeMeters == null) putNull("altitude") else put("altitude", altitudeMeters)
    put("provider", provider); put("source", source.name); put("is_mock", if (isMock) 1 else 0)
}

private fun ActivityObservation.toValues() = ContentValues().apply {
    put("utc_millis", utcMillis); put("elapsed_realtime_nanos", elapsedRealtimeNanos)
    put("motion_type", type.name); put("confidence", confidence); put("source", source.name); put("raw_type", rawType)
    put("received_at_utc", receivedAtUtcMillis); put("boot_session_id", bootSessionId)
    put("subscription_generation", subscriptionGeneration)
}

private fun StayDetection.toValues() = ContentValues().apply {
    put("id", id); put("anchor_sample_id", anchorSampleId); put("state", state.name)
    if (confirmationSource == null) putNull("confirmation_source") else put("confirmation_source", confirmationSource.name)
    put("started_at_utc", startedAtUtcMillis)
    if (confirmedAtUtcMillis == null) putNull("confirmed_at_utc") else put("confirmed_at_utc", confirmedAtUtcMillis)
    if (completedAtUtcMillis == null) putNull("completed_at_utc") else put("completed_at_utc", completedAtUtcMillis)
    put("last_inside_sample_id", lastInsideSampleId); put("last_inside_utc", lastInsideUtcMillis)
    put("algorithm_version", algorithmVersion); put("revision", revision)
}

private fun TrackingEvent.toValues() = ContentValues().apply {
    put("event_type", type.name); put("utc_millis", utcMillis)
    if (elapsedRealtimeNanos == null) putNull("elapsed_realtime_nanos") else put("elapsed_realtime_nanos", elapsedRealtimeNanos)
    if (sampleId == null) putNull("sample_id") else put("sample_id", sampleId)
    if (activityObservationId == null) putNull("activity_observation_id") else put("activity_observation_id", activityObservationId)
    put("stay_id", stayId); put("reason", reason)
}

private fun JourneySegment.toValues() = ContentValues().apply {
    put("id", id); put("start_utc", startUtcMillis); put("end_utc", endUtcMillis); put("kind", kind.name)
    put("motion_type", motionType.name); put("confidence", confidence); put("distance_meters", distanceMeters)
    put("algorithm_version", algorithmVersion); put("revision", revision); put("inference_source", inferenceSource.name)
    put("simplified_route", routeToJson(simplifiedRoute))
    put("is_ongoing", if (isOngoing) 1 else 0)
    put("episode_id", episodeId)
    put("local_date", localDate?.toString())
    put("zone_id", zoneId)
    put("derivation_item_id", derivationItemId)
    put("minimum_distance_meters", minimumDistanceMeters)
    put("start_boundary_quality", startBoundaryQuality.name)
    put("end_boundary_quality", endBoundaryQuality.name)
}

private fun MovementCoverageSpan.toValues() = ContentValues().apply {
    put("id", id); put("segment_id", segmentId); put("sequence", sequence)
    put("start_utc", startUtcMillis); put("end_utc", endUtcMillis); put("coverage_type", type.name)
    put("confidence", confidence)
    if (startSampleId == null) putNull("start_sample_id") else put("start_sample_id", startSampleId)
    if (endSampleId == null) putNull("end_sample_id") else put("end_sample_id", endSampleId)
    put("observed_distance_meters", observedDistanceMeters)
    put("minimum_distance_meters", minimumDistanceMeters)
    put("start_boundary_quality", startBoundaryQuality.name)
    put("end_boundary_quality", endBoundaryQuality.name)
    put("geometry", routeToJson(geometry))
}

private fun SQLiteDatabase.replaceCoverage(segment: JourneySegment) {
    delete("movement_coverage_span", "segment_id=?", arrayOf(segment.id))
    segment.coverageSpans.sortedBy(MovementCoverageSpan::sequence).forEachIndexed { index, span ->
        insertWithOnConflict(
            "movement_coverage_span",
            null,
            span.copy(id = "${segment.id}:coverage:$index", segmentId = segment.id, sequence = index).toValues(),
            SQLiteDatabase.CONFLICT_REPLACE,
        )
    }
}

private fun VisitEpisode.toValues() = ContentValues().apply {
    put("id", id)
    put("anchor_sample_id", anchorSampleId)
    put("start_utc", startUtcMillis)
    put("end_utc", endUtcMillis)
    put("is_ongoing", if (isOngoing) 1 else 0)
    put("confidence", confidence)
    put("algorithm_version", algorithmVersion)
    put("revision", revision)
    put("derivation_item_id", derivationItemId)
}

private fun JourneyDerivationItem.toValues() = ContentValues().apply {
    put("id", id); put("kind", kind.name); put("state", state.name)
    put("start_utc", startUtcMillis); put("end_utc", endUtcMillis)
    if (anchorSampleId == null) putNull("anchor_sample_id") else put("anchor_sample_id", anchorSampleId)
    put("result_id", resultId); put("algorithm_version", algorithmVersion); put("evidence_digest", evidenceDigest)
    if (nextEvaluationUtcMillis == null) putNull("next_evaluation_utc") else put("next_evaluation_utc", nextEvaluationUtcMillis)
    put("attempt_count", attemptCount); put("last_error", lastError); put("lease_owner", leaseOwner)
    if (leaseExpiresUtcMillis == null) putNull("lease_expires_utc") else put("lease_expires_utc", leaseExpiresUtcMillis)
    put("result_revision", resultRevision); put("updated_at_utc", updatedAtUtcMillis)
}

private fun JourneyDerivationEvidence.toValues() = ContentValues().apply {
    put("item_id", itemId); put("fact_type", factType.name); put("fact_id", factId)
    put("role", role.name); put("utc_millis", utcMillis)
}

private fun JourneyDerivationRun.toValues() = ContentValues().apply {
    put("id", id)
    put("algorithm_version", algorithmVersion)
    put("range_start_utc", rangeStartUtcMillis)
    put("range_end_utc", rangeEndUtcMillis)
    put("location_high_water_id", locationHighWaterId)
    put("activity_high_water_id", activityHighWaterId)
    put("status", status.name)
    put("started_at_utc", startedAtUtcMillis)
    if (completedAtUtcMillis == null) putNull("completed_at_utc") else put("completed_at_utc", completedAtUtcMillis)
    put("error", error)
}

private fun CheckInSegmentLink.toValues() = ContentValues().apply {
    put("checkin_id", checkInId); put("segment_id", segmentId); put("relation", relation); put("score", score)
    put("confirmed", if (confirmed) 1 else 0)
}

private fun JourneyCorrection.toValues() = ContentValues().apply {
    put("id", id); put("segment_id", segmentId)
    if (correctedMotionType == null) putNull("corrected_motion_type") else put("corrected_motion_type", correctedMotionType.name)
    put("corrected_place_name", correctedPlaceName)
    if (correctedStartUtcMillis == null) putNull("corrected_start_utc") else put("corrected_start_utc", correctedStartUtcMillis)
    if (correctedEndUtcMillis == null) putNull("corrected_end_utc") else put("corrected_end_utc", correctedEndUtcMillis)
    put("created_at_utc", createdAtUtcMillis)
}

private fun DailyJourneySummary.toValues() = ContentValues().apply {
    put("local_date", date.toString()); put("zone_id", zoneId); put("distance_meters", distanceMeters)
    put("moving_millis", movingMillis); put("stay_millis", stayMillis); put("gap_millis", gapMillis)
    put("simplified_route", routeToJson(simplifiedRoute)); put("algorithm_version", algorithmVersion)
    put("updated_at_utc", updatedAtUtcMillis)
}

private fun HealthOverlay.toValues() = ContentValues().apply {
    put("id", id); put("start_utc", startUtcMillis); put("end_utc", endUtcMillis)
    put("active_calories_kcal", activeCaloriesKilocalories); put("source_package", sourcePackage)
    put("source_record_id", sourceRecordId); put("updated_at_utc", updatedAtUtcMillis)
}

private fun android.database.Cursor.toTrackingSession() = TrackingSession(
    id = getString(0), mode = RecordingMode.valueOf(getString(1)), state = TrackingSessionState.valueOf(getString(2)),
    startedAtUtcMillis = getLong(3), endedAtUtcMillis = if (isNull(4)) null else getLong(4),
    pausedAtUtcMillis = if (isNull(5)) null else getLong(5), accumulatedPausedMillis = getLong(6),
    updatedAtUtcMillis = getLong(7),
)

private fun android.database.Cursor.toLocationSample() = LocationSample(
    id = getLong(0), sessionId = getString(1), utcMillis = getLong(2), elapsedRealtimeNanos = getLong(3),
    latitude = getDouble(4), longitude = getDouble(5), horizontalAccuracyMeters = getFloat(6),
    speedMetersPerSecond = if (isNull(7)) null else getFloat(7), bearingDegrees = if (isNull(8)) null else getFloat(8),
    altitudeMeters = if (isNull(9)) null else getDouble(9), provider = getString(10),
    source = enumOrUnknown(getString(11), LocationSampleSource.UNKNOWN), isMock = getInt(12) != 0,
)

private fun android.database.Cursor.toActivityObservation() = ActivityObservation(
    id = getLong(0), utcMillis = getLong(1), elapsedRealtimeNanos = getLong(2),
    type = enumOrUnknown(getString(3), MotionType.UNKNOWN), confidence = getInt(4).coerceIn(0, 100),
    source = enumOrUnknown(getString(5), ActivityObservationSource.SPEED_HEURISTIC), rawType = getString(6),
    receivedAtUtcMillis = if (isNull(7) || getLong(7) == 0L) getLong(1) else getLong(7),
    bootSessionId = getString(8), subscriptionGeneration = getLong(9),
)

private fun android.database.Cursor.toStayDetection() = StayDetection(
    id = getString(0),
    anchorSampleId = getLong(1),
    state = enumOrUnknown(getString(2), StayDetectionState.CANDIDATE_STAY),
    confirmationSource = if (isNull(3)) null else enumOrUnknown(getString(3), StayConfirmationSource.ALGORITHM),
    startedAtUtcMillis = getLong(4),
    confirmedAtUtcMillis = if (isNull(5)) null else getLong(5),
    completedAtUtcMillis = if (isNull(6)) null else getLong(6),
    lastInsideSampleId = getLong(7),
    lastInsideUtcMillis = getLong(8),
    algorithmVersion = getInt(9),
    revision = getInt(10),
)

private fun android.database.Cursor.toTrackingEvent() = TrackingEvent(
    id = getLong(0),
    type = enumOrUnknown(getString(1), TrackingEventType.LOCATION_FAILED),
    utcMillis = getLong(2),
    elapsedRealtimeNanos = if (isNull(3)) null else getLong(3),
    sampleId = if (isNull(4)) null else getLong(4),
    activityObservationId = if (isNull(5)) null else getLong(5),
    stayId = getString(6),
    reason = getString(7),
)

private fun android.database.Cursor.toJourneySegment() = JourneySegment(
    id = getString(0), startUtcMillis = getLong(1), endUtcMillis = getLong(2),
    kind = enumOrUnknown(getString(3), SegmentKind.GAP), motionType = enumOrUnknown(getString(4), MotionType.UNKNOWN),
    confidence = getInt(5).coerceIn(0, 100), distanceMeters = getDouble(6).coerceAtLeast(0.0),
    algorithmVersion = getInt(7), revision = getInt(8),
    inferenceSource = enumOrUnknown(getString(9), SegmentInferenceSource.ALGORITHM),
    simplifiedRoute = routeFromJson(getString(10)),
    isOngoing = getInt(11) != 0,
    episodeId = getString(12),
    localDate = getString(13)?.let(LocalDate::parse),
    zoneId = getString(14),
    derivationItemId = getString(15),
    minimumDistanceMeters = getDouble(16).coerceAtLeast(0.0),
    startBoundaryQuality = enumOrUnknown(getString(17), BoundaryQuality.EXACT),
    endBoundaryQuality = enumOrUnknown(getString(18), BoundaryQuality.EXACT),
)

private fun android.database.Cursor.toMovementCoverageSpan() = MovementCoverageSpan(
    id = getString(0), segmentId = getString(1), sequence = getInt(2),
    startUtcMillis = getLong(3), endUtcMillis = getLong(4),
    type = enumOrUnknown(getString(5), MovementCoverageType.UNOBSERVED),
    confidence = getInt(6).coerceIn(0, 100),
    startSampleId = if (isNull(7)) null else getLong(7),
    endSampleId = if (isNull(8)) null else getLong(8),
    observedDistanceMeters = getDouble(9).coerceAtLeast(0.0),
    minimumDistanceMeters = getDouble(10).coerceAtLeast(0.0),
    startBoundaryQuality = enumOrUnknown(getString(11), BoundaryQuality.EXACT),
    endBoundaryQuality = enumOrUnknown(getString(12), BoundaryQuality.EXACT),
    geometry = routeFromJson(getString(13)),
)

private fun android.database.Cursor.toJourneyDerivationItem() = JourneyDerivationItem(
    id = getString(0), kind = enumOrUnknown(getString(1), DerivationItemKind.STAY),
    state = enumOrUnknown(getString(2), DerivationItemState.PENDING),
    startUtcMillis = getLong(3), endUtcMillis = getLong(4),
    anchorSampleId = if (isNull(5)) null else getLong(5), resultId = getString(6), algorithmVersion = getInt(7),
    evidenceDigest = getString(8), nextEvaluationUtcMillis = if (isNull(9)) null else getLong(9),
    attemptCount = getInt(10), lastError = getString(11), leaseOwner = getString(12),
    leaseExpiresUtcMillis = if (isNull(13)) null else getLong(13), resultRevision = getInt(14), updatedAtUtcMillis = getLong(15),
)

private fun routeToJson(route: List<GeoPoint>): String = JSONArray().apply {
    route.forEach { point -> put(JSONArray().put(point.latitude).put(point.longitude)) }
}.toString()

private fun routeFromJson(value: String?): List<GeoPoint> = runCatching {
    val array = JSONArray(value ?: "[]")
    buildList {
        for (index in 0 until array.length()) {
            val point = array.getJSONArray(index)
            add(GeoPoint(point.getDouble(0), point.getDouble(1)))
        }
    }
}.getOrDefault(emptyList())

private fun putCursorValue(values: ContentValues, cursor: android.database.Cursor, index: Int) {
    val name = cursor.getColumnName(index)
    when (cursor.getType(index)) {
        android.database.Cursor.FIELD_TYPE_NULL -> values.putNull(name)
        android.database.Cursor.FIELD_TYPE_INTEGER -> values.put(name, cursor.getLong(index))
        android.database.Cursor.FIELD_TYPE_FLOAT -> values.put(name, cursor.getDouble(index))
        android.database.Cursor.FIELD_TYPE_BLOB -> values.put(name, cursor.getBlob(index))
        else -> values.put(name, cursor.getString(index))
    }
}

internal fun bootSessionId(sample: LocationSample): String {
    val epoch = sample.utcMillis - sample.elapsedRealtimeNanos / 1_000_000L
    return "boot-${epoch / 120_000L}"
}

private fun locationFingerprint(sample: LocationSample, bootSessionId: String): String = buildString {
    append(bootSessionId)
    append('|').append(sample.elapsedRealtimeNanos)
    append('|').append(sample.latitude.toBits())
    append('|').append(sample.longitude.toBits())
    append('|').append(sample.horizontalAccuracyMeters.toBits())
}

private inline fun <reified T : Enum<T>> enumOrUnknown(value: String?, fallback: T): T =
    enumValues<T>().firstOrNull { it.name == value } ?: fallback
