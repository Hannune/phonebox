package net.oxog.phonebox.deskpanel

import android.Manifest
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config

/** The owner-facing "outside folders" switch and the OS permission it depends on (#phone-files 2nd fix round).
 *  Pinned to API 29 throughout: Robolectric's API 30+ shadow of [android.os.Environment.isExternalStorageManager]
 *  throws (an empty internal storage-volume table, not a real device's), unrelated to the code under test. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class FileAccessOutsideTest {
    private val context get() = RuntimeEnvironment.getApplication()

    @Test fun outsideSwitchDefaultsOffAndIsStoredSeparatelyFromTheMainSwitch() {
        FileAccessPrefs.setEnabled(context, true)
        assertFalse("off until the owner turns it on", FileAccessPrefs.outsideEnabled(context))
        FileAccessPrefs.setOutsideEnabled(context, true)
        assertTrue(FileAccessPrefs.outsideEnabled(context))
        assertTrue("the main switch is untouched by the outside one", FileAccessPrefs.enabled(context))
    }

    @Test fun stateAndFolderBodyReportBothSwitchesAndThePermission() {
        FileAccessPrefs.setEnabled(context, true)
        FileAccessPrefs.setOutsideEnabled(context, true)
        val state = JSONObject(FileAccessPrefs.state(context))
        assertTrue(state.getBoolean("enabled"))
        assertTrue(state.getBoolean("outsideEnabled"))
        assertFalse("no permission granted yet in this test", state.getBoolean("outsidePermission"))
        val body = JSONObject(String(FileAccessPrefs.folderBody(context), Charsets.UTF_8))
        assertTrue(body.getBoolean("enabled"))
        assertTrue(body.getBoolean("outsideEnabled"))
    }

    @Test fun outsidePermissionOnOlderAndroidFollowsTheRuntimePermission() {
        assertFalse(FileAccessPrefs.hasOutsidePermission(context))
        Shadows.shadowOf(context).grantPermissions(Manifest.permission.READ_EXTERNAL_STORAGE)
        assertTrue(FileAccessPrefs.hasOutsidePermission(context))
    }

    @Test fun outsidePermissionChangedFiresOnlyOnceAfterAGenuineChange() {
        assertFalse("not granted yet, same as the last-known default", FileAccessPrefs.outsidePermissionChanged(context))
        Shadows.shadowOf(context).grantPermissions(Manifest.permission.READ_EXTERNAL_STORAGE)
        assertTrue("granting it is a real change from the cached value", FileAccessPrefs.outsidePermissionChanged(context))
        assertFalse("already reported, so it does not fire again", FileAccessPrefs.outsidePermissionChanged(context))
    }
}
