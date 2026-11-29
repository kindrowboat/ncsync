package town.kind.ncsync

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme(colorScheme = if (isSystemInDarkTheme()) darkColorScheme() else lightColorScheme()) {
                Surface(Modifier.fillMaxSize()) { SignInScreen() }
            }
        }
    }

    // Live mode also runs while the app is on screen (a rotation doesn't count as leaving).
    override fun onStart() { super.onStart(); LiveService.appOpen = true; LiveService.refresh(this) }
    override fun onStop() {
        super.onStop()
        if (!isChangingConfigurations) { LiveService.appOpen = false; LiveService.refresh(this) }
    }
}

@Composable
fun SignInScreen(model: SignInModel = viewModel()) {
    val state by model.state.collectAsState()
    val context = LocalContext.current
    var address by rememberSaveable { mutableStateOf("") }

    // Open the login page once per sign-in attempt.
    val waiting = state as? SignInState.Waiting
    LaunchedEffect(waiting?.loginUrl) {
        waiting?.let { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(it.loginUrl))) }
    }

    Column(
        Modifier.safeDrawingPadding().verticalScroll(rememberScrollState()).padding(24.dp).fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Text("ncsync", style = MaterialTheme.typography.headlineMedium)
        when (val s = state) {
            is SignInState.SignedOut -> {
                Text("Sign in to your Nextcloud. Your browser will open the server's own sign-in page, and ncsync gets an app password of its own.")
                OutlinedTextField(
                    value = address, onValueChange = { address = it },
                    label = { Text("Server address") },
                    placeholder = { Text("cloud.example.org") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Go),
                    modifier = Modifier.fillMaxWidth(),
                )
                s.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                Button(onClick = { model.start(address) }) { Text("Sign in") }
            }
            SignInState.Starting -> Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                CircularProgressIndicator(); Text("Contacting the server…")
            }
            is SignInState.Waiting -> {
                Text("Approve the sign-in in your browser, then come back here. The page is good for 20 minutes.")
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    OutlinedButton(onClick = { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(s.loginUrl))) }) { Text("Open the page again") }
                    OutlinedButton(onClick = { model.cancel() }) { Text("Cancel") }
                }
            }
            is SignInState.SignedIn -> {
                Text("Signed in as ${s.loginName}\n${s.server}" + (s.detail?.let { "\n$it" } ?: ""))
                Text("To remove ncsync's access entirely, also revoke \"ncsync (Android)\" under Settings › Security › Devices & sessions on the server.",
                    style = MaterialTheme.typography.bodySmall)
                OutlinedButton(onClick = { model.signOut() }) { Text("Sign out on this phone") }
                PairSection()
            }
        }
    }
}
