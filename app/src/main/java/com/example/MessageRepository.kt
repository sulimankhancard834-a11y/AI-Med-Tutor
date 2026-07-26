package com.example

import kotlinx.coroutines.flow.Flow

class MessageRepository(private val messageDao: MessageDao) {
    fun getSessions(mode: String): Flow<List<ChatSessionEntity>> = messageDao.getSessions(mode)
    
    suspend fun insertSession(session: ChatSessionEntity): Long = messageDao.insertSession(session)
    
    suspend fun deleteSession(sessionId: Long) = messageDao.deleteSession(sessionId)
    
    fun getMessages(sessionId: Long): Flow<List<MessageEntity>> = messageDao.getMessages(sessionId)

    suspend fun insertMessage(message: MessageEntity) = messageDao.insertMessage(message)

    suspend fun deleteMessages(sessionId: Long) = messageDao.deleteMessages(sessionId)
}
