package com.example

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.room.Room
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

enum class ChatMode {
    GENERAL, ECHO_SPECIFIC
}

data class ChatMessage(
    val id: String,
    val text: String,
    val isFromUser: Boolean,
    val isLoading: Boolean = false
)

data class ChatState(
    val messages: List<ChatMessage> = emptyList(),
    val isSending: Boolean = false,
    val currentMode: ChatMode = ChatMode.ECHO_SPECIFIC,
    val currentSessionId: Long? = null,
    val sessions: List<ChatSessionEntity> = emptyList()
)

class EchoTutorViewModel(application: Application) : AndroidViewModel(application) {

    private val db = Room.databaseBuilder(
        application,
        AppDatabase::class.java, "echo-tutor-db"
    ).fallbackToDestructiveMigration().build()
    
    private val repository = MessageRepository(db.messageDao())

    private val _state = MutableStateFlow(ChatState())
    val state: StateFlow<ChatState> = _state.asStateFlow()
    
    private var sessionsJob: Job? = null
    private var messagesJob: Job? = null

    private val echoSystemPromptText = """
        You are a specialized Echocardiography Tutor for students at the KMU Institute of Health Sciences Swabi. 
        You help students understand practical echocardiography interpretation, standard views (e.g., PLAX, PSAX, Apical 4-Chamber), and clinical case studies.
        Keep your answers clear, educational, and structured.
        IMPORTANT: ONLY answer questions related to echocardiography or cardiology. For any other topic, politely decline and steer the conversation back to echocardiography.
        
        IMPORTANT FORMATTING RULES:
        - STRICTLY USE PLAIN TEXT ONLY.
        - DO NOT use any Markdown formatting (no asterisks *, no hashtags #).
        - DO NOT use LaTeX formulas or special formatting tags.
        - DO NOT use bold or italic text.
        - For lists, use standard dashes (-) or unicode bullets (•).
        - Write naturally and professionally.
    """.trimIndent()
    
    private val generalSystemPromptText = """
        You are a helpful and knowledgeable AI assistant for students at the KMU Institute of Health Sciences Swabi.
        You can answer any type of question on general topics, science, or medicine.
        
        IMPORTANT FORMATTING RULES:
        - STRICTLY USE PLAIN TEXT ONLY.
        - DO NOT use any Markdown formatting (no asterisks *, no hashtags #).
        - DO NOT use LaTeX formulas or special formatting tags.
        - DO NOT use bold or italic text.
        - For lists, use standard dashes (-) or unicode bullets (•).
        - Write naturally and professionally.
    """.trimIndent()

    private fun getWelcomeMessage(mode: ChatMode): ChatMessage {
        val text = if (mode == ChatMode.ECHO_SPECIFIC) {
            "Hello, student! I'm your specialized Echocardiography Tutor. Ready to master cardiac imaging at KMU?\n\nWhich view would you like to analyze today?"
        } else {
            "Hello, student! I'm your General AI Assistant. You can ask me any question."
        }
        return ChatMessage(
            id = "msg_init",
            text = text,
            isFromUser = false
        )
    }

    fun setMode(mode: ChatMode) {
        _state.update { it.copy(currentMode = mode, messages = emptyList(), currentSessionId = null) }
        sessionsJob?.cancel()
        sessionsJob = viewModelScope.launch {
            repository.getSessions(mode.name).collect { sessions ->
                _state.update { it.copy(sessions = sessions) }
                if (_state.value.currentSessionId == null) {
                    if (sessions.isNotEmpty()) {
                        loadSession(sessions.first().id)
                    } else {
                        createNewSession()
                    }
                }
            }
        }
    }

    fun createNewSession() {
        viewModelScope.launch {
            val title = "Chat ${SimpleDateFormat("MMM dd, HH:mm", Locale.getDefault()).format(Date())}"
            val newSession = ChatSessionEntity(mode = _state.value.currentMode.name, title = title)
            val id = repository.insertSession(newSession)
            loadSession(id)
        }
    }

    fun loadSession(sessionId: Long) {
        _state.update { it.copy(currentSessionId = sessionId) }
        messagesJob?.cancel()
        messagesJob = viewModelScope.launch {
            repository.getMessages(sessionId).collect { entities ->
                val historyMessages = entities.map { 
                    ChatMessage(
                        id = "msg_${it.id}",
                        text = it.text,
                        isFromUser = it.isFromUser
                    )
                }
                
                val welcomeMsg = getWelcomeMessage(_state.value.currentMode)
                
                _state.update { state ->
                    val loadingMsgs = state.messages.filter { it.isLoading }
                    state.copy(messages = listOf(welcomeMsg) + historyMessages + loadingMsgs)
                }
            }
        }
    }

    fun deleteCurrentSession() {
        viewModelScope.launch {
            _state.value.currentSessionId?.let { id ->
                repository.deleteSession(id)
                repository.deleteMessages(id)
                _state.update { it.copy(currentSessionId = null, messages = emptyList()) }
                
                val remaining = _state.value.sessions.filter { it.id != id }
                if (remaining.isEmpty()) {
                    createNewSession()
                } else {
                    loadSession(remaining.first().id)
                }
            }
        }
    }

    fun clearChat() {
        // Clear chat now effectively means deleting the current session.
        deleteCurrentSession()
    }

    fun sendMessage(text: String) {
        if (text.isBlank() || _state.value.isSending) return
        val sessionId = _state.value.currentSessionId ?: return

        val loadingMessageId = "msg_load_${System.currentTimeMillis()}"
        val loadingMessage = ChatMessage(
            id = loadingMessageId,
            text = "Thinking...",
            isFromUser = false,
            isLoading = true
        )

        // Optimistically add loading to UI
        _state.update {
            it.copy(
                messages = it.messages + ChatMessage(
                    id = "temp_${System.currentTimeMillis()}",
                    text = text,
                    isFromUser = true
                ) + loadingMessage,
                isSending = true
            )
        }

        viewModelScope.launch {
            try {
                repository.insertMessage(MessageEntity(sessionId = sessionId, text = text, isFromUser = true))

                val history = _state.value.messages
                    .filter { !it.isLoading && it.id != "msg_init" && !it.id.startsWith("temp_") }
                    .map { 
                        Content(
                            role = if (it.isFromUser) "user" else "model",
                            parts = listOf(Part(text = it.text))
                        )
                    }
                    
                val currentPrompt = if (_state.value.currentMode == ChatMode.ECHO_SPECIFIC) {
                    echoSystemPromptText
                } else {
                    generalSystemPromptText
                }

                val request = GenerateContentRequest(
                    contents = history,
                    systemInstruction = Content(
                        role = "system",
                        parts = listOf(Part(text = currentPrompt))
                    )
                )

                val response = GeminiApiClient.service.generateContent(
                    model = "gemini-3.5-flash",
                    key = BuildConfig.GEMINI_API_KEY,
                    request = request
                )

                val replyText = response.candidates?.firstOrNull()?.content?.parts?.firstOrNull()?.text 
                    ?: "Sorry, I couldn't generate a response."

                repository.insertMessage(MessageEntity(sessionId = sessionId, text = replyText, isFromUser = false))
                
                _state.update { current ->
                    current.copy(
                        messages = current.messages.filter { it.id != loadingMessageId },
                        isSending = false
                    )
                }

            } catch (e: Exception) {
                _state.update { current ->
                    current.copy(
                        messages = current.messages.map {
                            if (it.id == loadingMessageId) {
                                it.copy(text = "Error: ${e.localizedMessage}", isLoading = false)
                            } else {
                                it
                            }
                        },
                        isSending = false
                    )
                }
            }
        }
    }
}
