package com.bvb.android.feature.auth

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.autofill.ContentType
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.contentType
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import coil.compose.AsyncImage
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import android.content.Context
import com.bvb.android.BuildConfig
import com.bvb.android.ui.components.LoadingButton
import com.bvb.android.core.network.ApiError
import com.bvb.android.core.security.EncryptedPrefs
import com.bvb.android.data.model.CreateAvatarResponse
import com.bvb.android.data.model.RegistrationTicket
import com.bvb.android.data.repository.AuthRepository
import com.bvb.android.ui.components.ErrorBanner
import com.bvb.android.ui.components.InvoiceSheet
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

data class CreateAvatarUiState(
    val loading: Boolean = false,
    val error: String? = null,
    val avatarId: String? = null,
    val mnemonic: String? = null,
    // --- Paid account creation (inert when paymentRequired is false) ---
    val paymentRequired: Boolean = false,
    val feeSats: Long = 0,
    // Set while the payment step is showing the Lightning invoice.
    val ticket: RegistrationTicket? = null,
    val awaitingPayment: Boolean = false,
    // Resumed an already-paid-but-not-consumed ticket: only the password is
    // needed to finish (no new invoice, no Turnstile).
    val resumePaid: Boolean = false,
)

@HiltViewModel
class CreateAvatarViewModel @Inject constructor(
    private val authRepository: AuthRepository,
    @ApplicationContext context: Context,
) : ViewModel() {
    val uiState = MutableStateFlow(CreateAvatarUiState())

    // Persists the prepaid ticket id across app restarts (web parity with the
    // localStorage handle), so a user who paid but closed the app before the
    // avatar was created can resume and finish without paying twice.
    private val prefs = EncryptedPrefs(context, "bvb_registration")

    // Held in memory so the status-poll can finish creation with the password
    // the user already typed (never persisted).
    private var pendingPassword: String = ""
    private var pollJob: Job? = null

    init {
        loadConfig()
    }

    private fun loadConfig() {
        viewModelScope.launch {
            try {
                val cfg = authRepository.getRegistrationConfig()
                uiState.value = uiState.value.copy(
                    paymentRequired = cfg.paymentRequired,
                    feeSats = cfg.feeSats,
                )
                if (cfg.paymentRequired) {
                    val stored = prefs.getString(KEY_TICKET)
                    if (!stored.isNullOrBlank() && stored != "undefined" && stored != "null") {
                        resumeTicket(stored)
                    } else if (!stored.isNullOrBlank()) {
                        prefs.putString(KEY_TICKET, null)
                    }
                }
            } catch (e: Exception) {
                // On any error default to the free flow; the server still enforces
                // whatever it is configured to, so this cannot bypass payment.
                uiState.value = uiState.value.copy(paymentRequired = false)
            }
        }
    }

    private suspend fun resumeTicket(storedId: String) {
        try {
            val t = authRepository.getRegistrationStatus(storedId)
            when (t.status) {
                "pending" -> {
                    uiState.value = uiState.value.copy(ticket = t, awaitingPayment = true)
                    startPolling(t.ticketId)
                }
                "paid" -> {
                    // Paid but not yet consumed: ask the password again and finish.
                    uiState.value = uiState.value.copy(ticket = t, resumePaid = true, awaitingPayment = false)
                }
                else -> prefs.putString(KEY_TICKET, null) // consumed / expired / unknown
            }
        } catch (e: Exception) {
            prefs.putString(KEY_TICKET, null)
        }
    }

    /**
     * Form submit. Free flow: create the avatar directly. Paid flow: create the
     * Lightning invoice (Turnstile guards this call) and move to the payment
     * step; the avatar is created later, once the invoice settles. When resuming
     * an already-paid ticket, finish directly with that ticket.
     */
    fun submit(password: String, confirm: String, turnstileToken: String?) {
        if (password.length < 12) {
            uiState.value = uiState.value.copy(error = "Password must be at least 12 characters")
            return
        }
        if (password != confirm) {
            uiState.value = uiState.value.copy(error = "Passwords do not match")
            return
        }
        pendingPassword = password
        val state = uiState.value
        uiState.value = state.copy(loading = true, error = null)
        viewModelScope.launch {
            try {
                when {
                    state.paymentRequired && state.resumePaid && state.ticket != null ->
                        finishWithTicket(state.ticket.ticketId)

                    state.paymentRequired -> {
                        val t = authRepository.createRegistrationInvoice(turnstileToken)
                        if (t.ticketId.isBlank() || t.paymentRequest.isBlank()) {
                            uiState.value = uiState.value.copy(
                                loading = false,
                                error = "Could not start the payment. Please try again.",
                            )
                            return@launch
                        }
                        prefs.putString(KEY_TICKET, t.ticketId)
                        uiState.value = uiState.value.copy(loading = false, ticket = t, awaitingPayment = true)
                        startPolling(t.ticketId)
                    }

                    else -> {
                        val resp = authRepository.createAvatar(password, "", turnstileToken)
                        onCreated(resp)
                    }
                }
            } catch (e: Exception) {
                uiState.value = uiState.value.copy(loading = false, error = ApiError.messageOf(e))
            }
        }
    }

    // Creates the avatar with an already-paid ticket. No Turnstile: the backend
    // skips it for the create call in paid mode (the paid ticket is the proof).
    private suspend fun finishWithTicket(ticketId: String) {
        val resp = authRepository.createAvatar(pendingPassword, "", null, ticketId)
        prefs.putString(KEY_TICKET, null)
        onCreated(resp)
    }

    private fun onCreated(resp: CreateAvatarResponse) {
        pollJob?.cancel()
        uiState.value = uiState.value.copy(
            loading = false,
            avatarId = resp.user.avatarId,
            mnemonic = resp.mnemonic,
            ticket = null,
            awaitingPayment = false,
            resumePaid = false,
        )
    }

    private fun startPolling(ticketId: String) {
        pollJob?.cancel()
        pollJob = viewModelScope.launch {
            while (isActive) {
                delay(POLL_INTERVAL_MS)
                try {
                    val t = authRepository.getRegistrationStatus(ticketId)
                    when (t.status) {
                        "paid" -> {
                            uiState.value = uiState.value.copy(loading = true)
                            try {
                                finishWithTicket(ticketId)
                            } catch (e: Exception) {
                                uiState.value = uiState.value.copy(loading = false, error = ApiError.messageOf(e))
                            }
                            return@launch
                        }
                        "consumed" -> {
                            prefs.putString(KEY_TICKET, null)
                            return@launch
                        }
                        // "pending"/"expired": keep polling; the countdown in the
                        // invoice UI surfaces expiry and the user can start over.
                    }
                } catch (e: Exception) {
                    if (ApiError.statusOf(e) == 404) {
                        prefs.putString(KEY_TICKET, null)
                        return@launch
                    }
                    // transient error: retried on the next tick
                }
            }
        }
    }

    /**
     * Cancel the payment step. Safety net mirroring the web: re-check the ticket
     * before discarding it, because the user may have paid moments earlier (or a
     * grace-window payment may have landed). A paid ticket is finished instead of
     * thrown away; only genuinely unpaid tickets are dropped.
     */
    fun cancelPayment() {
        if (uiState.value.loading) return
        val current = uiState.value.ticket
        if (current == null) {
            resetToForm()
            return
        }
        uiState.value = uiState.value.copy(loading = true)
        viewModelScope.launch {
            var status: String? = null
            try {
                status = authRepository.getRegistrationStatus(current.ticketId).status
            } catch (e: Exception) {
                // Status check failed: treat as unpaid and fall through to cancel.
            }
            if (status == "paid") {
                try {
                    finishWithTicket(current.ticketId)
                } catch (e: Exception) {
                    uiState.value = uiState.value.copy(loading = false, error = ApiError.messageOf(e))
                }
                return@launch
            }
            prefs.putString(KEY_TICKET, null)
            resetToForm()
        }
    }

    private fun resetToForm() {
        pollJob?.cancel()
        uiState.value = uiState.value.copy(
            loading = false,
            ticket = null,
            awaitingPayment = false,
            resumePaid = false,
        )
    }

    private companion object {
        const val KEY_TICKET = "registration_ticket_id"
        const val POLL_INTERVAL_MS = 4000L
    }
}

