package com.github.damontecres.wholphin.ui.setup

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.tv.material3.ListItem
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import com.github.damontecres.wholphin.R
import com.github.damontecres.wholphin.plex.PlexAccount
import com.github.damontecres.wholphin.plex.PlexAuthService
import com.github.damontecres.wholphin.plex.PlexServerResource
import com.github.damontecres.wholphin.services.NavigationManager
import com.github.damontecres.wholphin.services.SetupDestination
import com.github.damontecres.wholphin.services.SetupNavigationManager
import com.github.damontecres.wholphin.ui.components.BasicDialog
import com.github.damontecres.wholphin.ui.components.CircularProgress
import com.github.damontecres.wholphin.ui.components.EditTextBox
import com.github.damontecres.wholphin.ui.components.TextButton
import com.github.damontecres.wholphin.ui.isNotNullOrBlank
import com.github.damontecres.wholphin.ui.launchIO
import com.github.damontecres.wholphin.ui.tryRequestFocus
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import timber.log.Timber
import javax.inject.Inject

sealed interface PlexLoginState {
    data object Loading : PlexLoginState

    data class WaitingForLink(
        val code: String,
    ) : PlexLoginState

    data class ChooseServer(
        val account: PlexAccount,
        val servers: List<PlexServerResource>,
    ) : PlexLoginState

    data class Connecting(
        val name: String,
    ) : PlexLoginState

    data object Manual : PlexLoginState

    data class Error(
        val message: String,
    ) : PlexLoginState
}

@HiltViewModel
class PlexLoginViewModel
    @Inject
    constructor(
        private val plexAuthService: PlexAuthService,
        private val navigationManager: NavigationManager,
        private val setupNavigationManager: SetupNavigationManager,
    ) : ViewModel() {
        private val _state = MutableStateFlow<PlexLoginState>(PlexLoginState.Loading)
        val state: StateFlow<PlexLoginState> = _state

        private var pinJob: Job? = null
        private var lastChooseServer: PlexLoginState.ChooseServer? = null

        fun startPinLogin() {
            pinJob?.cancel()
            _state.value = PlexLoginState.Loading
            pinJob =
                viewModelScope.launchIO {
                    try {
                        val pin = plexAuthService.createPin()
                        _state.value = PlexLoginState.WaitingForLink(pin.code)
                        // PINs expire after 15 minutes
                        val deadline = System.currentTimeMillis() + 15 * 60 * 1000
                        var token: String? = null
                        while (isActive && token == null && System.currentTimeMillis() < deadline) {
                            delay(2000)
                            token =
                                try {
                                    plexAuthService.checkPin(pin)
                                } catch (ex: Exception) {
                                    Timber.w(ex, "Error checking Plex PIN")
                                    null
                                }
                        }
                        if (token == null) {
                            _state.value = PlexLoginState.Error("The code expired, please try again")
                            return@launchIO
                        }
                        loadServers(token)
                    } catch (ex: Exception) {
                        Timber.e(ex, "Error signing in to Plex")
                        _state.value = PlexLoginState.Error(ex.localizedMessage ?: "Error signing in to Plex")
                    }
                }
        }

        private suspend fun loadServers(token: String) {
            _state.value = PlexLoginState.Loading
            val account = plexAuthService.getAccount(token)
            val servers = plexAuthService.getServers(token)
            val choose = PlexLoginState.ChooseServer(account, servers)
            lastChooseServer = choose
            _state.value = choose
        }

        fun selectServer(
            account: PlexAccount,
            server: PlexServerResource,
        ) {
            viewModelScope.launchIO {
                _state.value = PlexLoginState.Connecting(server.name)
                try {
                    val token = server.accessToken ?: account.token
                    val connection = plexAuthService.findConnection(server, token)
                    if (connection == null) {
                        _state.value = PlexLoginState.Error("Could not connect to ${server.name} using any of its addresses")
                        return@launchIO
                    }
                    val current = plexAuthService.addServer(connection, server.name, token, account, server.connections)
                    navigationManager.reloadHome()
                    setupNavigationManager.navigateTo(SetupDestination.AppContent(current))
                } catch (ex: Exception) {
                    Timber.e(ex, "Error adding Plex server")
                    _state.value = PlexLoginState.Error(ex.localizedMessage ?: "Error connecting to ${server.name}")
                }
            }
        }

        fun showManual() {
            pinJob?.cancel()
            _state.value = PlexLoginState.Manual
        }

        fun addManual(
            url: String,
            token: String,
        ) {
            viewModelScope.launchIO {
                _state.value = PlexLoginState.Connecting(url)
                try {
                    val fullUrl = if (url.startsWith("http")) url else "http://$url"
                    val withPort = if (Regex(""":\d+""").containsMatchIn(fullUrl.substringAfter("://"))) fullUrl else "${fullUrl.trimEnd('/')}:32400"
                    val account =
                        try {
                            plexAuthService.getAccount(token)
                        } catch (ex: Exception) {
                            Timber.w(ex, "Could not get Plex account for token")
                            null
                        }
                    val current = plexAuthService.addServer(withPort, null, token, account)
                    navigationManager.reloadHome()
                    setupNavigationManager.navigateTo(SetupDestination.AppContent(current))
                } catch (ex: Exception) {
                    Timber.e(ex, "Error adding Plex server manually")
                    _state.value = PlexLoginState.Error(ex.localizedMessage ?: "Error connecting to $url")
                }
            }
        }

        fun back() {
            lastChooseServer?.let { _state.value = it } ?: startPinLogin()
        }

        override fun onCleared() {
            pinJob?.cancel()
        }
    }

