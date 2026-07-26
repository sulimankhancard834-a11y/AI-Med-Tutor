package com.example

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.room.Room
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class ChatMessage(
    val id: String,
    val text: String,
    val isFromUser: Boolean,
    val isLoading: Boolean = false
)

data class ChatState(
    val messages: List<ChatMessage> = emptyList(),
    val isSending: Boolean = false
)

class EchoTutorViewModel(application: Application) : AndroidViewModel(application) {

    private val db = Room.databaseBuilder(
        application,
        AppDatabase::class.java, "echo-tutor-db"
    ).build()
    
    private val repository = MessageRepository(db.messageDao())

    private val _state = MutableStateFlow(ChatState())
    val state: StateFlow<ChatState> = _state.asStateFlow()

    private val systemPromptText = """
        You are a specialized Echocardiography Tutor for students at the KMU Institute of Health Sciences Swabi. 
        You help students understand practical echocardiography interpretation, standard views (e.g., PLAX, PSAX, Apical 4-Chamber), and clinical case studies.
        Keep your answers clear, educational, and structured.
        
        IMPORTANT FORMATTING RULES:
        - STRICTLY USE PLAIN TEXT ONLY.
        - DO NOT use any Markdown formatting (no asterisks *, no hashtags #).
        - DO NOT use LaTeX formulas or special formatting tags.
        - DO NOT use bold or italic text.
        - For lists, use standard dashes (-) or unicode bullets (•).
        - Write naturally and professionally.
    """.trimIndent()

    init {
        viewModelScope.launch {
            repository.allMessages.collect { entities ->
                val historyMessages = entities.map { 
                    ChatMessage(
                        id = "msg_${it.id}",
                        text = it.text,
                        isFromUser = it.isFromUser
                    )
                }
                
                if (historyMessages.isEmpty()) {
                    // Initial greeting message
                    val welcomeMsg = ChatMessage(
                        id = "msg_init",
                        text = "Hello, student! I'm your specialized Echocardiography Tutor. Ready to master cardiac imaging at KMU?\n\nWhich view would you like to analyze today?",
                        isFromUser = false
                    )
                    _state.update {
                        it.copy(messages = listOf(welcomeMsg))
                    }
                } else {
                    // Prepend the history messages with the welcome message if not present
                    val welcomeMsg = ChatMessage(
                        id = "msg_init",
                        text = "Hello, student! I'm your specialized Echocardiography Tutor. Ready to master cardiac imaging at KMU?\n\nWhich view would you like to analyze today?",
                        isFromUser = false
                    )
                    _state.update { state ->
                        // Keep any loading messages from current state
                        val loadingMsgs = state.messages.filter { it.isLoading }
                        state.copy(messages = listOf(welcomeMsg) + historyMessages + loadingMsgs)
                    }
                }
            }
        }
    }

    fun clearChat() {
        viewModelScope.launch {
            repository.clearHistory()
        }
    }

    fun sendMessage(text: String) {
        if (text.isBlank() || _state.value.isSending) return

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
                // Save user message to DB
                repository.insert(MessageEntity(text = text, isFromUser = true))

                // Build history for API
                val history = _state.value.messages
                    .filter { !it.isLoading && it.id != "msg_init" }
                    .map { 
                        Content(
                            role = if (it.isFromUser) "user" else "model",
                            parts = listOf(Part(text = it.text))
                        )
                    }

                val request = GenerateContentRequest(
                    contents = history,
                    systemInstruction = Content(
                        role = "system",
                        parts = listOf(Part(text = systemPromptText))
                    )
                )

                val response = GeminiApiClient.service.generateContent(
                    model = "gemini-3.5-flash",
                    key = BuildConfig.GEMINI_API_KEY,
                    request = request
                )

                val replyText = response.candidates?.firstOrNull()?.content?.parts?.firstOrNull()?.text 
                    ?: "Sorry, I couldn't generate a response."

                // Save model response to DB
                repository.insert(MessageEntity(text = replyText, isFromUser = false))
                
                // Remove loading message from UI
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
