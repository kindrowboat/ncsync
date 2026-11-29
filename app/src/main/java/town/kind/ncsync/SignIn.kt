package town.kind.ncsync

import android.app.Application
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
                while (ok == null) {
                    ok = withContext(Dispatchers.IO) { flow.poll(started) }
                    if (ok == null) {
                        if (System.currentTimeMillis() > until) throw town.kind.ncsync.engine.LoginTimedOut()
                        delay(2_000)
                    }
                }
                val info = withContext(Dispatchers.IO) { ServerProbe.detect(http, ok.account()) }
                withContext(Dispatchers.IO) { store.save(ok.server, ok.loginName, ok.appPassword) }
                _state.value = SignInState.SignedIn(ok.loginName, ok.server,
                    listOfNotNull(info.productName, info.version).joinToString(" ").ifEmpty { null })
            } catch (e: town.kind.ncsync.engine.LoginTimedOut) {
                _state.value = SignInState.SignedOut(e.message)
            } catch (e: DavException) {
                _state.value = SignInState.SignedOut("The server said: ${e.message}")
            } catch (e: IOException) {
                _state.value = SignInState.SignedOut("Couldn't reach the server: ${e.message}")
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