@Composable
fun PlexLoginDialog(
    onDismissRequest: () -> Unit,
    viewModel: PlexLoginViewModel = hiltViewModel(),
) {
    val state by viewModel.state.collectAsState()
    LaunchedEffect(Unit) { viewModel.startPinLogin() }
    BasicDialog(
        onDismissRequest = onDismissRequest,
        properties = DialogProperties(usePlatformDefaultWidth = false),
        elevation = 10.dp,
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.dp),
            modifier =
                Modifier
                    .padding(24.dp)
                    .fillMaxWidth(.45f),
        ) {
            Text(
                text = stringResource(R.string.plex_sign_in),
                style = MaterialTheme.typography.titleLarge,
                color = MaterialTheme.colorScheme.onSurface,
            )
            when (val st = state) {
                PlexLoginState.Loading -> {
                    CircularProgress(Modifier.size(48.dp))
                }

                is PlexLoginState.WaitingForLink -> {
                    val focusRequester = remember { FocusRequester() }
                    LaunchedEffect(Unit) { focusRequester.tryRequestFocus() }
                    Text(
                        text = stringResource(R.string.plex_link_instructions, PlexAuthService.LINK_URL),
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.onSurface,
                        textAlign = TextAlign.Center,
                    )
                    Text(
                        text = st.code,
                        style = MaterialTheme.typography.displayMedium,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.primary,
                    )
                    Text(
                        text = stringResource(R.string.plex_waiting_for_link),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    TextButton(
                        onClick = { viewModel.showManual() },
                        modifier = Modifier.focusRequester(focusRequester),
                    ) {
                        Text(text = stringResource(R.string.plex_manual))
                    }
                }

                is PlexLoginState.ChooseServer -> {
                    if (st.servers.isEmpty()) {
                        Text(
                            text = stringResource(R.string.plex_no_servers),
                            color = MaterialTheme.colorScheme.error,
                        )
                        TextButton(onClick = { viewModel.showManual() }) {
                            Text(text = stringResource(R.string.plex_manual))
                        }
                    } else {
                        Text(
                            text = stringResource(R.string.plex_choose_server),
                            style = MaterialTheme.typography.titleMedium,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                        LazyColumn(
                            modifier =
                                Modifier
                                    .fillMaxWidth()
                                    .heightIn(max = 320.dp),
                        ) {
                            itemsIndexed(st.servers) { index, server ->
                                val focusRequester = remember { FocusRequester() }
                                LaunchedEffect(Unit) { if (index == 0) focusRequester.tryRequestFocus() }
                                ListItem(
                                    selected = false,
                                    onClick = { viewModel.selectServer(st.account, server) },
                                    headlineContent = { Text(text = server.name) },
                                    supportingContent = {
                                        Text(
                                            text = stringResource(if (server.owned) R.string.plex_owned else R.string.plex_shared),
                                        )
                                    },
                                    modifier = Modifier.focusRequester(focusRequester),
                                )
                            }
                        }
                    }
                }

                is PlexLoginState.Connecting -> {
                    Text(
                        text = stringResource(R.string.plex_connecting, st.name),
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    CircularProgress(Modifier.size(48.dp))
                }

                PlexLoginState.Manual -> {
                    var url by remember { mutableStateOf("") }
                    var token by remember { mutableStateOf("") }
                    val focusRequester = remember { FocusRequester() }
                    LaunchedEffect(Unit) { focusRequester.tryRequestFocus() }
                    Text(text = stringResource(R.string.plex_server_url), color = MaterialTheme.colorScheme.onSurface)
                    EditTextBox(
                        value = url,
                        onValueChange = { url = it },
                        keyboardOptions =
                            KeyboardOptions(
                                capitalization = KeyboardCapitalization.None,
                                autoCorrectEnabled = false,
                                keyboardType = KeyboardType.Uri,
                                imeAction = ImeAction.Next,
                            ),
                        modifier =
                            Modifier
                                .focusRequester(focusRequester)
                                .fillMaxWidth(),
                    )
                    Text(text = stringResource(R.string.plex_token), color = MaterialTheme.colorScheme.onSurface)
                    EditTextBox(
                        value = token,
                        onValueChange = { token = it },
                        keyboardOptions =
                            KeyboardOptions(
                                capitalization = KeyboardCapitalization.None,
                                autoCorrectEnabled = false,
                                keyboardType = KeyboardType.Password,
                                imeAction = ImeAction.Done,
                            ),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    TextButton(
                        onClick = { viewModel.addManual(url.trim(), token.trim()) },
                        enabled = url.isNotNullOrBlank() && token.isNotNullOrBlank(),
                    ) {
                        Text(text = stringResource(R.string.submit))
                    }
                    TextButton(onClick = { viewModel.startPinLogin() }) {
                        Text(text = stringResource(R.string.plex_sign_in))
                    }
                }

                is PlexLoginState.Error -> {
                    val focusRequester = remember { FocusRequester() }
                    LaunchedEffect(Unit) { focusRequester.tryRequestFocus() }
                    Text(
                        text = st.message,
                        color = MaterialTheme.colorScheme.error,
                        textAlign = TextAlign.Center,
                    )
                    TextButton(
                        onClick = { viewModel.back() },
                        modifier = Modifier.focusRequester(focusRequester),
                    ) {
                        Text(text = stringResource(R.string.plex_retry))
                    }
                    TextButton(onClick = { viewModel.showManual() }) {
                        Text(text = stringResource(R.string.plex_manual))
                    }
                }
            }
        }
    }
}
