package dev.oryxisandroid

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import uniffi.oryxis_mobile.CommandResult
import uniffi.oryxis_mobile.ConnectPrompts
import uniffi.oryxis_mobile.Host
import uniffi.oryxis_mobile.HostDraft
import uniffi.oryxis_mobile.HostKeyDecision
import uniffi.oryxis_mobile.HostKeyPrompt
import uniffi.oryxis_mobile.LoginPrompt
import uniffi.oryxis_mobile.MobileException
import uniffi.oryxis_mobile.MobileVault

enum class Phase { Loading, Create, Locked, Open }

/** A question the engine is waiting on. */
sealed interface Question {
    data class HostKey(val prompt: HostKeyPrompt, val answer: CompletableDeferred<HostKeyDecision>) : Question
    data class Login(val prompt: LoginPrompt, val answer: CompletableDeferred<List<String>?>) : Question
}

data class UiState(
    val phase: Phase = Phase.Loading,
    val busy: Boolean = false,
    val error: String? = null,
    val hosts: List<Host> = emptyList(),
    val question: Question? = null,
    val result: CommandResult? = null,
)

class AppModel(app: Application) : AndroidViewModel(app), ConnectPrompts {
    private val state = MutableStateFlow(UiState())
    val ui: StateFlow<UiState> = state.asStateFlow()

    private lateinit var vault: MobileVault

    init {
        work {
            vault = MobileVault.open(app.filesDir.resolve("vault.db").path)
            state.update { it.copy(phase = if (vault.isInitialized()) Phase.Locked else Phase.Create) }
        }
    }

    fun create(password: String) = work {
        vault.create(password)
        showHosts()
    }

    fun unlock(password: String) = work {
        vault.unlock(password)
        showHosts()
    }

    fun lock() {
        vault.lock()
        state.value = UiState(phase = Phase.Locked)
    }

    fun save(draft: HostDraft) = work {
        vault.saveHost(draft)
        showHosts()
    }

    fun delete(host: Host) = work {
        vault.deleteHost(host.id)
        showHosts()
    }

    fun run(host: Host, command: String) = work {
        state.update { it.copy(result = null) }
        val result = vault.runCommand(host.id, command, this@AppModel)
        state.update { it.copy(result = result) }
    }

    fun clear() = state.update { it.copy(result = null, error = null) }

    override suspend fun hostKey(prompt: HostKeyPrompt): HostKeyDecision =
        ask(CompletableDeferred()) { Question.HostKey(prompt, it) }

    override suspend fun login(prompt: LoginPrompt): List<String>? =
        ask(CompletableDeferred()) { Question.Login(prompt, it) }

    private suspend fun <T> ask(answer: CompletableDeferred<T>, question: (CompletableDeferred<T>) -> Question): T {
        state.update { it.copy(question = question(answer)) }
        try {
            return answer.await()
        } finally {
            state.update { it.copy(question = null) }
        }
    }

    private fun showHosts() {
        val hosts = vault.hosts()
        state.update { it.copy(phase = Phase.Open, hosts = hosts) }
    }

    /** One call to the engine at a time, off the main thread. */
    private fun work(block: suspend () -> Unit) {
        if (state.value.busy) return
        state.update { it.copy(busy = true, error = null) }
        viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) { block() }
            } catch (e: MobileException) {
                state.update { it.copy(error = e.message) }
            } finally {
                state.update { it.copy(busy = false) }
            }
        }
    }
}
