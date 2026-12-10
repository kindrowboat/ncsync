package town.kind.ncsync

import android.app.Application
import android.util.Log
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import town.kind.ncsync.engine.Account
import town.kind.ncsync.engine.DavException
import town.kind.ncsync.engine.LoginFlow
import town.kind.ncsync.engine.ServerProbe
import java.io.IOException
import java.util.concurrent.TimeUnit

private const val TAG = "ncsync"

sealed interface SignInState {
    data class SignedOut(val error: String? = null) : SignInState
    data object Starting : SignInState
    /** Waiting for the user to approve in the browser. */
    data class Waiting(val loginUrl: String) : SignInState
    data class SignedIn(val loginName: String, val server: String, val detail: String? = null) : SignInState
}

/**
 * Login Flow v2 from the phone: start it, hand the login page to the browser,
 * poll until the user approves, check the new app password works, then keep
 * it in the [CredentialStore]. Lives in a ViewModel so a rotation doesn't
 * drop the poll.
 */
class SignInModel(app: Application) : AndroidViewModel(app) {
    private val store = CredentialStore(app)
    private val http = OkHttpClient.Builder().readTimeout(60, TimeUnit.SECONDS).build()
    private val flow = LoginFlow(http, userAgent = "ncsync (Android)")
    private var job: Job? = null

    private val _state = MutableStateFlow<SignInState>(
        store.load()?.let { SignInState.SignedIn(it.loginName, it.server.toString()) } ?: SignInState.SignedOut()
    )
    val state: StateFlow<SignInState> = _state

    /** Starts the sign-in; the screen opens the login page once the state is [SignInState.Waiting]. */
    fun start(serverAddress: String) {
        if (serverAddress.isBlank()) { _state.value = SignInState.SignedOut("Type your server's address first."); return }
        job?.cancel()
        job = viewModelScope.launch {
            _state.value = SignInState.Starting
            try {
                val started = withContext(Dispatchers.IO) { flow.start(serverAddress) }
                _state.value = SignInState.Waiting(started.loginUrl)
                val until = System.currentTimeMillis() + 20 * 60_000
                var ok: LoginFlow.Approved? = null
                // While the user is in the browser, Android may freeze this app, and a
                // poll that was in flight then fails on resume. A network error here
                // is only a missed poll: keep going until the token runs out.
                while (ok == null) {
                    ok = try {
                        withContext(Dispatchers.IO) { flow.poll(started) }
                    } catch (e: IOException) {
                        Log.w(TAG, "login poll failed, trying again: ${Logs.err(e)}")
                        http.connectionPool.evictAll()
                        null
                    }
                    if (ok == null) {
                        if (System.currentTimeMillis() > until) throw town.kind.ncsync.engine.LoginTimedOut()
                        delay(2_000)
                    }
                }
                val approved = ok
                val info = withContext(Dispatchers.IO) {
                    try { ServerProbe.detect(http, approved.account()) }
                    catch (e: IOException) {
                        Log.w(TAG, "check of the new app password failed, trying once more: ${Logs.err(e)}")
                        http.connectionPool.evictAll()
                        ServerProbe.detect(http, approved.account())
                    }
                }
                withContext(Dispatchers.IO) { store.save(approved.server, approved.loginName, approved.appPassword) }
                LiveService.restart(getApplication())
                _state.value = SignInState.SignedIn(approved.loginName, approved.server,
                    listOfNotNull(info.productName, info.version).joinToString(" ").ifEmpty { null })
            } catch (e: town.kind.ncsync.engine.LoginTimedOut) {
                _state.value = SignInState.SignedOut(e.message)
            } catch (e: DavException) {
                _state.value = SignInState.SignedOut("The server said: ${e.message}")
            } catch (e: IOException) {
                Log.w(TAG, "sign-in failed: ${Logs.err(e)}")
                _state.value = SignInState.SignedOut("Couldn't reach the server (${e.javaClass.simpleName}: ${e.message})")
            } catch (e: IllegalArgumentException) {
                _state.value = SignInState.SignedOut("That doesn't look like a web address.")
            }
        }
    }

    fun cancel() { job?.cancel(); _state.value = SignInState.SignedOut() }

    /** Forgets the account on this phone. The app password stays in "Devices & sessions" until revoked there. */
    fun signOut() {
        job?.cancel()
        viewModelScope.launch {
            withContext(Dispatchers.IO) { store.clear() }
            LiveService.restart(getApplication())
            _state.value = SignInState.SignedOut()
        }
    }

    /** The stored account, for the parts of the app that sync. */
    fun account(): Account? = store.load()

    override fun onCleared() {
        http.dispatcher.executorService.shutdown()
        http.connectionPool.evictAll()
    }
}
