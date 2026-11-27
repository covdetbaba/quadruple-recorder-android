package modal.field

import android.app.Activity
import android.os.Bundle

/** STUB: replaced by the real screen. */
class MainActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Hub.init(this)
        if (BuildConfig.DEBUG) Debug.handle(this, intent)
    }
}
