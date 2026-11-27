package modal.field.ring

import android.content.Context
import modal.field.DeviceEngine
import modal.field.DeviceStatus
import modal.field.EngineEvents
import modal.field.EngineReport
import modal.field.Kind
import modal.field.LiveSource
import modal.field.SessionContext

/** STUB: replaced by the real engine. */
class RingEngine(private val ctx: Context, private val events: EngineEvents) : DeviceEngine {
    override val kind = Kind.RING
    override val active: Boolean get() = false
    override fun statuses(): List<DeviceStatus> = emptyList()
    override fun notReadyReason(): String? = "not built yet"
    override fun start(s: SessionContext): String? = "not built yet"
    override val allRecording: Boolean get() = false
    override val dataSeconds: Double get() = 0.0
    override fun requestStop() {}
    override fun finish(s: SessionContext, progress: (String) -> Unit): EngineReport =
        EngineReport(kind, false, null, "not built", "not built")
    override fun live(): LiveSource? = null
}
