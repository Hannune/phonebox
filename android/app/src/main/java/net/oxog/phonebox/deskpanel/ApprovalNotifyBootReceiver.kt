package net.oxog.phonebox.deskpanel

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * Restarts [ApprovalNotifyService] after a reboot. Unlike [BridgeBootReceiver] (enabled only while a Phone bridge
 * feature is on), this one is always enabled: AI coding agent permission prompts do not depend on Phone bridge.
 */
class ApprovalNotifyBootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == Intent.ACTION_BOOT_COMPLETED) ApprovalNotifyService.sync(context)
    }
}