/** Shows a recovery mnemonic that the user must acknowledge before continuing. */
@Composable
fun MnemonicDialog(title: String, mnemonic: String, onConfirm: () -> Unit, avatarId: String? = null) {
    Dialog(
        onDismissRequest = { /* must acknowledge explicitly */ },
        properties = DialogProperties(
            dismissOnBackPress = false,
            dismissOnClickOutside = false,
            usePlatformDefaultWidth = false,
        ),
    ) {
        Surface(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            shape = RoundedCornerShape(20.dp),
            color = MaterialTheme.colorScheme.surface,
        ) {
            Column(
                modifier = Modifier
                    .verticalScroll(rememberScrollState())
                    .padding(24.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Text(title, style = MaterialTheme.typography.headlineSmall)

                avatarId?.let { id ->
                    Spacer(Modifier.height(16.dp))
                    AsyncImage(
                        model = "${BuildConfig.BASE_URL}/api/avatar/$id.png?size=256&v=4",
                        contentDescription = "Avatar $id",
                        modifier = Modifier
                            .size(96.dp)
                            .clip(CircleShape),
                    )
                    Spacer(Modifier.height(8.dp))
                    Text(
                        id,
                        style = MaterialTheme.typography.titleLarge,
                        color = MaterialTheme.colorScheme.primary,
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.Bold,
                    )
                    Text(
                        "This is your avatar ID: write it down, it is your username.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center,
                    )
                }

                Spacer(Modifier.height(16.dp))
                Text(
                    "Write down these 12 words. They are the ONLY way to recover your wallet funds; they will never be shown again.",
                    style = MaterialTheme.typography.bodyMedium,
                    textAlign = TextAlign.Center,
                )
                Spacer(Modifier.height(16.dp))

                val words = mnemonic.trim().split(Regex("\\s+"))
                SelectionContainer {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        words.chunked(3).forEachIndexed { rowIndex, rowWords ->
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                rowWords.forEachIndexed { colIndex, word ->
                                    val number = rowIndex * 3 + colIndex + 1
                                    Row(
                                        modifier = Modifier
                                            .weight(1f)
                                            .background(
                                                MaterialTheme.colorScheme.surfaceVariant,
                                                RoundedCornerShape(8.dp),
                                            )
                                            .padding(vertical = 10.dp, horizontal = 8.dp),
                                        horizontalArrangement = Arrangement.Center,
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        Text(
                                            "$number. ",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                        Text(
                                            word,
                                            style = MaterialTheme.typography.bodyMedium,
                                            fontWeight = FontWeight.SemiBold,
                                            fontFamily = FontFamily.Monospace,
                                        )
                                    }
                                }
                            }
                        }
                    }
                }

                Spacer(Modifier.height(24.dp))
                Button(onClick = onConfirm, modifier = Modifier.fillMaxWidth()) {
                    Text("I HAVE SAVED MY RECOVERY PHRASE", fontWeight = FontWeight.Bold)
                }
            }
        }
    }
}

