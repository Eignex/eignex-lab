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
        // 31: add missing hot-path indexes (jobs.finished_at, execution_events.session_id/(job_id,id), holds,
        // reference_rows.stale), add an inverted trend_point_problems index so feature updates invalidate trend points
        // without scanning/parsing every job's JSON under the write lock, and extend jobs_cascade to trend_point_problems
        // and check_revisions.
        { db -> db.createStatement().use { s ->
            s.execute("CREATE INDEX IF NOT EXISTS jobs_finished_at ON jobs (finished_at) WHERE finished_at IS NOT NULL")
            s.execute("CREATE INDEX IF NOT EXISTS jobs_status_finished_at ON jobs (status, finished_at) WHERE finished_at IS NOT NULL")
            s.execute("CREATE INDEX IF NOT EXISTS events_session ON execution_events (session_id)")
            s.execute("CREATE INDEX IF NOT EXISTS events_job_id ON execution_events (job_id, id)")
            s.execute("CREATE INDEX IF NOT EXISTS holds_job ON holds (job_id)")
            s.execute("CREATE INDEX IF NOT EXISTS holds_expires ON holds (expires_at)")
            s.execute("CREATE INDEX IF NOT EXISTS reference_rows_stale ON reference_rows (stale, collection, problem)")
            s.execute("""CREATE TABLE IF NOT EXISTS trend_point_problems (
                collection TEXT NOT NULL,
                problem TEXT NOT NULL,
                job_id INTEGER NOT NULL,
                PRIMARY KEY (collection, problem, job_id)
            )""")
            s.execute("CREATE INDEX IF NOT EXISTS trend_point_problems_job ON trend_point_problems (job_id)")
            s.execute("""INSERT OR IGNORE INTO trend_point_problems (collection, problem, job_id)
                SELECT json_extract(p.value, '${'$'}.collection'), json_extract(p.value, '${'$'}.problem'), t.job_id
                FROM trend_points t, json_each(t.problems) p
                WHERE json_valid(t.problems) AND json_extract(p.value, '${'$'}.collection') IS NOT NULL
                    AND json_extract(p.value, '${'$'}.problem') IS NOT NULL""")
            s.execute("DROP TRIGGER IF EXISTS jobs_cascade")
            s.execute("""CREATE TRIGGER jobs_cascade AFTER DELETE ON jobs BEGIN
                DELETE FROM commands WHERE job_id = OLD.id;
                DELETE FROM arms WHERE job_id = OLD.id;
                DELETE FROM problems WHERE job_id = OLD.id;
                DELETE FROM cases WHERE job_id = OLD.id;
                DELETE FROM holds WHERE job_id = OLD.id;
                DELETE FROM execution_ingestion WHERE job_id = OLD.id;
                DELETE FROM execution_checks WHERE job_id = OLD.id;
                DELETE FROM execution_queue_recipes WHERE job_id = OLD.id;
                DELETE FROM execution_selections WHERE job_id = OLD.id;
                DELETE FROM execution_events WHERE job_id = OLD.id;
                DELETE FROM iteration_attempts WHERE job_id = OLD.id;
                DELETE FROM execution_outbox WHERE job_id = OLD.id;
                DELETE FROM execution_sessions WHERE job_id = OLD.id;
                DELETE FROM trend_points WHERE job_id = OLD.id;
                DELETE FROM trend_point_problems WHERE job_id = OLD.id;
                DELETE FROM check_revisions WHERE job_id = OLD.id;
                END""")
        } },
        // 32: materialize verified optimum-claim evidence points per (collection, problem) so OptimumClaims.qualify
        // avoids N+1 full-history finalWitness loads and SHA-256 hashing. Populated lazily per problem and updated
        // incrementally via problem_evidence_dirty on indexed problems, keeping migration instantaneous on large DBs.
        { db -> db.createStatement().use { s ->
            val colExpr = "json_extract(p.problem, '${'$'}.collection')"
            val probExpr = "COALESCE(json_extract(p.problem, '${'$'}.benchCase.attributes.problem'), json_extract(p.problem, '${'$'}.problem'))"
            s.execute("""CREATE TABLE IF NOT EXISTS problem_evidence (
                collection TEXT NOT NULL,
                problem TEXT NOT NULL,
                job_id INTEGER NOT NULL,
                case_idx INTEGER NOT NULL,
                scope_json TEXT NOT NULL,
                objective TEXT NOT NULL,
                witness_sha256 TEXT NOT NULL,
                checker_policy TEXT NOT NULL,
                PRIMARY KEY (job_id, case_idx)
            )""")
            s.execute("CREATE INDEX IF NOT EXISTS problem_evidence_lookup ON problem_evidence (collection, problem)")
            s.execute("""CREATE TABLE IF NOT EXISTS problem_evidence_indexed (
                collection TEXT NOT NULL,
                problem TEXT NOT NULL,
                PRIMARY KEY (collection, problem)
            )""")
            s.execute("""CREATE TABLE IF NOT EXISTS problem_evidence_dirty (
                collection TEXT NOT NULL,
                problem TEXT NOT NULL,
                job_id INTEGER NOT NULL,
                case_idx INTEGER NOT NULL,
                PRIMARY KEY (job_id, case_idx)
            )""")
            s.execute("CREATE INDEX IF NOT EXISTS problem_evidence_dirty_lookup ON problem_evidence_dirty (collection, problem)")
            s.execute("""CREATE TRIGGER IF NOT EXISTS problem_evidence_check_inserted AFTER INSERT ON cases
                WHEN NEW.lab_check IS NOT NULL BEGIN
                INSERT OR REPLACE INTO problem_evidence_dirty (collection, problem, job_id, case_idx)
                SELECT $colExpr, $probExpr, NEW.job_id, NEW.idx
                FROM problems p
                JOIN problem_evidence_indexed i ON i.collection = $colExpr AND i.problem = $probExpr
                WHERE p.job_id = NEW.job_id AND p.idx = NEW.problem_idx;
                END""")
            s.execute("""CREATE TRIGGER IF NOT EXISTS problem_evidence_check_updated AFTER UPDATE OF lab_check ON cases
                WHEN OLD.lab_check IS NOT NEW.lab_check AND NEW.lab_check IS NOT NULL BEGIN
                INSERT OR REPLACE INTO problem_evidence_dirty (collection, problem, job_id, case_idx)
                SELECT $colExpr, $probExpr, NEW.job_id, NEW.idx
                FROM problems p
                JOIN problem_evidence_indexed i ON i.collection = $colExpr AND i.problem = $probExpr
                WHERE p.job_id = NEW.job_id AND p.idx = NEW.problem_idx;
                END""")
            s.execute("""CREATE TRIGGER IF NOT EXISTS problem_evidence_check_cleared AFTER UPDATE OF lab_check ON cases
                WHEN OLD.lab_check IS NOT NULL AND NEW.lab_check IS NULL BEGIN
                DELETE FROM problem_evidence WHERE job_id = NEW.job_id AND case_idx = NEW.idx;
                DELETE FROM problem_evidence_dirty WHERE job_id = NEW.job_id AND case_idx = NEW.idx;
                END""")
            s.execute("""CREATE TRIGGER IF NOT EXISTS problem_evidence_case_record AFTER UPDATE OF record ON cases
                WHEN OLD.record IS NOT NEW.record AND NEW.lab_check IS NOT NULL BEGIN
                INSERT OR REPLACE INTO problem_evidence_dirty (collection, problem, job_id, case_idx)
                SELECT $colExpr, $probExpr, NEW.job_id, NEW.idx
                FROM problems p
                JOIN problem_evidence_indexed i ON i.collection = $colExpr AND i.problem = $probExpr
                WHERE p.job_id = NEW.job_id AND p.idx = NEW.problem_idx;
                UPDATE check_revisions SET revision = revision + 1 WHERE job_id = 0;
                END""")
            s.execute("""CREATE TRIGGER IF NOT EXISTS problem_evidence_case_delete AFTER DELETE ON cases BEGIN
                DELETE FROM problem_evidence WHERE job_id = OLD.job_id AND case_idx = OLD.idx;
                DELETE FROM problem_evidence_dirty WHERE job_id = OLD.job_id AND case_idx = OLD.idx;
                END""")
            s.execute("""CREATE TRIGGER IF NOT EXISTS problem_evidence_cmd_status AFTER UPDATE OF status ON commands
                WHEN OLD.status = 'DONE' AND NEW.status != 'DONE'
                  AND EXISTS (SELECT 1 FROM cases c WHERE c.job_id = NEW.job_id AND c.idx = NEW.idx AND c.lab_check IS NOT NULL)
                BEGIN
                DELETE FROM problem_evidence WHERE job_id = NEW.job_id AND case_idx = NEW.idx;
                DELETE FROM problem_evidence_dirty WHERE job_id = NEW.job_id AND case_idx = NEW.idx;
                UPDATE check_revisions SET revision = revision + 1 WHERE job_id = 0;
                END""")
            s.execute("""CREATE TRIGGER IF NOT EXISTS problem_evidence_cmd_done AFTER UPDATE OF status ON commands
                WHEN OLD.status != 'DONE' AND NEW.status = 'DONE'
                  AND EXISTS (SELECT 1 FROM cases c WHERE c.job_id = NEW.job_id AND c.idx = NEW.idx AND c.lab_check IS NOT NULL)
                BEGIN
                INSERT OR REPLACE INTO problem_evidence_dirty (collection, problem, job_id, case_idx)
                SELECT $colExpr, $probExpr, c.job_id, c.idx
                FROM cases c
                JOIN problems p ON p.job_id = c.job_id AND p.idx = c.problem_idx
                JOIN problem_evidence_indexed i ON i.collection = $colExpr AND i.problem = $probExpr
                WHERE c.job_id = NEW.job_id AND c.idx = NEW.idx;
                UPDATE check_revisions SET revision = revision + 1 WHERE job_id = 0;
                END""")
            s.execute("DROP TRIGGER IF EXISTS jobs_cascade")
            s.execute("""CREATE TRIGGER jobs_cascade AFTER DELETE ON jobs BEGIN
                DELETE FROM commands WHERE job_id = OLD.id;
                DELETE FROM arms WHERE job_id = OLD.id;
                DELETE FROM problems WHERE job_id = OLD.id;
                DELETE FROM cases WHERE job_id = OLD.id;
                DELETE FROM holds WHERE job_id = OLD.id;
                DELETE FROM execution_ingestion WHERE job_id = OLD.id;
                DELETE FROM execution_checks WHERE job_id = OLD.id;
                DELETE FROM execution_queue_recipes WHERE job_id = OLD.id;
                DELETE FROM execution_selections WHERE job_id = OLD.id;
                DELETE FROM execution_events WHERE job_id = OLD.id;
                DELETE FROM iteration_attempts WHERE job_id = OLD.id;
                DELETE FROM execution_outbox WHERE job_id = OLD.id;
                DELETE FROM execution_sessions WHERE job_id = OLD.id;
                DELETE FROM trend_points WHERE job_id = OLD.id;
                DELETE FROM trend_point_problems WHERE job_id = OLD.id;
                DELETE FROM check_revisions WHERE job_id = OLD.id;
                DELETE FROM problem_evidence WHERE job_id = OLD.id;
                DELETE FROM problem_evidence_dirty WHERE job_id = OLD.id;
                END""")
        } },
        // 33: remove retired sessionVcpus fields from stored specs and manifests, release any width admission holds
        // (solve sessions are now auto-sized from per-case CPUs and simultaneousArms), and clear derived trend cache.
        { db -> db.createStatement().use { s ->
            s.execute("""UPDATE jobs
                SET experiment = json_remove(experiment, '${'$'}.sessionVcpus')
                WHERE experiment IS NOT NULL AND json_valid(experiment) AND json_type(experiment, '${'$'}.sessionVcpus') IS NOT NULL""")
            s.execute("""UPDATE schedules
                SET experiment = json_remove(experiment, '${'$'}.sessionVcpus')
                WHERE json_valid(experiment) AND json_type(experiment, '${'$'}.sessionVcpus') IS NOT NULL""")
            s.execute("""UPDATE execution_manifests
                SET manifest = json_remove(manifest, '${'$'}.experiment.sessionVcpus')
                WHERE json_valid(manifest) AND json_type(manifest, '${'$'}.experiment.sessionVcpus') IS NOT NULL""")
            s.execute("""UPDATE execution_sessions
                SET manifest = json_remove(manifest, '${'$'}.experiment.sessionVcpus')
                WHERE manifest IS NOT NULL AND json_valid(manifest) AND json_type(manifest, '${'$'}.experiment.sessionVcpus') IS NOT NULL""")
            s.execute("""UPDATE jobs
                SET paused = CASE WHEN status IN ('QUEUED', 'RUNNING') THEN 0 ELSE paused END,
                    error = CASE WHEN status IN ('QUEUED', 'RUNNING') THEN NULL ELSE error END,
                    prepared_admission_hold = NULL
                WHERE prepared_admission_hold IS NOT NULL AND json_valid(prepared_admission_hold) AND json_extract(prepared_admission_hold, '${'$'}.type') = 'width'""")
            s.execute("DELETE FROM trend_points")
            s.execute("DELETE FROM trend_point_problems")
        } },
        // 34: track per-job committed-attempt result pruning (`jobs.results_pruned`), index prunable DONE jobs and
        // committed preparation attempts so hourly maintenance never full-scans `iteration_attempts`, and add
        // `maintenance_state` so one-time legacy backfills stop re-scanning once completed.
        { db -> db.createStatement().use { s ->
            if ("results_pruned" !in s.columns("jobs")) {
                s.execute("ALTER TABLE jobs ADD COLUMN results_pruned INTEGER NOT NULL DEFAULT 0")
            }
            s.execute("""CREATE INDEX IF NOT EXISTS jobs_done_prunable
                ON jobs (status, finished_at, results_pruned)
                WHERE status = 'DONE' AND finished_at IS NOT NULL AND results_pruned < 2""")
            s.execute("""CREATE INDEX IF NOT EXISTS attempt_committed_preparation
                ON iteration_attempts (state)
                WHERE state = 'committed' AND (iteration_id = 'preparation' OR iteration_id GLOB 'preparation:*')""")
            s.execute("""CREATE TABLE IF NOT EXISTS maintenance_state (
                key TEXT PRIMARY KEY,
                value TEXT NOT NULL
            )""")
        } },
        // 35: support sharded fan-out schedules (`schedules.shards`) and group their shard jobs under one logical run
        // (`jobs.schedule_run`), so manual or periodic full-corpus runs execute as bounded shards while appearing as
        // one run in the regression view.
        { db -> db.createStatement().use { s ->
            if ("shards" !in s.columns("schedules")) {
                s.execute("ALTER TABLE schedules ADD COLUMN shards TEXT NOT NULL DEFAULT '[]'")
            }
            if ("schedule_run" !in s.columns("jobs")) {
                s.execute("ALTER TABLE jobs ADD COLUMN schedule_run INTEGER")
            }
            s.execute("""CREATE INDEX IF NOT EXISTS jobs_schedule_run
                ON jobs (series, schedule_run)
                WHERE schedule_run IS NOT NULL""")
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
        "execution_sessions", "trend_points", "trend_point_problems", "check_revisions", "problem_evidence", "problem_evidence_dirty")
}
