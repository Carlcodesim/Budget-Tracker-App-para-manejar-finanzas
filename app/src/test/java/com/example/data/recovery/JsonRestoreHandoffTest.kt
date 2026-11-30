package com.example.data.recovery

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class JsonRestoreHandoffTest {
    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        JsonRestoreHandoff.clear(context)
    }

    @Test
    fun handoffSurvivesReadAndIsClearedExplicitly() {
        val stagingId = "123e4567-e89b-12d3-a456-426614174000"

        assertTrue(JsonRestoreHandoff.save(context, stagingId))
        assertEquals(stagingId, JsonRestoreHandoff.read(context))
        assertTrue(JsonRestoreHandoff.clear(context))
        assertNull(JsonRestoreHandoff.read(context))
    }

    @Test
    fun invalidIdsAreNeverPersisted() {
        assertFalse(JsonRestoreHandoff.save(context, "../database.sqlite"))
        assertNull(JsonRestoreHandoff.read(context))
    }

    @Test
    fun unknownHandoffFormatFailsClosed() {
        val file = File(context.noBackupFilesDir, "pending-json-restore.properties")
        file.writeText("format=UNKNOWN\\nstaging_id=123e4567-e89b-12d3-a456-426614174000")

        assertNull(JsonRestoreHandoff.read(context))
    }
}