@Composable
fun CreateAvatarScreen(
    onDone: () -> Unit,
    viewModel: CreateAvatarViewModel = hiltViewModel(),
) {
    val state by viewModel.uiState.collectAsState()
    var password by remember { mutableStateOf("") }
    var confirm by remember { mutableStateOf("") }
    var turnstileToken by remember { mutableStateOf<String?>(null) }
    var turnstileResetKey by remember { mutableStateOf(0) }

    // Turnstile tokens are single-use: a failed attempt consumed the token,
    // so reset the widget to get a fresh one (like the web client does).
    LaunchedEffect(state.error) {
        if (state.error != null && BuildConfig.TURNSTILE_SITE_KEY.isNotEmpty()) {
            turnstileToken = null
            turnstileResetKey++
        }
    }

    state.mnemonic?.let { mnemonic ->
        MnemonicDialog(
            title = "Avatar created",
            mnemonic = mnemonic,
            avatarId = state.avatarId,
            onConfirm = onDone,
        )
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(24.dp),
    ) {
        Text("Create avatar", style = MaterialTheme.typography.headlineMedium)
        Spacer(Modifier.height(8.dp))
        Text(
            if (state.resumePaid) {
                "Payment received. Enter your password to finish creating your avatar."
            } else {
                "No email, no phone. You get a random avatar identity and a self-custodial Bitcoin & Liquid wallet. Choose a strong password: it protects your wallet keys."
            },
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        if (state.paymentRequired && !state.resumePaid && state.feeSats > 0) {
            Spacer(Modifier.height(12.dp))
            Text(
                "Account creation fee: ${state.feeSats} sats (one-time, non-refundable)",
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.primary,
            )
        }

        Spacer(Modifier.height(24.dp))

        state.error?.let {
            ErrorBanner(it)
            Spacer(Modifier.height(16.dp))
        }

        OutlinedTextField(
            value = password,
            onValueChange = { password = it },
            label = { Text("Password (min 12 characters)") },
            singleLine = true,
            modifier = Modifier
                .fillMaxWidth()
                .semantics { contentType = ContentType.NewPassword },
            visualTransformation = PasswordVisualTransformation(),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
        )
        Spacer(Modifier.height(12.dp))
        OutlinedTextField(
            value = confirm,
            onValueChange = { confirm = it },
            label = { Text("Confirm password") },
            singleLine = true,
            modifier = Modifier
                .fillMaxWidth()
                .semantics { contentType = ContentType.NewPassword },
            visualTransformation = PasswordVisualTransformation(),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
        )

        // Turnstile proves a human when creating the invoice (paid) or the avatar
        // (free). It is NOT shown when resuming an already-paid ticket: the paid
        // ticket is the anti-bot proof and the backend skips Turnstile there.
        val showTurnstile = BuildConfig.TURNSTILE_SITE_KEY.isNotEmpty() && !state.resumePaid
        if (showTurnstile) {
            Spacer(Modifier.height(16.dp))
            TurnstileWebView(
                siteKey = BuildConfig.TURNSTILE_SITE_KEY,
                onToken = { turnstileToken = it },
                resetKey = turnstileResetKey,
            )
        }

        val buttonLabel = when {
            state.paymentRequired && !state.resumePaid -> "Continue to payment"
            else -> "Create avatar"
        }

        Spacer(Modifier.height(24.dp))
        LoadingButton(
            onClick = { viewModel.submit(password, confirm, turnstileToken) },
            loading = state.loading,
            enabled = !showTurnstile || turnstileToken != null,
            modifier = Modifier.fillMaxWidth(),
        ) { Text(buttonLabel) }
    }

    // Paid flow: once an invoice is issued, show it in a bottom sheet and wait
    // for settlement. The status poll in the ViewModel auto-creates the avatar
    // (then the mnemonic dialog above appears). Dismiss/Cancel re-checks the
    // ticket so a just-paid invoice is never discarded.
    if (state.awaitingPayment && state.ticket != null) {
        val ticket = state.ticket!!
        InvoiceSheet(
            title = "Account registration",
            bolt11 = ticket.paymentRequest,
            amountSat = ticket.amountSats,
            expiresAt = ticket.expiresAt,
            onDismiss = { viewModel.cancelPayment() },
            dismissLabel = "Cancel",
            statusText = if (state.loading) "Creating your avatar…" else "Waiting for payment…",
        )
    }
}
