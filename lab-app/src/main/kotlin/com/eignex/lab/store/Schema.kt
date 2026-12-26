package com.eignex.lab.store

import java.sql.Connection

/**
 * The lab database's schema. `PRAGMA user_version` counts the steps applied. A new database starts from the
 * [BASELINE] (`schema-21.sql`, every step the lab released up to version 21, squashed); [steps] after it are numbered
 * from there. [migrate] applies each in its own IMMEDIATE transaction that re-reads the version once it holds the write
 * lock, so processes that open the database together apply each step once, and a step that fails leaves no part of
 * itself. A step is never edited once released: a change to the schema is a new step at the end.
 */
internal object Schema {
    /** The version the squashed baseline stands for. A database older than it predates the squash and is refused. */
    private const val BASELINE = 21

    private val steps: List<(Connection) -> Unit> = listOf(
        // 22: a solve session may hold several active attempts, one per claim its worker named, so it refills a case
        // slot as soon as one row ends. An attempt without a claim name, from a worker that claims one at a time, stays
        // the only active one of its session.
        { db -> db.createStatement().use { s ->
            s.execute("ALTER TABLE iteration_attempts ADD COLUMN claim_id TEXT")
            s.execute("DROP INDEX active_session_iteration")
            s.execute("CREATE UNIQUE INDEX active_session_claim ON iteration_attempts (session_id, COALESCE(claim_id, '')) WHERE state IN ('claimed', 'preparing', 'executing', 'uploading')")
        } },
        // 23: solver bench cases use their declared problem identity, not the adapter's case id. Match the
        // history queries' full expression so each optimum claim looks up one problem, not its whole collection.
        { db -> db.createStatement().use { s ->
            s.execute("DROP INDEX problems_identity")
            s.execute("CREATE INDEX problems_identity ON problems (json_extract(problem, '$.collection'), COALESCE(json_extract(problem, '$.benchCase.attributes.problem'), json_extract(problem, '$.problem')))")
        } },
        // 24: retain a prepared job in the active queue while it awaits an admission decision.
        { db -> db.createStatement().use { it.execute("ALTER TABLE jobs ADD COLUMN prepared_admission_hold TEXT") } },
        // 25: rename job/schedule session-width columns and stored ExperimentSpec/hold JSON fields to sessionVcpus.
        { db -> db.createStatement().use { s ->
            s.execute("ALTER TABLE jobs RENAME COLUMN parallel TO session_vcpus")
            s.execute("ALTER TABLE schedules RENAME COLUMN parallel TO session_vcpus")
            s.execute("""UPDATE jobs
                SET experiment = json_remove(json_set(experiment, '${'$'}.sessionVcpus', json_extract(experiment, '${'$'}.parallel')), '${'$'}.parallel')
                WHERE experiment IS NOT NULL AND json_valid(experiment) AND json_type(experiment, '${'$'}.parallel') IS NOT NULL""")
            s.execute("""UPDATE schedules
                SET experiment = json_remove(json_set(experiment, '${'$'}.sessionVcpus', json_extract(experiment, '${'$'}.parallel')), '${'$'}.parallel')
                WHERE json_valid(experiment) AND json_type(experiment, '${'$'}.parallel') IS NOT NULL""")
            s.execute("""UPDATE execution_manifests
                SET manifest = json_remove(json_set(manifest, '${'$'}.experiment.sessionVcpus', json_extract(manifest, '${'$'}.experiment.parallel')), '${'$'}.experiment.parallel')
                WHERE json_valid(manifest) AND json_type(manifest, '${'$'}.experiment.parallel') IS NOT NULL""")
            s.execute("""UPDATE execution_sessions
                SET manifest = json_remove(json_set(manifest, '${'$'}.experiment.sessionVcpus', json_extract(manifest, '${'$'}.experiment.parallel')), '${'$'}.experiment.parallel')
                WHERE manifest IS NOT NULL AND json_valid(manifest) AND json_type(manifest, '${'$'}.experiment.parallel') IS NOT NULL""")
            s.execute("""UPDATE jobs
                SET prepared_admission_hold = json_remove(json_set(prepared_admission_hold, '${'$'}.minSessionVcpus', json_extract(prepared_admission_hold, '${'$'}.minVcpus')), '${'$'}.minVcpus')
                WHERE prepared_admission_hold IS NOT NULL AND json_valid(prepared_admission_hold) AND json_type(prepared_admission_hold, '${'$'}.minVcpus') IS NOT NULL""")
            // Derived cache of trend points keyed by trendFingerprint; recomputed cleanly against migrated specs.
            s.execute("DELETE FROM trend_points")
        } },
        // 26: remove retired experiment-hours confirmation fields and release any hours admission holds.
        { db -> db.createStatement().use { s ->
            s.execute("""UPDATE jobs
                SET experiment = json_remove(experiment, '${'$'}.confirm')
                WHERE experiment IS NOT NULL AND json_valid(experiment) AND json_type(experiment, '${'$'}.confirm') IS NOT NULL""")
            s.execute("""UPDATE schedules
                SET experiment = json_remove(experiment, '${'$'}.confirm')
                WHERE json_valid(experiment) AND json_type(experiment, '${'$'}.confirm') IS NOT NULL""")
            s.execute("""UPDATE execution_manifests
                SET manifest = json_remove(manifest, '${'$'}.experiment.confirm')
                WHERE json_valid(manifest) AND json_type(manifest, '${'$'}.experiment.confirm') IS NOT NULL""")
            s.execute("""UPDATE execution_sessions
                SET manifest = json_remove(manifest, '${'$'}.experiment.confirm')
                WHERE manifest IS NOT NULL AND json_valid(manifest) AND json_type(manifest, '${'$'}.experiment.confirm') IS NOT NULL""")
            s.execute("""UPDATE jobs
                SET paused = CASE WHEN status IN ('QUEUED', 'RUNNING') THEN 0 ELSE paused END,
                    error = CASE WHEN status IN ('QUEUED', 'RUNNING') THEN NULL ELSE error END,
                    prepared_admission_hold = NULL
                WHERE prepared_admission_hold IS NOT NULL AND json_valid(prepared_admission_hold) AND json_extract(prepared_admission_hold, '${'$'}.type') = 'hours'""")
        } },
        // 27: persist per-problem feature provenance (`source_job_id`) and monotonic update revision (`updated_at`) so
        // cross-schedule freshness holds globally and separate API/coordinator Store instances observe feature updates.
        { db -> db.createStatement().use { s ->
            val columns = buildSet {
                s.executeQuery("PRAGMA table_info(problem_features)").use { r ->
                    while (r.next()) add(r.getString("name"))
                }
            }
            if ("source_job_id" !in columns) s.execute("ALTER TABLE problem_features ADD COLUMN source_job_id INTEGER")
            if ("updated_at" !in columns) s.execute("ALTER TABLE problem_features ADD COLUMN updated_at INTEGER NOT NULL DEFAULT 0")
        } },
        // 28: persist per-query response transcripts and total query counts for incremental SMT-LIB reference rows.
        { db -> db.createStatement().use { s ->
            val columns = buildSet {
                s.executeQuery("PRAGMA table_info(reference_rows)").use { r ->
                    while (r.next()) add(r.getString("name"))
                }
            }
            if ("incremental_responses" !in columns) s.execute("ALTER TABLE reference_rows ADD COLUMN incremental_responses TEXT")
            if ("incremental_total_queries" !in columns) s.execute("ALTER TABLE reference_rows ADD COLUMN incremental_total_queries INTEGER")
        } },
        // 29: index unacknowledged outbox rows (reconcile probes an empty partial index instead of scanning every
        // historical submission payload), cases by (job_id, problem_idx) for problemRuns lookups, and commands covering
        // status/host/timing columns read by commandCounts, unclaimed, hostProgress and pendingProjectionJobs.
        { db -> db.createStatement().use { s ->
            s.execute("CREATE INDEX IF NOT EXISTS outbox_unacknowledged ON execution_outbox (acknowledged) WHERE acknowledged = 0")
            s.execute("CREATE INDEX IF NOT EXISTS cases_problem ON cases (job_id, problem_idx)")
            s.execute("CREATE INDEX IF NOT EXISTS commands_job_status ON commands (job_id, status, host, idx, started_at, finished_at)")
        } },
        // 30: track when each build provenance was last stored or confirmed present so orphan pruning can safely
        // reclaim stale unreferenced provenances while jobs are running. Existing rows start at the migration time so
        // in-flight workers that checked `hasProvenance` before upgrading stay protected for the full grace window.
        { db -> db.createStatement().use { s ->
            val columns = s.columns("provenances")
            if ("touched_at" !in columns) {
                val at = System.currentTimeMillis()
                s.execute("ALTER TABLE provenances ADD COLUMN touched_at INTEGER NOT NULL DEFAULT 0")
                s.execute("UPDATE provenances SET touched_at = $at WHERE touched_at = 0")
            }
        } },
    )

