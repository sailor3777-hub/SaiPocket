package io.saipocket.app

import android.Manifest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

// The same scenarios on an older Android (a Galaxy S9 stops at 10). Separate classes: each needs its own process.
@Config(sdk = [29]) class ConversationOnAndroid10Test : ConversationTest()
@Config(sdk = [29]) class AttachmentOnAndroid10Test : AttachmentTest()
@Config(sdk = [29]) class VoiceOnAndroid10Test : VoiceTest()

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28, 29])
class OldStorageTest {
    @Test fun sharedStorageIsAnOrdinaryPermission() {
        val app = RuntimeEnvironment.getApplication() as SaiApp
        assertFalse(app.engine.sharedStorage())
        assertEquals("workspace", app.engine.workspace().name)
        shadowOf(app).grantPermissions(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        org.robolectric.shadows.ShadowEnvironment.setExternalStorageState(android.os.Environment.MEDIA_MOUNTED)
        assertTrue(app.engine.sharedStorage())
        assertEquals("SaiPocket", app.engine.workspace().name)
    }
}