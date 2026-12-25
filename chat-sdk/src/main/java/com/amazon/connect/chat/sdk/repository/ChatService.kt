// Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
// SPDX-License-Identifier: Apache-2.0

package com.amazon.connect.chat.sdk.repository

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.annotation.VisibleForTesting
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import com.amazon.connect.chat.sdk.model.ChatDetails
import com.amazon.connect.chat.sdk.model.ChatEvent
import com.amazon.connect.chat.sdk.model.ChatEventPayload
import com.amazon.connect.chat.sdk.model.ContentType
import com.amazon.connect.chat.sdk.model.Event
import com.amazon.connect.chat.sdk.model.GlobalConfig
import com.amazon.connect.chat.sdk.model.Message
import com.amazon.connect.chat.sdk.model.MessageMetadata
import com.amazon.connect.chat.sdk.model.MessageReceiptType
import com.amazon.connect.chat.sdk.model.MessageStatus
import com.amazon.connect.chat.sdk.model.MetricName
import com.amazon.connect.chat.sdk.model.ScanDirection
import com.amazon.connect.chat.sdk.model.SortKey
import com.amazon.connect.chat.sdk.model.TranscriptData
import com.amazon.connect.chat.sdk.model.TranscriptItem
import com.amazon.connect.chat.sdk.model.TranscriptResponse
import com.amazon.connect.chat.sdk.model.View
import com.amazon.connect.chat.sdk.network.AWSClient
import com.amazon.connect.chat.sdk.network.WebSocketManager
import com.amazon.connect.chat.sdk.provider.ConnectionDetailsProvider
import com.amazon.connect.chat.sdk.utils.CommonUtils.Companion.getMimeType
import com.amazon.connect.chat.sdk.utils.CommonUtils.Companion.getOriginalFileName
import com.amazon.connect.chat.sdk.utils.Constants
import com.amazon.connect.chat.sdk.utils.TranscriptItemUtils
import com.amazon.connect.chat.sdk.utils.logger.SDKLogger
import aws.sdk.kotlin.services.connectparticipant.model.GetTranscriptRequest
import aws.sdk.kotlin.services.connectparticipant.model.Item
import aws.sdk.kotlin.services.connectparticipant.model.StartPosition
import aws.smithy.kotlin.runtime.ServiceException
import aws.smithy.kotlin.runtime.http.response.HttpResponse
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.launch
import java.net.URL
import java.util.Timer
import java.util.concurrent.ConcurrentHashMap
import java.util.UUID
import javax.inject.Inject
import kotlin.concurrent.schedule

interface ChatService {

    fun configure(config: GlobalConfig)

    fun getConnectionDetailsProvider(): ConnectionDetailsProvider

    /**
     * Creates a chat session with the specified chat details.
     * @param chatDetails The details of the chat.
     * @return A Result indicating whether the session creation was successful.
     */
    suspend fun createChatSession(chatDetails: ChatDetails): Result<Boolean>

    /**
     * Disconnects the current chat session.
     * @return A Result indicating whether the disconnection was successful.
     */
    suspend fun disconnectChatSession(): Result<Boolean>

    /**
     * Disconnects the websocket and suspends reconnection attempts.
     * @return A Result indicating whether the suspension was successful.
     */
    suspend fun suspendWebSocketConnection(): Result<Boolean>

    /**
     * Resumes a suspended websocket and attempts to reconnect.
     * @return A Result indicating whether the resume was successful.
     */
    suspend fun resumeWebSocketConnection(): Result<Boolean>

    /**
     * Resets the current state which will disconnect the webSocket and remove all session related data without disconnecting the participant from the chat contact.
     * @return A Result indicating whether the reset was successful.
     */
    suspend fun reset(): Result<Boolean>

    /**
     * Sends a message.
     * @param contentType The content type of the message.
     * @param message The message content.
     * @return A Result indicating whether the message sending was successful.
     */
    suspend fun sendMessage(contentType: ContentType, message: String): Result<Boolean>

    /**
     * Retry a text message or attachment that failed to be sent.
     * @param messageId The Id of the message that failed to be sent.
     * @return A Result indicating whether the message sending was successful.
     */
    suspend fun resendFailedMessage(messageId: String): Result<Boolean>

    /**
     * Sends an event.
     * @param contentType The content type of the message.
     * @param event The event content.
     * @return A Result indicating whether the event sending was successful.
     */
    suspend fun sendEvent(contentType: ContentType, event: String): Result<Boolean>

    /**
     * Sends an attachment.
     * @return A Result indicating whether sending the attachment was successful.
     */
    suspend fun sendAttachment(fileUri: Uri): Result<Boolean>

    /**
     * Downloads an attachment.
     * @param attachmentId The ID of the attachment.
     * @param fileName The name of the file.
     * @return A Result containing the URI of the downloaded attachment.
     */
    suspend fun downloadAttachment(attachmentId: String, fileName: String): Result<URL>


    /**
     * Returns the S3 download URL for an attachment.
     * @param attachmentId The ID of the attachment.
     * @return A Result containing the download URL for the attachment.
     */
    suspend fun getAttachmentDownloadUrl(attachmentId: String): Result<URL>

    /**
     * Gets the transcript.
     * @param scanDirection The direction of the scan.
     * @param sortKey The sort key.
     * @param maxResults The maximum number of results.
     * @param nextToken The next token.
     * @param startPosition The start position.
     * @return A Result containing the transcript response.
     */
    suspend fun getTranscript(
        scanDirection: ScanDirection?,
        sortKey: SortKey?,
        maxResults: Int?,
        nextToken: String?,
        startPosition: StartPosition?
    ): Result<TranscriptResponse>