    /** The number of steps: the `user_version` of a database [migrate] has brought up to date. */
    val version: Int get() = BASELINE + steps.size

    fun migrate(db: Connection) {
        while (true) {
            db.createStatement().use { it.execute("BEGIN IMMEDIATE") }
            try {
                val applied = db.createStatement().use { s -> s.executeQuery("PRAGMA user_version").use { r -> r.next(); r.getInt(1) } }
                check(applied <= version) { "database schema $applied is newer than this release's $version" }
                if (applied == version) {
                    db.createStatement().use { it.execute("COMMIT") }
                    return
                }
                when {
                    applied == 0 -> {
                        check(empty(db)) { "database without a schema version holds tables: it predates schema $BASELINE; upgrade it with an earlier release" }
                        baseline(db)
                        db.createStatement().use { it.execute("PRAGMA user_version = $BASELINE") }
                    }
                    applied < BASELINE -> error("database schema $applied predates the squashed baseline $BASELINE; upgrade it with an earlier release")
                    else -> {
                        steps[applied - BASELINE](db)
                        db.createStatement().use { it.execute("PRAGMA user_version = ${applied + 1}") }
                    }
                }
                db.createStatement().use { it.execute("COMMIT") }
            } catch (e: Throwable) {
                runCatching { db.createStatement().use { it.execute("ROLLBACK") } }.onFailure(e::addSuppressed)
                throw e
            }
        }
    }

    private fun empty(db: Connection): Boolean = db.createStatement().use { s ->
        s.executeQuery("SELECT count(*) FROM sqlite_master WHERE name NOT LIKE 'sqlite_%'").use { r -> r.next(); r.getInt(1) == 0 }
    }

    /** The schema at [BASELINE]: one statement per block starting at column 0 of the resource. */
    private fun baseline(db: Connection) {
        val text = requireNotNull(Schema::class.java.getResourceAsStream("schema-$BASELINE.sql")) { "schema-$BASELINE.sql missing" }
            .bufferedReader().use { it.readText() }
        val statements = text.lines().filterNot { it.startsWith("--") }.joinToString("\n")
            .split(Regex("\n(?=CREATE |INSERT )")).map { it.trim() }.filter { it.isNotEmpty() }
        db.createStatement().use { s -> statements.forEach { s.execute(it) } }
    }

    /** Every table that keeps rows of one job, by `job_id`: what deleting the job deletes. */
    val JOB_TABLES = listOf("commands", "arms", "problems", "cases", "holds", "execution_ingestion", "execution_checks",
        "execution_queue_recipes", "execution_selections", "execution_events", "iteration_attempts", "execution_outbox",
        "execution_sessions", "trend_points")
}
