package net.oxog.phonebox.deskpanel

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** [AgentLink.pairedHost]: the address TalkSession's voice websocket must reuse, same one the text chat already uses. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PairedHostTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()

    private fun storePc(id: String, hosts: List<String>, found: String? = null) {
        val prefs = context.getSharedPreferences(AgentLink.PAIRING_PREFS, Context.MODE_PRIVATE)
        val pc = JSONObject().put("id", id).put("name", "desk").put("hosts", JSONArray(hosts)).put("port", 8765)
            .put("token", "t").put("macs", JSONArray())
        val edit = prefs.edit().putString("pcs", JSONArray().put(pc).toString()).putString("active", id)
        if (found != null) edit.putString("found_host_$id", found)
        edit.apply()
    }

    @Test
    fun nothingPairedGivesNull() {
        assertNull(AgentLink(context).pairedHost())
    }

    @Test
    fun pairedHostIsThePairedAddress() {
        storePc("pc1", listOf("192.168.1.50"))
        assertEquals("192.168.1.50", AgentLink(context).pairedHost())
    }

    @Test
    fun aFoundAddressIsPreferredOverThePairedOne() {
        // the address found by searching this network wins over the one stored at pairing time (addresses() order)
        storePc("pc1", listOf("10.0.0.5"), found = "192.168.1.50")
        assertEquals("192.168.1.50", AgentLink(context).pairedHost())
    }
}
