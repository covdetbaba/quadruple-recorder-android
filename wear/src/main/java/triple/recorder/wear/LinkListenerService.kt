package triple.recorder.wear

import android.content.Intent
import android.hardware.SensorManager
import com.google.android.gms.tasks.Tasks
import com.google.android.gms.wearable.MessageEvent
import com.google.android.gms.wearable.Wearable
import com.google.android.gms.wearable.WearableListenerService
import triple.recorder.link.Start
import triple.recorder.link.WatchLink
import java.util.concurrent.TimeUnit

/**
 * Answers the phone while the watch app is closed. Google Play services starts it for a message on a
 * /rec/ path. It answers STATUS_GET, PING and START with a [triple.recorder.link.Status] that asks the user
 * to open the app (state IDLE, or FAILED for START), posts a notification that opens the app on a tap, and
 * tries to start [RecorderService]. Android 12 and later may forbid that start from the background, so the
 * user may still have to open the app.
 *
 * DONE also comes here when the user closed the app while the phone was still busy with the last recording.
 * The phone has that recording then, so the watch deletes its copy, quietly.
 *
 * While [RecorderService] runs, its own listener answers every message and this service does nothing.
 */
class LinkListenerService : WearableListenerService() {
    companion object {
        const val OPEN_APP = "Open Quadruple Recorder on the watch."
    }

    override fun onMessageReceived(event: MessageEvent) {
        if (RecorderService.running) return
        val path = event.path
        if (path == WatchLink.DONE) {
            //no file is open while the recorder service does not run. And the phone sends DONE only for a file
            //it got whole, which a file still being written never is.
            try { Recordings.delete(this, WatchLink.nameOf(event.data), null) } catch (_: Exception) {}
            return
        }
        val start = path == WatchLink.START
        if (!start && path != WatchLink.STATUS_GET && path != WatchLink.PING) return
        val node = event.sourceNodeId
        val session = if (start) try { Start.decode(event.data).session } catch (_: Exception) { "" } else ""
        try {
            val sm = try { getSystemService(SensorManager::class.java) } catch (_: Exception) { null }
            val st = WatchInfo.status(this, if (start) WatchLink.FAILED else WatchLink.IDLE, session, OPEN_APP, emptyList(),
                WatchInfo.sensors(sm), Recordings.names(Recordings.stored(this, null)))
            //this runs on the service's own background thread: waiting here is safe and keeps the service bound until sent
            Tasks.await(Wearable.getMessageClient(this).sendMessage(node, WatchLink.STATUS, st.encode()), 5, TimeUnit.SECONDS)
        } catch (_: Exception) {}
        //the notification first: a service that does start takes it away again in its onCreate
        Notify.channels(this)
        Notify.askToOpen(this)
        //after Close only the user starts the app again, not the phone
        if (!RecorderService.closedByUser) try { startForegroundService(Intent(this, RecorderService::class.java)) } catch (_: Throwable) {}
    }
}
