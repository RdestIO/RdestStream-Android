package info.dvkr.screenstream.auth

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.lifecycle.lifecycleScope
import info.dvkr.screenstream.SingleActivity
import kotlinx.coroutines.launch
import org.koin.android.ext.android.get

/**
 * Receives the browser's return from logging in or out. A return the session expects is handed to it and the app's own task comes to the
 * front on the Preview tab; any other is dropped. Shows nothing.
 */
public class AuthRedirectActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val redirect = intent?.dataString
        val session = get<AuthSession>()
        lifecycleScope.launch {
            AuthReturn.handle(redirect, expects = session::expects, complete = session::onRedirect) {
                // NEW_TASK: the browser may have started this activity in its own task; the app's task is the one with SingleActivity.
                startActivity(
                    SingleActivity.getIntent(this@AuthRedirectActivity)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                        .putExtra(SingleActivity.EXTRA_OPEN_PREVIEW_TAB, true)
                )
            }
            finish()
        }
    }
}

internal object AuthReturn {

    /** [complete]s [redirect] and opens the app only when the session [expects] it. */
    suspend fun handle(redirect: String?, expects: suspend (String?) -> Boolean, complete: (String?) -> Unit, openApp: () -> Unit) {
        if (!expects(redirect)) return
        complete(redirect)
        openApp()
    }
}