    /**
     * Sends a message receipt.
     * @param messageReceiptType The type of the message receipt.
     * @param messageId The ID of the message.
     * @return A Result indicating whether the message receipt sending was successful.
     */
    suspend fun sendMessageReceipt(messageReceiptType: MessageReceiptType, messageId: String) : Result<Unit>

    /**
     * Retrieves the view for the specified view token.
     * @param viewToken The view token from an interactive message.
     * @return A Result containing the View if successful.
     */
    suspend fun describeView(viewToken: String): Result<View>

    val eventPublisher: SharedFlow<ChatEventPayload>
    val transcriptPublisher: SharedFlow<TranscriptItem>
    val transcriptListPublisher: SharedFlow<TranscriptData>
    val chatSessionStatePublisher: SharedFlow<Boolean>
}

/** Upper bound on pages fetched in one reconnect catch-up (100 items each). */
private const val MAX_CATCH_UP_PAGES = 50

class ChatServiceImpl @Inject constructor(
    private val context: Context,
    private val defaultAwsClient: AWSClient,
    private val connectionDetailsProvider: ConnectionDetailsProvider,
    private val webSocketManager: WebSocketManager,
    private val metricsManager: MetricsManager,
    private val attachmentsManager: AttachmentsManager,
    private val messageReceiptsManager: MessageReceiptsManager
) : ChatService, DefaultLifecycleObserver {

    private var globalConfig: GlobalConfig? = null

    /**
     * Returns the appropriate AWSClient - custom client if configured, otherwise default.
     */
    private fun getClient(): AWSClient {
        return globalConfig?.customAWSClient ?: defaultAwsClient
    }

    private val coroutineScope = CoroutineScope(Dispatchers.Main)

    private val _eventPublisher = MutableSharedFlow<ChatEventPayload>()
    override val eventPublisher: SharedFlow<ChatEventPayload> get() = _eventPublisher
    private var eventCollectionJob: Job? = null

    private val _transcriptPublisher = MutableSharedFlow<TranscriptItem>()
    override val transcriptPublisher: SharedFlow<TranscriptItem> get() = _transcriptPublisher
    private var transcriptCollectionJob: Job? = null

    private val _transcriptListPublisher = MutableSharedFlow<TranscriptData>()
    override val transcriptListPublisher: SharedFlow<TranscriptData> get() = _transcriptListPublisher

    private val _chatSessionStatePublisher = MutableSharedFlow<Boolean>()
    override val chatSessionStatePublisher: SharedFlow<Boolean> get() = _chatSessionStatePublisher
    private var chatSessionStateCollectionJob: Job? = null

    /**
     * Guards [transcriptDict] and [internalTranscript]. Both are read and mutated from several
     * threads: the main-dispatcher coroutines in this class, the [typingIndicatorTimer] thread, and
     * the IO dispatcher that ChatSession's suspend functions run on. Without this lock, a structural
     * modification on one thread (for example removeIf on the typing indicator timer) can invalidate
     * an in-flight iteration on another, throwing ConcurrentModificationException.
     */
    private val transcriptLock = Any()

    @VisibleForTesting
    private var transcriptDict = mutableMapOf<String, TranscriptItem>()

    /**
     * IDs of Authenticate Customer events already published as [ChatEvent.Authentication], so neither a
     * reconnect catch-up nor a live frame that overlaps it fires the same event twice.
     */
    private val deliveredAuthenticationEventIds: MutableSet<String> = ConcurrentHashMap.newKeySet()

    /**
     * Transcript item IDs known when the WebSocket last broke. Authentication events that are not in
     * this set when the connection comes back arrived while it was down, even if the app's own
     * getTranscript call stored them in the meantime. Null while connected.
     */
    @Volatile
    private var transcriptIdsAtDisconnect: Set<String>? = null
    @VisibleForTesting
    internal var internalTranscript = mutableListOf<TranscriptItem>()
    @VisibleForTesting
    internal var previousTranscriptNextToken: String? = null

    /** Snapshot of the transcript taken under [transcriptLock], safe to hand to subscribers. */
    private fun transcriptSnapshot(): List<TranscriptItem> =
        synchronized(transcriptLock) { internalTranscript.toList() }

    /**
     * Snapshot of the transcript and its pagination token together, under [transcriptLock]. Reading
     * the token separately can pair an older list with a newer token, which makes the caller's
     * "load more" skip a page of history.
     */
    private fun transcriptDataSnapshot(): TranscriptData =
        synchronized(transcriptLock) {
            TranscriptData(internalTranscript.toList(), previousTranscriptNextToken)
        }

    private var typingIndicatorTimer: Timer? = null
    private var throttleTypingEventTimer: Timer? = null
    private var throttleTypingEvent: Boolean = false

    // Dictionary to map attachment IDs to temporary message IDs
    private val attachmentIdToTempMessageId = mutableMapOf<String, String>()

    // Dictionary to map temporary attachment message IDs to file urls
    private val tempMessageIdToFileUrl = mutableMapOf<String, Uri>()

    override fun configure(config: GlobalConfig) {
        globalConfig = config
        // Configure both default and custom client (if provided)
        defaultAwsClient.configure(config)
        config.customAWSClient?.configure(config)
        metricsManager.configure(config)
        attachmentsManager.configure(config)
    }

    override fun getConnectionDetailsProvider(): ConnectionDetailsProvider {
        return connectionDetailsProvider
    }

    init {
        registerNotificationListeners()
    }

    override suspend fun createChatSession(chatDetails: ChatDetails): Result<Boolean> {
        setupEventSubscriptions()
        return runCatching {
            connectionDetailsProvider.updateChatDetails(chatDetails)
            val connectionDetails =
                getClient().createParticipantConnection(chatDetails.participantToken).getOrThrow()
            metricsManager.addCountMetric(MetricName.CreateParticipantConnection)
            connectionDetailsProvider.updateConnectionDetails(connectionDetails)
            
            // Apply WebSocket URL transformation if custom provider is configured
            val websocketUrl = globalConfig?.customWebSocketURLProvider?.invoke(connectionDetails.websocketUrl)
                ?: connectionDetails.websocketUrl
            
            setupWebSocket(websocketUrl)
            SDKLogger.logger.logDebug { "Participant Connected" }
            true
        }.onFailure { exception ->
            SDKLogger.logger.logError { "Failed to create chat session: ${exception.message}" }
        }
    }

    private suspend fun setupWebSocket(url: String, isReconnectFlow: Boolean = false) {
        webSocketManager.connect(
            url,
            isReconnectFlow
        )
    }

    private fun setupEventSubscriptions() {
        clearSubscriptionsAndPublishers()

        eventCollectionJob = coroutineScope.launch {
            webSocketManager.eventPublisher.collect { eventWithData ->
                when (eventWithData.chatEvent) {
                    ChatEvent.ConnectionEstablished -> {
                        connectionDetailsProvider.setChatSessionState(true)
                        SDKLogger.logger.logDebug { "Connection Established" }
                        getTranscript(startPosition = null,
                            scanDirection = ScanDirection.BACKWARD,
                            sortKey = SortKey.ASCENDING,
                            maxResults = 30,
                            nextToken = null)
                    }

                    ChatEvent.ConnectionReEstablished -> {
                        SDKLogger.logger.logDebug { "Connection Re-Established" }
                        connectionDetailsProvider.setChatSessionState(true)
                        removeTypingIndicators()  // Make sure to remove typing indicators if still present
                        fetchReconnectedTranscript()
                    }

                    ChatEvent.ChatEnded -> {
                        SDKLogger.logger.logDebug { "Chat Ended" }
                        connectionDetailsProvider.setChatSessionState(false)
                    }

                    ChatEvent.ConnectionBroken -> {
                        SDKLogger.logger.logDebug { "Connection Broken" }
                        // Keep the first snapshot if the connection breaks again before it recovers.
                        if (transcriptIdsAtDisconnect == null) {
                            transcriptIdsAtDisconnect = transcriptSnapshot().map { it.id }.toSet()
                        }
                    }
                    ChatEvent.DeepHeartBeatFailure -> {
                        SDKLogger.logger.logDebug { "Deep Heartbeat Failure" }
                    }
                    ChatEvent.Authentication -> {
                        eventWithData.eventObject?.let { publishAuthenticationEventOnce(it) }
                        return@collect
                    }
                    else -> {
                        // Other ChatEvents (Typing, MessageDelivered, MessageRead, ParticipantActive, etc.) 
                        // are handled by the ChatSession layer, no specific action needed here
                        SDKLogger.logger.logDebug { "Received event: ${eventWithData.chatEvent}" }
                    }
                }
                _eventPublisher.emit(eventWithData)
            }
        }

        transcriptCollectionJob = coroutineScope.launch {
            webSocketManager.transcriptPublisher.collect { (transcriptItem, shouldTriggerTranscriptListUpdate) ->
                updateTranscriptDict(transcriptItem, shouldTriggerTranscriptListUpdate)
            }
        }

        chatSessionStateCollectionJob = coroutineScope.launch {
            connectionDetailsProvider.chatSessionState.collect { isActive ->
                _chatSessionStatePublisher.emit(isActive)
            }
        }
    }

    private suspend fun triggerTranscriptListUpdate() {
        _transcriptListPublisher.emit(transcriptDataSnapshot())
    }

    private fun updateTranscriptDict(item: TranscriptItem, shouldTriggerTranscriptListUpdate: Boolean = true) {
        // synchronized is reentrant, so nested calls that take the same lock (removeTypingIndicators,
        // updateTemporaryMessageForAttachments) are safe here. The updated item is read in the same
        // block, so another thread cannot remove it between the update and the lookup.
        val updatedItem = synchronized(transcriptLock) {
            when (item) {
                is MessageMetadata -> {
                    // Associate metadata with message based on its ID
                    val messageItem = transcriptDict[item.id] as? Message
                    messageItem?.let {
                        it.metadata = item
                        transcriptDict[item.id] = it
                    }
                }
                is Message -> {
                    // Remove typing indicators when a new message from the agent is received
                    if (item.participant == Constants.AGENT) {
                        removeTypingIndicators()
                        coroutineScope.launch {
                            sendMessageReceipt(MessageReceiptType.MESSAGE_DELIVERED, item.id)
                        }
                    }

                    val tempMessageId = attachmentIdToTempMessageId[item.attachmentId]
                    if (tempMessageId != null) {
                        val tempMessage = transcriptDict[tempMessageId] as? Message
                        if (tempMessage != null) {
                            updateTemporaryMessageForAttachments(tempMessage, item, transcriptDict)
                        }
                        attachmentIdToTempMessageId.remove(item.attachmentId)
                    }else {
                        transcriptDict[item.id] = item
                    }
                }
                is Event -> {
                    handleEvent(item, transcriptDict)
                }
            }
            transcriptDict[item.id]
        }

        updatedItem?.let {
            handleTranscriptItemUpdate(it, shouldTriggerTranscriptListUpdate)
        }
    }

    private fun removeTypingIndicators() {
        typingIndicatorTimer?.cancel()

        synchronized(transcriptLock) {
            val initialCount = transcriptDict.size

            // Remove typing indicators from both transcriptDict and internalTranscript
            transcriptDict.entries.removeIf {
                it.value is Event && it.value.contentType == ContentType.TYPING.type
            }

            internalTranscript.removeIf {
                it is Event && it.contentType == ContentType.TYPING.type
            }

            // Send the updated transcript list to subscribers if items removed
            if (transcriptDict.size != initialCount) {
                coroutineScope.launch {
                    _transcriptListPublisher.emit(transcriptDataSnapshot())
                }
            }
        }
    }


    private fun resetTypingIndicatorTimer(after: Double = 0.0) {
        typingIndicatorTimer?.cancel()
        typingIndicatorTimer = Timer().apply {
            schedule(after.toLong() * 1000) {
                if (isAppInForeground()) {
                    removeTypingIndicators()
                }
            }
        }
    }

    private fun handleEvent(event: Event, currentDict: MutableMap<String, TranscriptItem>) {
        if (event.contentType == ContentType.TYPING.type) {
            resetTypingIndicatorTimer(12.0)
        }
        currentDict[event.id] = event
    }

    private fun handleTranscriptItemUpdate(item: TranscriptItem, shouldTriggerTranscriptListUpdate: Boolean = true) {
        // Send out the individual transcript item to subscribers
        coroutineScope.launch {
            _transcriptPublisher.emit(item)

            synchronized(transcriptLock) {
                // Update the internal transcript list with the new or updated item
                val existingIndex = internalTranscript.indexOfFirst { it.id == item.id }
                if (existingIndex != -1) {
                    val existingItem = internalTranscript[existingIndex]

                    // Reapply the metadata to the new item
                    // Whenever new items comes from getTranscript, it comes with null metadata, but we
                    // already have that item in our internalTranscript, so we will just apply existing
                    // metadata to new item.
                    if (existingItem is Message && item is Message) {
                        item.persistentId = existingItem.persistentId
                        if (existingItem.metadata != null && item.metadata == null) {
                            item.metadata = existingItem.metadata
                        }
                    }

                    // If the item already exists in the internal transcript list, update it
                    internalTranscript[existingIndex] = item
                } else {
                    // If the item is new, determine where to insert it in the list based on its timestamp
                    val isSendingMessage = (item as? Message)?.metadata?.status == MessageStatus.Sending

                    if (isSendingMessage) {
                        // Sending messages always go to the end (most recent) regardless of timestamp
                        internalTranscript.add(item)
                    } else if (internalTranscript.isEmpty()) {
                        // If the list is empty, add it to the beginning
                        internalTranscript.add(0, item)
                    } else if (item.timeStamp.isNotEmpty() && internalTranscript.first().timeStamp.isNotEmpty() &&
                        item.timeStamp < internalTranscript.first().timeStamp) {
                        // If both timestamps are valid and the new item is older, add it to the beginning
                        internalTranscript.add(0, item)
                    } else {
                        // Default: add to the end
                        internalTranscript.add(item)
                    }
                }
            }

            if (shouldTriggerTranscriptListUpdate) {
                triggerTranscriptListUpdate()
            }
        }
    }

    private fun sendSingleUpdateToClient(message: Message) {
        synchronized(transcriptLock) {
            transcriptDict[message.id] = message
        }
        handleTranscriptItemUpdate(message)
    }

    private fun updatePlaceholderMessage(oldId: String, newId: String) {
        synchronized(transcriptLock) {
            val placeholderMessage = transcriptDict[oldId] as? Message
            if (placeholderMessage != null) {
                if (transcriptDict[newId] != null) {
                    transcriptDict.remove(oldId)
                    internalTranscript.removeAll { it.id == oldId }
                    transcriptDict[newId]?.persistentId = oldId
                    // Send out updated transcript
                    coroutineScope.launch {
                        _transcriptListPublisher.emit(transcriptDataSnapshot())
                    }
                } else {
                    // Update the placeholder message's ID to the new ID
                    (placeholderMessage as TranscriptItem).updateId(newId)
                    placeholderMessage.metadata?.status = MessageStatus.Sent
                    placeholderMessage.persistentId = oldId
                    transcriptDict.remove(oldId)
                    transcriptDict[newId] = placeholderMessage
                }
                coroutineScope.launch {
                    _transcriptPublisher.emit(placeholderMessage)
                }
            }
        }
    }

    private fun updateTemporaryMessageForAttachments(tempMessage: Message,
                                                     message: Message,
                                                     currentDict: MutableMap<String, TranscriptItem>){
        tempMessage.updateId(message.id)
        tempMessage.updateTimeStamp(message.timeStamp)
        tempMessage.text = message.text
        tempMessage.contentType = message.contentType
        tempMessage.attachmentId = message.attachmentId
        
        tempMessage.metadata?.status = MessageStatus.Delivered
        (tempMessage.metadata as? MessageMetadata)?.updateTimeStamp(message.timeStamp)
        
        tempMessage.updatePersistentId()
        currentDict.remove(tempMessage.id)
        currentDict[message.id] = tempMessage
        handleTranscriptItemUpdate(tempMessage)
    }


    override suspend fun disconnectChatSession(): Result<Boolean> {
        return runCatching {
            // Check if the chat session is active
            if (!connectionDetailsProvider.isChatSessionActive()) {
                webSocketManager.disconnect("Session inactive")
                clearSubscriptionsAndPublishers()
                SDKLogger.logger.logDebug { "Chat session is inactive. Disconnecting websocket and clearing resources." }
                return Result.success(true) // Successfully handled the inactive session case
            }

            // Proceed with the disconnection logic
            val connectionDetails = connectionDetailsProvider.getConnectionDetails()
                ?: throw Exception("No connection details available")
            getClient().disconnectParticipantConnection(connectionDetails.connectionToken)
                .getOrThrow()
            SDKLogger.logger.logDebug { "Participant Disconnected" }
            webSocketManager.disconnect("Customer ended the chat")
            _eventPublisher.emit(ChatEventPayload(ChatEvent.ChatEnded))
            connectionDetailsProvider.setChatSessionState(false)
            true
        }.onFailure { exception ->
            SDKLogger.logger.logError { "Failed to disconnect participant: ${exception.message}" }
        }
    }

    override suspend fun suspendWebSocketConnection(): Result<Boolean> {
        return runCatching {
            webSocketManager.suspendWebSocketConnection()
            true
        }.onFailure { exception ->
            SDKLogger.logger.logError { "Failed to suspend chat: ${exception.message}" }
        }
    }

    override suspend fun resumeWebSocketConnection(): Result<Boolean> {
        return runCatching {
            webSocketManager.resumeWebSocketConnection()
            true
        }.onFailure { exception ->
            SDKLogger.logger.logError { "Failed to resume chat: ${exception.message}" }
        }
    }

    override suspend fun reset(): Result<Boolean> {
        return runCatching {
            webSocketManager.disconnect("Resetting ChatService")
            clearSubscriptionsAndPublishers()
            connectionDetailsProvider.reset()
            synchronized(transcriptLock) {
                attachmentIdToTempMessageId.clear()
                tempMessageIdToFileUrl.clear()
            }
            true
        }.onFailure { exception ->
            SDKLogger.logger.logError { "Failed to reset state: ${exception.message}" }
        }
    }

    override suspend fun sendMessage(contentType: ContentType, message: String): Result<Boolean> {
        val connectionDetails = connectionDetailsProvider.getConnectionDetails()
            ?: return Result.failure(Exception("No connection details available"))

        val recentlySentMessage = TranscriptItemUtils.createDummyMessage(
            content = message,
            contentType = contentType.type,
            status = MessageStatus.Sending,
            displayName = getRecentDisplayName()
        )

        sendSingleUpdateToClient(recentlySentMessage)

        return runCatching {
            val response = getClient().sendMessage(
                connectionToken = connectionDetails.connectionToken,
                contentType = contentType,
                message = message
            ).getOrThrow()

            metricsManager.addCountMetric(MetricName.SendMessage)

            response.id?.let { id ->
                updatePlaceholderMessage(oldId = recentlySentMessage.id, newId = id)
            }
            true
        }.onFailure { exception ->
            recentlySentMessage.metadata?.status = MessageStatus.Failed
            sendSingleUpdateToClient(recentlySentMessage)
            SDKLogger.logger.logError { "Failed to send message: ${exception.message}" }
        }
    }

    override suspend fun resendFailedMessage(messageId: String): Result<Boolean> {
        // The Failed check and the removal share one block, so two concurrent retries of the same
        // message cannot both pass the check and send it twice.
        val oldMessage = synchronized(transcriptLock) {
            val message = transcriptDict[messageId] as? Message
            if (message == null || MessageStatus.Failed != message.metadata?.status) {
                null
            } else {
                // remove failed message from transcript & transcript dict
                internalTranscript.removeAll { it.id == messageId }
                transcriptDict.remove(messageId)
                message
            }
        }

        // cannot retry if old message didn't exist or fail to be sent
        if (oldMessage == null) {
            return Result.failure(Exception("Unable to find the failed message"))
        }
        // Send out updated transcript with old message removed
        coroutineScope.launch {
            _transcriptListPublisher.emit(transcriptDataSnapshot())
        }

        // as the next step, attempt to resend the message based on its type
        val attachmentUrl = synchronized(transcriptLock) { tempMessageIdToFileUrl[messageId] }
        // if old message is an attachment
        if (attachmentUrl != null) {
            return sendAttachment(attachmentUrl)
        } else {
            (ContentType.fromType(oldMessage.contentType))?.let { contentType ->
                return sendMessage(contentType, oldMessage.text)
            } ?:
            return Result.failure(Exception("Unable to find the failed message"))
        }
    }

    override suspend fun sendEvent(contentType: ContentType, content: String): Result<Boolean> {
        // Check if it's a typing event and throttle if necessary
        if (contentType == ContentType.TYPING && throttleTypingEvent) {
            // Skip sending if throttled
            return Result.success(true)
        }

        // Set up throttling for typing events
        if (contentType == ContentType.TYPING) {
            throttleTypingEvent = true
            throttleTypingEventTimer = Timer().apply {
                schedule(10000) {
                    throttleTypingEvent = false
                }
            }
        }

        return runCatching {
            val connectionDetails = connectionDetailsProvider.getConnectionDetails()
                ?: throw Exception("No connection details available")
            getClient().sendEvent(connectionDetails.connectionToken, contentType, content).getOrThrow()
            true
        }.onFailure { exception ->
            SDKLogger.logger.logError { "Failed to send event: ${exception.message}" }
        }
    }

    private fun registerNotificationListeners() {
        // Observe lifecycle events - ensure this happens on main thread
        if (Looper.myLooper() == Looper.getMainLooper()) {
            // Already on main thread, no need to post
            ProcessLifecycleOwner.get().lifecycle.addObserver(this@ChatServiceImpl)
        } else {
            // Not on main thread, post to main thread
            Handler(Looper.getMainLooper()).post {
                ProcessLifecycleOwner.get().lifecycle.addObserver(this@ChatServiceImpl)
            }
        }

        coroutineScope.launch {
            webSocketManager.requestNewWsUrlFlow.collect {
                handleNewWsUrlRequest()
            }
        }
    }

    override fun onStop(owner: LifecycleOwner) {
        // Called when the app goes to the background
        typingIndicatorTimer?.cancel()
        removeTypingIndicators()
    }

    private fun isAppInForeground(): Boolean {
        return ProcessLifecycleOwner.get().lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
    }


    private fun getRecentDisplayName(): String {
        val recentCustomerMessage = synchronized(transcriptLock) { transcriptDict.values.toList() }
            .filterIsInstance<Message>()
            .filter { it.participant == "CUSTOMER" }
            .maxByOrNull { it.timeStamp }
        return recentCustomerMessage?.displayName ?: ""
    }

    private suspend fun handleNewWsUrlRequest() {
        webSocketManager.isReconnecting.value = true

        val chatDetails = connectionDetailsProvider.getChatDetails()
        chatDetails?.let {
            val result = getClient().createParticipantConnection(it.participantToken)
            if (result.isSuccess) {
                val connectionDetails = result.getOrNull()
                connectionDetailsProvider.updateConnectionDetails(connectionDetails!!)
                
                // Apply WebSocket URL transformation if custom provider is configured
                val websocketUrl = globalConfig?.customWebSocketURLProvider?.invoke(connectionDetails.websocketUrl)
                    ?: connectionDetails.websocketUrl
                
                setupWebSocket(websocketUrl, true)
            } else {
                val error = result.exceptionOrNull()
                if (isAccessDeniedError(error)) {
                    // Handle chat ended scenario
                    val endedEvent = TranscriptItemUtils.createDummyEndedEvent()
                    updateTranscriptDict(endedEvent)
                    _eventPublisher.emit(ChatEventPayload(ChatEvent.ChatEnded))
                    connectionDetailsProvider.setChatSessionState(false)
                }
                SDKLogger.logger.logError { "CreateParticipantConnection failed: $error" }
            }
            webSocketManager.isReconnecting.value = false
        } ?: run {
            // No chat details available, mark reconnection as failed
            webSocketManager.isReconnecting.value = false
            SDKLogger.logger.logError { "Failed to retrieve chat details." }
        }
    }

    private fun isAccessDeniedError(error: Throwable?): Boolean {
        if (error?.message?.contains("403") == true) {
            return true
        }
        val httpResponse = (error as? ServiceException)?.sdkErrorMetadata?.protocolResponse as? HttpResponse
        return httpResponse?.status?.value == 403
    }

    override suspend fun sendAttachment(fileUri: Uri): Result<Boolean> {
        var recentlySentAttachmentMessage: Message? = null

        return runCatching {
            val connectionDetails = connectionDetailsProvider.getConnectionDetails()
                ?: throw Exception("No connection details available")

            // Create the dummy message and send it to the client UI
            recentlySentAttachmentMessage = TranscriptItemUtils.createDummyMessage(
                content = fileUri.getOriginalFileName(context) ?: "Attachment",
                contentType = getMimeType(fileUri.toString()),
                status = MessageStatus.Sending,
                attachmentId = UUID.randomUUID().toString(),  // Temporary attachmentId
                displayName = getRecentDisplayName()
            )

            recentlySentAttachmentMessage?.let { message ->
                synchronized(transcriptLock) {
                    tempMessageIdToFileUrl[message.id] = fileUri
                }
                sendSingleUpdateToClient(message)
                // Get the attachmentId by starting the upload
                val attachmentIdResult = attachmentsManager.sendAttachment(connectionDetails.connectionToken, fileUri)

                // Get the attachmentId immediately
                val attachmentId = attachmentIdResult.getOrThrow()

                synchronized(transcriptLock) {
                    attachmentIdToTempMessageId[attachmentId] = message.id
                }
            }

            true
        }.onFailure { exception ->
            // Update the recentlySentAttachmentMessage with a failure status if the message was created
            SDKLogger.logger.logError { "Failed to send attachment: ${exception.message}" }
            recentlySentAttachmentMessage?.let {
                it.metadata?.status =
                    MessageStatus.customFailed(exception.message ?: "Failed to send attachment")
                sendSingleUpdateToClient(it)
                SDKLogger.logger.logError { "Message status updated to Failed: $it" }
            }
        }
    }


    override suspend fun downloadAttachment(attachmentId: String, fileName: String): Result<URL> {
        return runCatching {
            val connectionDetails = connectionDetailsProvider.getConnectionDetails()
                ?: throw Exception("No connection details available")
            attachmentsManager.downloadAttachment(connectionDetails.connectionToken, attachmentId, fileName)
        }.fold(
            onSuccess = { it },
            onFailure = { exception ->
                SDKLogger.logger.logError { "Failed to download attachment for attachmentId $attachmentId. Error: ${exception.message}" }
                Result.failure(exception)
            }
        )
    }

    override suspend fun getAttachmentDownloadUrl(attachmentId: String): Result<URL> {
        val connectionDetails = connectionDetailsProvider.getConnectionDetails()
            ?: return Result.failure(Exception("No connection details available"))
        
        return attachmentsManager.getAttachmentDownloadUrl(attachmentId, connectionDetails.connectionToken)
            .onFailure { exception ->
                SDKLogger.logger.logError { "Failed to retrieve attachment download URL for attachment $attachmentId. Error: ${exception.message}" }
            }
    }

    private suspend fun fetchReconnectedTranscript() {
        // Items known before the connection broke; items after that are new to the app.
        val knownItemIds = transcriptIdsAtDisconnect ?: transcriptSnapshot().map { it.id }.toSet()

        val lastItem = synchronized(transcriptLock) {
            internalTranscript.lastOrNull { (it as? Message)?.metadata?.status != MessageStatus.Failed }
        }

        // Fetch the transcript starting from the last item, following nextToken across pages
        val caughtUpItems = if (lastItem != null) {
            fetchTranscriptWith(StartPosition { id = lastItem.id })
        } else {
            emptyList()
        }

        publishMissedAuthenticationEvents(transcriptSnapshot() + caughtUpItems, knownItemIds)
        transcriptIdsAtDisconnect = null
    }

    /**
     * Authenticate Customer events that arrived while the WebSocket was down (for example, while the
     * app was in the background during a browser sign-in) only come back through the transcript: the
     * catch-up after reconnecting, or a getTranscript call the app made in the meantime. Publish the
     * ones the app has not seen, in transcript order.
     *
     * An `initiated` event followed by a later authentication event is skipped: that sign-in already
     * has a result, and delivering `initiated` would make the app start it again.
     */
    private suspend fun publishMissedAuthenticationEvents(items: List<TranscriptItem>, knownItemIds: Set<String>) {
        val missed = items.filterIsInstance<Event>()
            .filter { ContentType.isAuthenticationEvent(it.contentType) && it.id !in knownItemIds }
            .distinctBy { it.id }
            .sortedBy { it.timeStamp }
        missed.forEachIndexed { index, event ->
            val superseded = event.contentType == ContentType.AUTHENTICATION_INITIATED.type && index < missed.lastIndex
            if (superseded) {
                SDKLogger.logger.logDebug { "Skipping authentication event ${event.id}: a later authentication event follows it" }
                deliveredAuthenticationEventIds.add(event.id)
            } else {
                publishAuthenticationEventOnce(event)
            }
        }
    }

    private suspend fun publishAuthenticationEventOnce(event: Event) {
        if (event.id.isNotEmpty() && !deliveredAuthenticationEventIds.add(event.id)) {
            SDKLogger.logger.logDebug { "Skipping already delivered authentication event ${event.id}" }
            return
        }
        _eventPublisher.emit(ChatEventPayload(ChatEvent.Authentication, event))
    }

    /**
     * Fetches every page after [startPosition] by following the returned nextToken, and returns the
     * items in order. Paging stops at a page with no nextToken or no items, after a failed request,
     * or after [MAX_CATCH_UP_PAGES] pages.
     */
    private suspend fun fetchTranscriptWith(startPosition: StartPosition): List<TranscriptItem> {
        val items = mutableListOf<TranscriptItem>()
        var nextToken: String? = null
        var pages = 0
        do {
            val page = getTranscript(startPosition = startPosition,
                scanDirection = ScanDirection.FORWARD,
                sortKey = SortKey.ASCENDING,
                maxResults = 100,
                nextToken = nextToken).onFailure { error ->
                SDKLogger.logger.logError { "Error fetching transcript with startPosition $startPosition: ${error.localizedMessage}" }
            }.getOrNull() ?: break
            pages++
            items += page.transcript
            nextToken = page.nextToken?.takeIf { it.isNotEmpty() && page.transcript.isNotEmpty() }
            if (nextToken != null && pages >= MAX_CATCH_UP_PAGES) {
                SDKLogger.logger.logWarn { "Stopping transcript catch-up after $pages pages" }
                break
            }
        } while (nextToken != null)
        return items
    }

    override suspend fun getTranscript(
        scanDirection: ScanDirection?,
        sortKey: SortKey?,
        maxResults: Int?,
        nextToken: String?,
        startPosition: StartPosition?
    ): Result<TranscriptResponse> {

        val connectionDetails = connectionDetailsProvider.getConnectionDetails()
            ?: throw Exception("No connection details available")

        val requestScanDirection = scanDirection ?: ScanDirection.BACKWARD
        val requestSortKey = sortKey ?: SortKey.ASCENDING
        val request = GetTranscriptRequest {
            connectionToken = connectionDetails.connectionToken
            this.scanDirection = requestScanDirection.toSdkType()
            this.sortOrder = requestSortKey.toSdkType()
            this.maxResults = maxResults ?: 30
            this.startPosition = startPosition
            if (!nextToken.isNullOrEmpty()) {
                this.nextToken = nextToken
            }
        }

        return runCatching {
            val response = getClient().getTranscript(request).getOrThrow()
            val transcriptItems = response.transcript.orEmpty()

            val isStartPositionDefined = startPosition != null && (
                    startPosition.id != null ||
                            startPosition.absoluteTime != null ||
                            startPosition.mostRecent != 0
                    )

            if ((requestScanDirection == ScanDirection.BACKWARD) && !(isStartPositionDefined && transcriptItems.isEmpty())) {
                // The empty check, the oldest-item read and the token write share one block, so
                // another thread emptying the transcript in between cannot make first() throw. The
                // emit runs after the block because it suspends.
                val shouldEmitTranscriptList = synchronized(transcriptLock) {
                    val oldestInternalTranscriptItem = internalTranscript.firstOrNull()
                    if (oldestInternalTranscriptItem == null || transcriptItems.isEmpty()) {
                        previousTranscriptNextToken = response.nextToken
                        true
                    } else {
                        val oldestTranscriptItem: Item = if (requestSortKey == SortKey.ASCENDING) {
                            transcriptItems.first()
                        } else {
                            transcriptItems.last()
                        }
                        val oldestInternalTranscriptItemTimeStamp = oldestInternalTranscriptItem.timeStamp
                        val oldestTranscriptItemTimeStamp = oldestTranscriptItem.absoluteTime.orEmpty()
                        if (oldestTranscriptItemTimeStamp.isNotEmpty() && oldestInternalTranscriptItemTimeStamp.isNotEmpty() &&
                            oldestTranscriptItemTimeStamp <= oldestInternalTranscriptItemTimeStamp) {
                            previousTranscriptNextToken = response.nextToken
                        }
                        false
                    }
                }
                if (shouldEmitTranscriptList) {
                    _transcriptListPublisher.emit(transcriptDataSnapshot())
                }
            }
            // Process transcript items sequentially without triggering individual updates
            val formattedItems = mutableListOf<TranscriptItem?>()
            transcriptItems.forEachIndexed { index, transcriptItem ->
                val serializedItem = TranscriptItemUtils.serializeTranscriptItem(transcriptItem)
                serializedItem?.let { item ->
                    try {
                        val parsedItem = webSocketManager.parseTranscriptItemFromJson(item)
                        parsedItem?.also { parsed ->
                            updateTranscriptDict(parsed, shouldTriggerTranscriptListUpdate = (index == transcriptItems.size - 1))
                            formattedItems.add(parsed)
                        }
                    } catch (e: Exception) {
                        SDKLogger.logger.logError { "Exception at index $index: $e" }
                        throw e
                    }
                }
            }

            // Trigger single transcript list update after all items are processed
            triggerTranscriptListUpdate()

            SDKLogger.logger.logDebug { "Transcript fetched successfully" }
            SDKLogger.logger.logDebug { "Transcript Items: $formattedItems" }

            // Create and return the TranscriptResponse
            TranscriptResponse(
                initialContactId = response.initialContactId.orEmpty(),
                nextToken = response.nextToken.orEmpty(),
                transcript = formattedItems.filterNotNull()
            )
        }.onFailure { exception ->
            SDKLogger.logger.logError { "Failed to get transcript: ${exception.message}" }
        }
    }

    override suspend fun describeView(viewToken: String): Result<View> {
        val connectionDetails = connectionDetailsProvider.getConnectionDetails()
            ?: return Result.failure(Exception("No connection details available"))

        return runCatching {
            getClient().describeView(
                connectionToken = connectionDetails.connectionToken,
                viewToken = viewToken
            ).getOrThrow()
        }.onFailure { exception ->
            SDKLogger.logger.logError { "Failed to describe view: ${exception.message}" }
        }
    }

    override suspend fun sendMessageReceipt(
        messageReceiptType: MessageReceiptType,
        messageId: String,
    ): Result<Unit> {
        return try {
            val receiptResult = messageReceiptsManager.throttleAndSendMessageReceipt(messageReceiptType, messageId)
            receiptResult.fold(
                onSuccess = { pendingMessageReceipts ->
                    sendPendingMessageReceipts(pendingMessageReceipts)
                },
                onFailure = { error ->
                    Result.failure(error)
                }
            )
        } catch (e: Exception) {
            SDKLogger.logger.logError { "Error in sendMessageReceipt: ${e.message}" }
            Result.failure(e)
        }
    }

    private suspend fun sendPendingMessageReceipts(
        pendingMessageReceipts: PendingMessageReceipts,
    ): Result<Unit> = coroutineScope {
        var lastError: Throwable? = null
        val readId = pendingMessageReceipts.readReceiptMessageId
        val deliveredId = pendingMessageReceipts.deliveredReceiptMessageId
        messageReceiptsManager.clearPendingMessageReceipts()
        val readJob = readId?.let { messageId ->
            async {
                val content = "{\"messageId\":\"$messageId\"}"
                val result = sendEvent(contentType = MessageReceiptType.MESSAGE_READ.toContentType(), content = content)
                if (!result.isSuccess) {
                    val error = result.exceptionOrNull()
                    SDKLogger.logger.logError { "Failed to send message read receipt: ${error?.message}, messageId: $messageId" }
                    lastError = error ?: Exception("Unknown error sending read receipt")
                }
            }
        }
        val deliveredJob = deliveredId?.let { messageId ->
            async {
                val content = "{\"messageId\":\"$messageId\"}"
                val result = sendEvent(contentType = MessageReceiptType.MESSAGE_DELIVERED.toContentType(), content = content)
                if (!result.isSuccess) {
                    val error = result.exceptionOrNull()
                    SDKLogger.logger.logError { "Failed to send message delivered receipt: ${error?.message}, messageId: $messageId" }
                    lastError = error ?: Exception("Unknown error sending delivered receipt")
                }
            }
        }
        // Await all async tasks
        readJob?.await()
        deliveredJob?.await()
        // Return success or the last encountered error
        return@coroutineScope if (lastError != null) {
            Result.failure(lastError!!)
        } else {
            Result.success(Unit)
        }
    }

    private fun clearSubscriptionsAndPublishers() {
        transcriptCollectionJob?.cancel()
        eventCollectionJob?.cancel()
        chatSessionStateCollectionJob?.cancel()

        transcriptCollectionJob = null
        eventCollectionJob = null
        chatSessionStateCollectionJob = null

        synchronized(transcriptLock) {
            transcriptDict = mutableMapOf()
            internalTranscript = mutableListOf()
        }
        deliveredAuthenticationEventIds.clear()
        transcriptIdsAtDisconnect = null

        typingIndicatorTimer?.cancel()
        throttleTypingEventTimer?.cancel()
    }

}