package org.librefit.db

import android.database.sqlite.SQLiteDatabase
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Builds the exported version 4 schema, then runs the complete non-destructive migration chain. */
@RunWith(AndroidJUnit4::class)
class GzclpMigrationTest {
    @Test fun versionEightTrainingDataSurvivesLedgerMigrationWithoutInventedSetTimes() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext
        val name = "training-v8-${System.nanoTime()}.db"
        val schema = JSONObject(instrumentation.context.assets.open("gzclp-v8-schema.json")
            .bufferedReader().use { it.readText() }).getJSONObject("database")
        val file = app.getDatabasePath(name)
        file.parentFile?.mkdirs()
        try {
            SQLiteDatabase.openOrCreateDatabase(file, null).use { sqlite ->
                val entities = schema.getJSONArray("entities")
                for (i in 0 until entities.length()) {
                    val entity = entities.getJSONObject(i)
                    val table = entity.getString("tableName")
                    sqlite.execSQL(entity.getString("createSql").replace("${'$'}{TABLE_NAME}", table))
                    val indices = entity.optJSONArray("indices") ?: continue
                    for (j in 0 until indices.length()) sqlite.execSQL(indices.getJSONObject(j)
                        .getString("createSql").replace("${'$'}{TABLE_NAME}", table))
                }
                sqlite.execSQL("INSERT INTO gzclp_program VALUES (1,'LB',3,2,180,120,90,1,20412,'','',1000)")
                sqlite.execSQL("INSERT INTO gzclp_sessions VALUES (41,0,'COMPLETED',1000,2000,'',0,0,1,0)")
                sqlite.execSQL("INSERT INTO gzclp_session_exercises VALUES (42,41,'squat','squat:T1','squat','Squat','T1','FIRST',0,60000,5,3,'','',0,0,'',65000,'FIRST',5000,60000,0)")
                sqlite.execSQL("INSERT INTO gzclp_progress VALUES ('squat:T1','squat','T1','SECOND',60000,2500,60000,0,'Test baseline',1000)")
                sqlite.execSQL("INSERT INTO gzclp_sets VALUES (43,42,0,3,4,60000,60000,1,0,0,NULL)")
                val setup = schema.getJSONArray("setupQueries")
                for (i in 0 until setup.length()) sqlite.execSQL(setup.getString(i))
                sqlite.version = 8
            }
            val migrated = Room.databaseBuilder(app, AppDatabase::class.java, name)
                .addMigrations(AppDatabase.MIGRATION_8_9, AppDatabase.MIGRATION_9_10,
                    AppDatabase.MIGRATION_10_11, AppDatabase.MIGRATION_11_12).build()
            try {
                migrated.openHelper.writableDatabase.query("SELECT actualReps, completedAtMillis FROM gzclp_sets WHERE id=43")
                    .use { cursor ->
                        assertTrue(cursor.moveToFirst())
                        assertEquals(4, cursor.getInt(0))
                        assertTrue(cursor.isNull(1))
                    }
                migrated.openHelper.writableDatabase.query("SELECT workoutIndex FROM training_plans WHERE status='READY'")
                    .use { cursor -> assertTrue(cursor.moveToFirst()); assertEquals(2, cursor.getInt(0)) }
                migrated.openHelper.writableDatabase.query("SELECT schemeCustomized FROM gzclp_session_exercises WHERE id=42")
                    .use { cursor -> assertTrue(cursor.moveToFirst()); assertEquals(0, cursor.getInt(0)) }
                migrated.openHelper.writableDatabase.query("SELECT targetSetsOverride, targetRepsOverride FROM gzclp_progress WHERE progressionKey='squat:T1'")
                    .use { cursor -> assertTrue(cursor.moveToFirst()); assertTrue(cursor.isNull(0)); assertTrue(cursor.isNull(1)) }
                migrated.openHelper.writableDatabase.query("SELECT timeZoneId, syncId FROM gzclp_sessions WHERE id=41")
                    .use { cursor -> assertTrue(cursor.moveToFirst()); assertTrue(cursor.isNull(0)); assertTrue(cursor.isNull(1)) }
                migrated.openHelper.writableDatabase.query("SELECT sourceSessionId FROM training_sync_state LIMIT 0")
                    .close()
            } finally { migrated.close() }
        } finally { app.deleteDatabase(name) }
    }

    @Test fun legacyWorkoutSurvivesGzclpMigration() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext
        val name = "gzclp-migration-${System.nanoTime()}.db"
        val schema = JSONObject(instrumentation.context.assets.open("gzclp-v4-schema.json")
            .bufferedReader().use { it.readText() }).getJSONObject("database")
        val file = app.getDatabasePath(name)
        file.parentFile?.mkdirs()
        try {
            SQLiteDatabase.openOrCreateDatabase(file, null).use { sqlite ->
                val entities = schema.getJSONArray("entities")
                for (i in 0 until entities.length()) {
                    val entity = entities.getJSONObject(i)
                    val table = entity.getString("tableName")
                    sqlite.execSQL(entity.getString("createSql").replace("${'$'}{TABLE_NAME}", table))
                    val indices = entity.optJSONArray("indices") ?: continue
                    for (j in 0 until indices.length()) {
                        sqlite.execSQL(indices.getJSONObject(j).getString("createSql")
                            .replace("${'$'}{TABLE_NAME}", table))
                    }
                }
                sqlite.execSQL("INSERT INTO workouts (id, routineId, notes, title, state, timeElapsed, created, completed) " +
                    "VALUES (71, 7, 'legacy note', 'Legacy workout', 'COMPLETED', 1200, " +
                    "'2025-01-01T10:00:00', '2025-01-01T10:20:00')")
                val setup = schema.getJSONArray("setupQueries")
                for (i in 0 until setup.length()) sqlite.execSQL(setup.getString(i))
                sqlite.version = 4
            }

            val migrated = Room.databaseBuilder(app, AppDatabase::class.java, name)
                .addMigrations(AppDatabase.MIGRATION_2_3, AppDatabase.MIGRATION_5_6,
                    AppDatabase.MIGRATION_6_7, AppDatabase.MIGRATION_7_8,
                    AppDatabase.MIGRATION_8_9, AppDatabase.MIGRATION_9_10,
                    AppDatabase.MIGRATION_10_11, AppDatabase.MIGRATION_11_12)
                .build()
            try {
                    migrated.openHelper.writableDatabase.query(
                        "SELECT title, notes FROM workouts WHERE id = 71"
                    ).use { cursor ->
                        assertTrue(cursor.moveToFirst())
                        assertEquals("Legacy workout", cursor.getString(0))
                        assertEquals("legacy note", cursor.getString(1))
                    }
                    migrated.openHelper.writableDatabase.query(
                        "SELECT name FROM sqlite_master WHERE type = 'table' AND name = 'gzclp_program'"
                    ).use { cursor -> assertTrue(cursor.moveToFirst()) }
            } finally {
                migrated.close()
            }
        } finally {
            app.deleteDatabase(name)
        }
    }
}
