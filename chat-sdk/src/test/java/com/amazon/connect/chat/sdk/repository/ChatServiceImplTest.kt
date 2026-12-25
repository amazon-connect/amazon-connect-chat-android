package com.amazon.connect.chat.sdk.repository

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import com.amazon.connect.chat.sdk.model.ChatDetails
import com.amazon.connect.chat.sdk.model.ChatEvent
import com.amazon.connect.chat.sdk.model.ChatEventPayload
import com.amazon.connect.chat.sdk.model.ConnectionDetails
import com.amazon.connect.chat.sdk.model.ContentType
import com.amazon.connect.chat.sdk.model.GlobalConfig
import com.amazon.connect.chat.sdk.model.Message
import com.amazon.connect.chat.sdk.model.MessageReceiptType
import com.amazon.connect.chat.sdk.model.TranscriptItem
import com.amazon.connect.chat.sdk.model.TranscriptResponse
import com.amazon.connect.chat.sdk.network.AWSClient
import com.amazon.connect.chat.sdk.network.WebSocketManager
import com.amazon.connect.chat.sdk.model.Event
import com.amazon.connect.chat.sdk.provider.ConnectionDetailsProvider
import com.amazon.connect.chat.sdk.utils.Constants
import com.amazon.connect.chat.sdk.model.Region
import aws.sdk.kotlin.services.connectparticipant.model.AccessDeniedException
import aws.sdk.kotlin.services.connectparticipant.model.CreateParticipantConnectionRequest
import aws.sdk.kotlin.services.connectparticipant.withConfig
import aws.smithy.kotlin.runtime.net.url.Url
import com.amazon.connect.chat.sdk.network.DefaultAWSClient
import kotlinx.coroutines.test.TestScope
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import com.amazon.connect.chat.sdk.model.ScanDirection
import com.amazon.connect.chat.sdk.model.SortKey
import aws.sdk.kotlin.services.connectparticipant.model.ChatItemType
import aws.sdk.kotlin.services.connectparticipant.model.DisconnectParticipantResponse
import aws.sdk.kotlin.services.connectparticipant.model.GetTranscriptResponse
import aws.sdk.kotlin.services.connectparticipant.model.Item
import aws.sdk.kotlin.services.connectparticipant.model.ParticipantRole
import aws.sdk.kotlin.services.connectparticipant.model.SendEventResponse
import aws.sdk.kotlin.services.connectparticipant.model.SendMessageResponse
import aws.sdk.kotlin.services.connectparticipant.model.StartPosition
import junit.framework.TestCase.assertEquals
import junit.framework.TestCase.assertTrue
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mock
import org.mockito.Mockito.anyString
import org.mockito.Mockito.mock
import org.mockito.Mockito.never
import org.mockito.Mockito.verify
import org.mockito.Mockito.times;
import org.mockito.Mockito.`when`
import org.mockito.MockitoAnnotations
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.mock
import org.robolectric.RobolectricTestRunner
import io.mockk.every
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import junit.framework.TestCase.fail
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.mockito.kotlin.whenever
import java.util.UUID
import java.net.URL
import java.util.Timer
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CyclicBarrier
import aws.sdk.kotlin.services.connectparticipant.model.GetTranscriptRequest
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking

@ExperimentalCoroutinesApi
@RunWith(RobolectricTestRunner::class)
class ChatServiceImplTest {

    @Mock
    private lateinit var awsClient: AWSClient

    @Mock
    private lateinit var context: Context

    @Mock
    private lateinit var connectionDetailsProvider: ConnectionDetailsProvider

    @Mock
    private lateinit var webSocketManager: WebSocketManager

    @Mock
    private lateinit var metricsManager: MetricsManager

    @Mock
    private lateinit var attachmentsManager: AttachmentsManager

    @Mock
    private lateinit var messageReceiptsManager: MessageReceiptsManager

    private lateinit var chatService: ChatServiceImpl
    private lateinit var eventSharedFlow: MutableSharedFlow<ChatEventPayload>
    private lateinit var transcriptSharedFlow: MutableSharedFlow<Pair<TranscriptItem, Boolean>>
    private lateinit var chatSessionStateFlow: MutableStateFlow<Boolean>
    private lateinit var newWsUrlFlow: MutableSharedFlow<Unit>

    private val mockUri: Uri = Uri.parse("https://example.com/dummy.pdf")
    private val testDispatcher = StandardTestDispatcher()

    @Before
    fun setUp() {
        MockitoAnnotations.openMocks(this)
        Dispatchers.setMain(testDispatcher)

        eventSharedFlow = MutableSharedFlow()
        transcriptSharedFlow = MutableSharedFlow()
        chatSessionStateFlow = MutableStateFlow(false)
        newWsUrlFlow = MutableSharedFlow()

        whenever(webSocketManager.eventPublisher).thenReturn(eventSharedFlow)
        whenever(webSocketManager.transcriptPublisher).thenReturn(transcriptSharedFlow)
        whenever(webSocketManager.requestNewWsUrlFlow).thenReturn(newWsUrlFlow)
        whenever(connectionDetailsProvider.chatSessionState).thenReturn(chatSessionStateFlow)

        chatService = ChatServiceImpl(
            context,
            awsClient,
            connectionDetailsProvider,
            webSocketManager,
            metricsManager,
            attachmentsManager,
            messageReceiptsManager
        )
    }

    @After
    fun tearDown() {
        // setUp installs a test dispatcher as Dispatchers.Main; without resetting it the dispatcher
        // leaks into other test classes in the same JVM.
        Dispatchers.resetMain()
    }

    @Test
    fun test_configure(){
        val config = GlobalConfig(region = Region.US_WEST_2)
        chatService.configure(config)
        verify(awsClient).configure(config)
    }

    @Test
    fun test_getConnectionDetailsProvider(){
        val result = chatService.getConnectionDetailsProvider()
        assertEquals(result, connectionDetailsProvider)
    }

    @Test
    fun test_createParticipantConnection_success() = runTest {
        val chatDetails = ChatDetails(participantToken = "token")
        val mockConnectionDetails = createMockConnectionDetails("valid_token")

        `when`(awsClient.createParticipantConnection(chatDetails.participantToken)).thenReturn(Result.success(mockConnectionDetails))
        `when`(connectionDetailsProvider.updateChatDetails(chatDetails)).then { /**/ }

        val result = chatService.createChatSession(chatDetails)

        assertTrue(result.isSuccess)
        verify(connectionDetailsProvider).updateChatDetails(chatDetails)
        verify(connectionDetailsProvider).updateConnectionDetails(mockConnectionDetails)
        verify(awsClient).createParticipantConnection(chatDetails.participantToken)
    }

    @Test
    fun test_createParticipantConnection_failure() = runTest {
        val chatDetails = ChatDetails(participantToken = "invalid_token")
        `when`(awsClient.createParticipantConnection(chatDetails.participantToken)).thenReturn(
            Result.failure(Exception("Network error"))
        )
        val result = chatService.createChatSession(chatDetails)
        assertTrue(result.isFailure)
        verify(connectionDetailsProvider).updateChatDetails(chatDetails)
        verify(awsClient).createParticipantConnection(chatDetails.participantToken)
    }

    @Test
    fun test_disconnectParticipantConnection_success() = runTest {
        // Simulate that the chat session is active.
        `when`(connectionDetailsProvider.isChatSessionActive()).thenReturn(true)
        val mockConnectionDetails = createMockConnectionDetails("valid_token")
        `when`(connectionDetailsProvider.getConnectionDetails()).thenReturn(mockConnectionDetails)
        `when`(awsClient.disconnectParticipantConnection(mockConnectionDetails.connectionToken))
            .thenReturn(Result.success(DisconnectParticipantResponse {}))

        // Invoke the disconnection logic.
        val result = chatService.disconnectChatSession()

        // Verify that the overall result is successful.
        assertTrue(result.isSuccess)
        assertEquals(true, result.getOrNull())

        // Verify that the proper calls were made.
        verify(connectionDetailsProvider).isChatSessionActive()
        verify(connectionDetailsProvider).getConnectionDetails()
        verify(awsClient).disconnectParticipantConnection(mockConnectionDetails.connectionToken)
        verify(webSocketManager).disconnect("Customer ended the chat")
        verify(connectionDetailsProvider).setChatSessionState(false)
    }

    @Test
    fun test_disconnectParticipantConnection_failure() = runTest {
        // Simulate that the chat session is active.
        `when`(connectionDetailsProvider.isChatSessionActive()).thenReturn(true)
        val mockConnectionDetails = createMockConnectionDetails("invalid_token")
        `when`(connectionDetailsProvider.getConnectionDetails()).thenReturn(mockConnectionDetails)
        // Simulate an error during AWS disconnect.
        `when`(awsClient.disconnectParticipantConnection(mockConnectionDetails.connectionToken))
            .thenThrow(RuntimeException("Network error"))

        // Invoke the disconnection logic.
        val result = chatService.disconnectChatSession()

        // Verify that the overall result is a failure.
        assertTrue(result.isFailure)

        // Verify that the calls were attempted.
        verify(connectionDetailsProvider).isChatSessionActive()
        verify(connectionDetailsProvider).getConnectionDetails()
        verify(awsClient).disconnectParticipantConnection(mockConnectionDetails.connectionToken)

        // Because AWS disconnect failed, the subsequent steps should not be executed.
        verify(webSocketManager, never()).disconnect("Customer ended the chat")
        verify(connectionDetailsProvider, never()).setChatSessionState(false)
    }

    @Test
    fun test_disconnectParticipantConnection_noConnectionDetails() = runTest {
        // Simulate that the chat session is active.
        `when`(connectionDetailsProvider.isChatSessionActive()).thenReturn(true)
        // No connection details available.
        `when`(connectionDetailsProvider.getConnectionDetails()).thenReturn(null)

        // Invoke the disconnection logic.
        val result = chatService.disconnectChatSession()

        // Verify that the overall result is a failure.
        assertTrue(result.isFailure)

        // Verify that after checking the session state, it tried to get connection details.
        verify(connectionDetailsProvider).isChatSessionActive()
        verify(connectionDetailsProvider).getConnectionDetails()
        // Because there are no connection details, AWS disconnect should never be called.
        verify(awsClient, never()).disconnectParticipantConnection(anyString())
        verify(webSocketManager, never()).disconnect("Customer ended the chat")
    }

    @Test
    fun test_sendMessages_success() = runTest {
        val mockConnectionDetails = createMockConnectionDetails("valid_token")
        val mockMessage = "Hello"
        `when`(connectionDetailsProvider.getConnectionDetails()).thenReturn(mockConnectionDetails)
        val contentType = ContentType.PLAIN_TEXT

        `when`(awsClient.sendMessage(mockConnectionDetails.connectionToken, contentType, mockMessage))
            .thenReturn(Result.success(SendMessageResponse {}))

        val result = chatService.sendMessage(contentType, mockMessage)

        assertTrue(result.isSuccess)
        verify(connectionDetailsProvider).getConnectionDetails()
        verify(awsClient).sendMessage(mockConnectionDetails.connectionToken, contentType, mockMessage)
    }

    @Test
    fun test_sendMessages_failure() = runTest {
        val mockConnectionDetails = createMockConnectionDetails("invalid_token")
        val mockMessage = "Hello"
        `when`(connectionDetailsProvider.getConnectionDetails()).thenReturn(mockConnectionDetails)

        `when`(awsClient.sendMessage(mockConnectionDetails.connectionToken, ContentType.PLAIN_TEXT, mockMessage))
            .thenThrow(RuntimeException("Network error"))

        val result = chatService.sendMessage(ContentType.PLAIN_TEXT, mockMessage)

        assertTrue(result.isFailure)
        verify(connectionDetailsProvider).getConnectionDetails()
    }

    @Test
    fun test_sendMessages_noConnectionDetails() = runTest {
        `when`(connectionDetailsProvider.getConnectionDetails()).thenReturn(null)
        val result = chatService.sendMessage(ContentType.PLAIN_TEXT, "Hello")
        assertTrue(result.isFailure)
        verify(connectionDetailsProvider).getConnectionDetails()
    }

    @Test
    fun test_resendFailedMessage_success() = runTest {
        val mockMessage = "Hello"
        val contentType = ContentType.PLAIN_TEXT
        val mockConnectionDetails = createMockConnectionDetails("valid_token")
        `when`(connectionDetailsProvider.getConnectionDetails()).thenReturn(mockConnectionDetails)

        `when`(awsClient.sendMessage(mockConnectionDetails.connectionToken, contentType, mockMessage))
            .thenThrow(RuntimeException("Network error")).thenReturn(Result.success(SendMessageResponse {}))

        val messageId = "123e4567-e89b-12d3-a456-426614174000"
        mockkStatic(UUID::class)
        every { UUID.randomUUID() } returns UUID.fromString(messageId)

        chatService.sendMessage(ContentType.PLAIN_TEXT, mockMessage)

        val result = chatService.resendFailedMessage(messageId)
        assertTrue(result.isSuccess)
        verify(connectionDetailsProvider, times(2)).getConnectionDetails()
        verify(awsClient, times(2)).sendMessage(mockConnectionDetails.connectionToken, contentType, mockMessage)
        unmockkStatic(UUID::class)
    }

    @Test
    fun test_sendEvent_success() = runTest {
        val contentType = ContentType.TYPING
        val eventContent = "Typing event"
        val mockConnectionDetails = createMockConnectionDetails("valid_token")

        `when`(connectionDetailsProvider.getConnectionDetails()).thenReturn(mockConnectionDetails)
        `when`(awsClient.sendEvent(mockConnectionDetails.connectionToken, contentType, eventContent))
            .thenReturn(Result.success(
            SendEventResponse {}
        ))

        val result = chatService.sendEvent(contentType, eventContent)

        assertTrue(result.isSuccess)
        verify(awsClient).sendEvent(mockConnectionDetails.connectionToken, contentType, eventContent)
    }

    @Test
    fun test_sendEvent_failure() = runTest {
        val contentType = ContentType.TYPING
        val eventContent = "Typing event"
        val mockConnectionDetails = createMockConnectionDetails("valid_token")

        `when`(connectionDetailsProvider.getConnectionDetails()).thenReturn(mockConnectionDetails)
        `when`(awsClient.sendEvent(mockConnectionDetails.connectionToken, contentType, eventContent)).thenThrow(RuntimeException("Event error"))

        val result = chatService.sendEvent(contentType, eventContent)

        assertTrue(result.isFailure)
        verify(awsClient).sendEvent(mockConnectionDetails.connectionToken, contentType, eventContent)
    }

    @Test
    fun test_sendEvent_noConnectionDetails() = runTest {
        `when`(connectionDetailsProvider.getConnectionDetails()).thenReturn(null)
        val result = chatService.sendEvent(ContentType.TYPING, "Typing event")
        assertTrue(result.isFailure)
        verify(connectionDetailsProvider).getConnectionDetails()
    }

    @Test
    fun test_sendAttachment_noUri() = runTest {
        val result = chatService.sendAttachment(Uri.EMPTY)
        assertTrue(result.isFailure)
    }

    @Test
    fun test_sendAttachment_success() = runTest {
        // Mock Context and ContentResolver
        val mockContentResolver = mock(ContentResolver::class.java)

        // Mock URI and file name retrieval
        `when`(context.contentResolver).thenReturn(mockContentResolver)

        // Mock connection details and attachment manager
        val mockConnectionDetails = createMockConnectionDetails("valid_token")
        val mockAttachmentId = "attachment123"
        `when`(connectionDetailsProvider.getConnectionDetails()).thenReturn(mockConnectionDetails)
        `when`(attachmentsManager.sendAttachment(mockConnectionDetails.connectionToken, mockUri)).thenReturn(Result.success(mockAttachmentId))

        // Call the sendAttachment method
        val result = chatService.sendAttachment(mockUri)

        // Verify the result
        assertTrue(result.isSuccess)
        verify(connectionDetailsProvider).getConnectionDetails()
        verify(attachmentsManager).sendAttachment(mockConnectionDetails.connectionToken, mockUri)
    }


    @Test
    fun test_sendAttachment_failure() = runTest {
        // Mock Context and ContentResolver
        val mockContentResolver = mock(ContentResolver::class.java)

        // Mock URI and file name retrieval
        `when`(context.contentResolver).thenReturn(mockContentResolver)

        val mockConnectionDetails = createMockConnectionDetails("invalid_token")
        `when`(connectionDetailsProvider.getConnectionDetails()).thenReturn(mockConnectionDetails)

        `when`(attachmentsManager.sendAttachment(mockConnectionDetails.connectionToken, mockUri)).thenThrow(RuntimeException("Network error"))

        val result = chatService.sendAttachment(mockUri)

        assertTrue(result.isFailure)
        verify(connectionDetailsProvider).getConnectionDetails()
        verify(attachmentsManager).sendAttachment(mockConnectionDetails.connectionToken, mockUri)
    }

    @Test
    fun test_sendAttachment_noConnectionDetails() = runTest {
        `when`(connectionDetailsProvider.getConnectionDetails()).thenReturn(null)
        val result = chatService.sendAttachment(mockUri)
        assertTrue(result.isFailure)
        verify(connectionDetailsProvider).getConnectionDetails()
        verify(attachmentsManager, never()).sendAttachment(anyString(), anyOrNull())
    }

    @Test
    fun test_resendFailedAttachment_success() = runTest {
        val mockConnectionDetails = createMockConnectionDetails("valid_token")
        // Mock Context and ContentResolver
        val mockContentResolver = mock(ContentResolver::class.java)
        val mockAttachmentId = "attachment123"
        val messageId = "123e4567-e89b-12d3-a456-426614174000"
        mockkStatic(UUID::class)
        every { UUID.randomUUID() } returns UUID.fromString(messageId)

        // Mock URI and file name retrieval
        `when`(context.contentResolver).thenReturn(mockContentResolver)
        `when`(connectionDetailsProvider.getConnectionDetails()).thenReturn(mockConnectionDetails)
        `when`(attachmentsManager.sendAttachment(mockConnectionDetails.connectionToken, mockUri)).thenThrow(RuntimeException("Network error")).thenReturn(Result.success(mockAttachmentId))

        chatService.sendAttachment(mockUri)

        val result = chatService.resendFailedMessage(messageId)
        assertTrue(result.isSuccess)
        verify(connectionDetailsProvider, times(2)).getConnectionDetails()
        verify(attachmentsManager, times(2)).sendAttachment(mockConnectionDetails.connectionToken, mockUri)
        unmockkStatic(UUID::class)
    }

    @Test
    fun test_downloadAttachment_success() = runTest {
        val attachmentId = "attachment123"
        val fileName = "file.pdf"
        val mockUrl = URL("https://example.com/file")
        val mockConnectionDetails = createMockConnectionDetails("valid_token")

        `when`(connectionDetailsProvider.getConnectionDetails()).thenReturn(mockConnectionDetails)
        `when`(attachmentsManager.downloadAttachment(mockConnectionDetails.connectionToken, attachmentId, fileName)).thenReturn(Result.success(mockUrl))

        val result = chatService.downloadAttachment(attachmentId, fileName)

        assertTrue(result.isSuccess)
        assertEquals(mockUrl, result.getOrNull())
        verify(attachmentsManager).downloadAttachment(mockConnectionDetails.connectionToken, attachmentId, fileName)
    }

    @Test
    fun test_downloadAttachment_failure() = runTest {
        val attachmentId = "attachment123"
        val fileName = "file.pdf"
        val mockConnectionDetails = createMockConnectionDetails("valid_token")

        `when`(connectionDetailsProvider.getConnectionDetails()).thenReturn(mockConnectionDetails)
        `when`(attachmentsManager.downloadAttachment(mockConnectionDetails.connectionToken, attachmentId, fileName)).thenThrow(RuntimeException("Download error"))

        val result = chatService.downloadAttachment(attachmentId, fileName)

        assertTrue(result.isFailure)
        verify(attachmentsManager).downloadAttachment(mockConnectionDetails.connectionToken, attachmentId, fileName)
    }

    @Test
    fun test_downloadAttachment_noConnectionDetails() = runTest {
        `when`(connectionDetailsProvider.getConnectionDetails()).thenReturn(null)
        val result = chatService.downloadAttachment("attachment123", "file.pdf")
        assertTrue(result.isFailure)
        verify(connectionDetailsProvider).getConnectionDetails()
    }

    @Test
    fun test_downloadAttachment_noFileName() = runTest {
        val result = chatService.downloadAttachment("attachment123", "")
        assertTrue(result.isFailure)
    }

    @Test
    fun test_downloadAttachment_noAttachmentId() = runTest {
        val result = chatService.downloadAttachment("", "file.pdf")
        assertTrue(result.isFailure)
    }

    @Test
    fun test_getTranscript_success() = runTest {
        val scanDirection = ScanDirection.BACKWARD
        val sortKey = SortKey.ASCENDING
        val maxResults = 10
        val nextToken = "nextToken123"
        val startPosition = StartPosition { id = "startId" }
        val mockTranscriptResponse = TranscriptResponse("", nextToken, listOf())

        val mockConnectionDetails = createMockConnectionDetails("valid_token")
        `when`(connectionDetailsProvider.getConnectionDetails()).thenReturn(mockConnectionDetails)

        // Create a mock GetTranscriptResponse and configure it to return expected values
        val mockGetTranscriptResult = mock<GetTranscriptResponse>()
        `when`(mockGetTranscriptResult.transcript).thenReturn(listOf())
        `when`(mockGetTranscriptResult.initialContactId).thenReturn("")
        `when`(mockGetTranscriptResult.nextToken).thenReturn(nextToken)

        `when`(awsClient.getTranscript(anyOrNull())).thenReturn(Result.success(mockGetTranscriptResult))

        val result = chatService.getTranscript(scanDirection, sortKey, maxResults, nextToken, startPosition)

        assertTrue(result.isSuccess)
        assertEquals(mockTranscriptResponse, result.getOrNull())
        verify(awsClient).getTranscript(anyOrNull())
    }

    @Test
    fun test_getTranscript_failure() = runTest {
        val scanDirection = ScanDirection.BACKWARD
        val sortKey = SortKey.ASCENDING
        val maxResults = 10
        val nextToken = "nextToken123"
        val startPosition = StartPosition { id = "startId" }

        val mockConnectionDetails = createMockConnectionDetails("valid_token")
        `when`(connectionDetailsProvider.getConnectionDetails()).thenReturn(mockConnectionDetails)

        `when`(awsClient.getTranscript(anyOrNull())).thenThrow(RuntimeException("Transcript error"))

        val result = chatService.getTranscript(scanDirection, sortKey, maxResults, nextToken, startPosition)

        assertTrue(result.isFailure)
        assertEquals("Transcript error", result.exceptionOrNull()?.message)

        verify(awsClient).getTranscript(anyOrNull())
    }

    private fun createMockItem(id: String, timestamp: String): Item {
        return Item {
            absoluteTime = timestamp
            content = "test${id}"
            contentType = "text/plain"
            this.id = id
            type = ChatItemType.Message
            participantId = id
            displayName = "test${id}"
            participantRole = ParticipantRole.Customer
        }
    }

    @Test
    fun test_getTranscript_previousTranscriptNextToken() = runTest {
        val chatServiceInstance = chatService as ChatServiceImpl

        val mockConnectionDetails = createMockConnectionDetails("valid_token")
        `when`(connectionDetailsProvider.getConnectionDetails()).thenReturn(mockConnectionDetails)
        val chatDetails = ChatDetails(participantToken = "token")
        chatServiceInstance.createChatSession(chatDetails)
        advanceUntilIdle()

        // Create a mock GetTranscriptResponse and configure it to return expected values
        val mockGetTranscriptResult = mock<GetTranscriptResponse>()
        `when`(mockGetTranscriptResult.transcript).thenReturn(listOf())
        `when`(mockGetTranscriptResult.nextToken).thenReturn("nextToken1")
        `when`(mockGetTranscriptResult.initialContactId).thenReturn("")
        `when`(awsClient.getTranscript(anyOrNull())).thenReturn(Result.success(mockGetTranscriptResult))

        chatServiceInstance.getTranscript(ScanDirection.BACKWARD, SortKey.ASCENDING, 10, null, null)
        advanceUntilIdle()

        // Expect previousTranscriptNextToken to be set when internal transcript is empty.
        assertEquals(chatServiceInstance.previousTranscriptNextToken, "nextToken1")

        // Add items to the internal transcript
        val transcriptItem1 = Message(id = "1", timeStamp = "2024-01-01T00:00:00Z", participant = "user", contentType = "text/plain", text = "Hello")
        val transcriptItem2 = Message(id = "2", timeStamp = "2025-01-01T00:01:00Z", participant = "agent", contentType = "text/plain", text = "Hi")
        transcriptSharedFlow.emit(Pair(transcriptItem1, true))
        transcriptSharedFlow.emit(Pair(transcriptItem2, true))
        advanceUntilIdle()

        // Expect previousTranscriptNextToken to persist when items are added
        assertEquals(chatServiceInstance.previousTranscriptNextToken, "nextToken1")

        // Expect previousTranscriptNextToken to be set when getTranscript returns an empty list.
        `when`(mockGetTranscriptResult.transcript).thenReturn(listOf())
        `when`(mockGetTranscriptResult.nextToken).thenReturn("nextToken2")
        `when`(awsClient.getTranscript(anyOrNull())).thenReturn(Result.success(mockGetTranscriptResult))

        chatServiceInstance.getTranscript(ScanDirection.BACKWARD, SortKey.ASCENDING, 10, null, null)
        advanceUntilIdle()

        assertEquals(chatServiceInstance.previousTranscriptNextToken, "nextToken2")

        // Expect previousTranscriptNextToken to be set when getTranscript returns an older message.
        val item1 = createMockItem("1", "2023-01-01T00:00:00Z")
        `when`(mockGetTranscriptResult.transcript).thenReturn(listOf(item1))
        `when`(mockGetTranscriptResult.nextToken).thenReturn("nextToken3")

        chatServiceInstance.getTranscript(ScanDirection.BACKWARD, SortKey.ASCENDING, 10, null, null)
        advanceUntilIdle()

        assertEquals(chatServiceInstance.previousTranscriptNextToken, "nextToken3")

        // Expect previousTranscriptNextToken to be the same when getTranscript returns a newer message.
        val item2 = createMockItem("2", "2025-01-01T00:00:00Z")
        `when`(mockGetTranscriptResult.transcript).thenReturn(listOf(item2))
        `when`(mockGetTranscriptResult.nextToken).thenReturn("nextToken4")

        chatServiceInstance.getTranscript(ScanDirection.BACKWARD, SortKey.ASCENDING, 10, null, null)
        advanceUntilIdle()

        assertEquals(chatServiceInstance.previousTranscriptNextToken, "nextToken3")

        // Expect previousTranscriptNextToken to be the same when receiving an empty array using startPosition.
        `when`(mockGetTranscriptResult.transcript).thenReturn(listOf())
        `when`(mockGetTranscriptResult.nextToken).thenReturn("nextToken5")
        val mockStartPosition = StartPosition { id = "1234" }

        chatServiceInstance.getTranscript(ScanDirection.BACKWARD, SortKey.ASCENDING, 10, null, mockStartPosition)
        advanceUntilIdle()

        assertEquals(chatServiceInstance.previousTranscriptNextToken, "nextToken3")
    }

    @Test
    fun test_fetchReconnectedTranscript_success() = runTest {
        val chatDetails = ChatDetails(participantToken = "token")
        val mockConnectionDetails = createMockConnectionDetails("valid_token")
        `when`(connectionDetailsProvider.getConnectionDetails()).thenReturn(mockConnectionDetails)
        chatService.createChatSession(chatDetails)
        advanceUntilIdle()

        // Create a mock GetTranscriptResponse and configure it to return expected values
        val mockGetTranscriptResult = mock<GetTranscriptResponse>()

        `when`(mockGetTranscriptResult.initialContactId).thenReturn("")
        `when`(awsClient.getTranscript(anyOrNull())).thenReturn(Result.success(mockGetTranscriptResult))

        // Add items to the internal transcript and emit reconnection event.
        // This scenario should call getTranscript once since the empty transcript response.
        `when`(mockGetTranscriptResult.transcript).thenReturn(listOf())
        `when`(mockGetTranscriptResult.nextToken).thenReturn("nextToken1")

        val transcriptItem1 = Message(id = "1", timeStamp = "2024-01-01T00:00:00Z", participant = "user", contentType = "text/plain", text = "Hello")
        val transcriptItem2 = Message(id = "2", timeStamp = "2025-01-01T00:01:00Z", participant = "agent", contentType = "text/plain", text = "Hi")
        chatService.internalTranscript.add(transcriptItem1)
        chatService.internalTranscript.add(transcriptItem2)
        val chatEvent = ChatEventPayload(ChatEvent.ConnectionReEstablished)
        eventSharedFlow.emit(chatEvent)
        advanceUntilIdle()
        verify(awsClient, times(1)).getTranscript(anyOrNull())
    }

    @Test
    fun test_sendMessageReceipt_success() = runTest {
        val messageId = "messageId123"
        val receiptType = MessageReceiptType.MESSAGE_READ

        `when`(messageReceiptsManager.throttleAndSendMessageReceipt(receiptType, messageId)).thenReturn(Result.success(
            PendingMessageReceipts()
        ))

        val result = chatService.sendMessageReceipt(receiptType, messageId)

        assertTrue(result.isSuccess)
        verify(messageReceiptsManager).throttleAndSendMessageReceipt(receiptType, messageId)
    }

    @Test
    fun test_sendMessageReceipt_failure() = runTest {
        val messageId = "messageId123"
        val receiptType = MessageReceiptType.MESSAGE_READ

        `when`(messageReceiptsManager.throttleAndSendMessageReceipt(receiptType, messageId)).thenReturn(Result.failure(Exception("Receipt error")))

        val result = chatService.sendMessageReceipt(receiptType, messageId)

        assertTrue(result.isFailure)
        verify(messageReceiptsManager).throttleAndSendMessageReceipt(receiptType, messageId)
    }

    @Test
    fun test_eventPublisher_emitsCorrectEvent() = runTest {
        var assertCalled = false
        val chatDetails = ChatDetails(participantToken = "token")
        chatService.createChatSession(chatDetails)
        advanceUntilIdle()

        val chatEventPayload = ChatEventPayload(ChatEvent.ChatEnded)

        // Launch the flow collection within the test's coroutine scope
        val job = chatService.eventPublisher
            .onEach { eventPayload ->
                assertEquals(ChatEvent.ChatEnded, eventPayload.chatEvent)
                assertCalled = true
            }
            .launchIn(this)

        // Emit the event
        eventSharedFlow.emit(chatEventPayload)
        advanceUntilIdle()

        // Cancel the job after testing to ensure the coroutine completes
        job.cancel()

        if (!assertCalled) {
            fail("chatService.eventPublisher.onEach was not triggered")
        }
    }

    @Test
    fun test_transcriptPublisher_emitsCorrectTranscriptItem() = runTest {
        var assertCalled = false
        val chatDetails = ChatDetails(participantToken = "token")
        chatService.createChatSession(chatDetails)
        advanceUntilIdle()

        val transcriptItem = Message(id = "1", timeStamp = "mockedTimestamp", participant = "user",
            contentType = "text/plain", text = "Hello")

        val job = chatService.transcriptPublisher
            .onEach { item ->
                assertEquals(transcriptItem, item)
                assertCalled = true
            }
            .launchIn(this)

        // Emit the transcript item
        transcriptSharedFlow.emit(Pair(transcriptItem, true))
        advanceUntilIdle()
        // Cancel the job after testing to ensure the coroutine completes
        job.cancel()

        if (!assertCalled) {
            fail("chatService.transcriptPublisher.onEach was not triggered")
        }
    }

    @Test
    fun test_transcriptListPublisher_emitsTranscriptList() = runTest {
        var assertCalled = false
        var emissionCount = 0
        val chatDetails = ChatDetails(participantToken = "token")
        chatService.createChatSession(chatDetails)
        advanceUntilIdle()

        val transcriptItem1 = Message(id = "1", timeStamp = "2024-01-01T00:00:00Z", participant = "user", contentType = "text/plain", text = "Hello")
        val transcriptItem2 = Message(id = "2", timeStamp = "2024-01-01T00:01:00Z", participant = "agent", contentType = "text/plain", text = "Hi")

        // Launch the flow collection within the test's coroutine scope
        val job = chatService.transcriptListPublisher
            .onEach { transcriptData ->
                emissionCount++
                when (emissionCount) {
                    1 -> {
                        // First emission should have 1 item
                        assertEquals(1, transcriptData.transcriptList.size)
                        assertEquals(transcriptItem1, transcriptData.transcriptList[0])
                    }
                    2 -> {
                        // Second emission should have 2 items
                        assertEquals(2, transcriptData.transcriptList.size)
                        assertEquals(transcriptItem1, transcriptData.transcriptList[0])
                        assertEquals(transcriptItem2, transcriptData.transcriptList[1])
                        assertCalled = true
                    }
                }
            }
            .launchIn(this)

        // Emit the transcript items
        transcriptSharedFlow.emit(Pair(transcriptItem1, true))
        transcriptSharedFlow.emit(Pair(transcriptItem2, true))
        advanceUntilIdle()

        // Cancel the job after testing to ensure the coroutine completes
        job.cancel()

        // Verify we got exactly 2 emissions and the final assertion was called
        assertEquals(2, emissionCount)
        if (!assertCalled) {
            fail("chatService.transcriptListPublisher.onEach was not triggered for final emission")
        }
    }

    @Test
    fun test_chatSessionStatePublisher_emitsSessionState() = runTest {
        // Launch the flow collection within the test's coroutine scope
        val job = chatService.chatSessionStatePublisher
            .onEach { isActive ->
                assertTrue(isActive)
            }
            .launchIn(this)

        // Emit the session state
        chatSessionStateFlow.emit(true)

        // Cancel the job after testing to ensure the coroutine completes
        job.cancel()
    }

    @Test
    fun test_reset() = runTest {
        // Add message in internal transcript
        val transcriptItem = Message(id = "1", timeStamp = "mockedTimestamp", participant = "user",
            contentType = "text/plain", text = "Hello")
        chatService.internalTranscript.add(0, transcriptItem)

        // Execute reset
        chatService.reset()

        // Validate that websocket disconnected, tokens are reset and internal transcript is deleted
        verify(webSocketManager).disconnect("Resetting ChatService")
        verify(connectionDetailsProvider).reset()
        assertEquals(0, chatService.internalTranscript.size)
    }

    /**
     * Regression test for the ConcurrentModificationException reported in issue #102.
     *
     * The transcript collections are touched from the main-dispatcher coroutines, the typing
     * indicator timer thread, and the IO dispatcher. This test drives inserts and typing-indicator
     * removals from multiple real threads at once; before the fix, the removeIf in
     * removeTypingIndicators would structurally modify internalTranscript while
     * handleTranscriptItemUpdate was iterating it in indexOfFirst, throwing
     * ConcurrentModificationException.
     */
    @Test
    fun test_concurrentTranscriptUpdates_doNotThrowConcurrentModificationException() {
        // A real multi-threaded dispatcher is required here: the StandardTestDispatcher used by the
        // other tests is single-threaded and cannot surface this race.
        val executor = Executors.newFixedThreadPool(8) as ThreadPoolExecutor
        val realDispatcher = executor.asCoroutineDispatcher()
        Dispatchers.setMain(realDispatcher)

        // Hand-written fakes rather than Mockito mocks for every collaborator this test invokes
        // concurrently: Mockito's invocation container is not safe for concurrent invocation and can
        // throw ConcurrentModificationException from its own internals, which would otherwise be
        // caught below and misreported as a transcript race.
        val fakeConnectionDetails = createMockConnectionDetails("valid_token")
        val fakeReceiptsManager = object : MessageReceiptsManager {
            override var timer: Timer? = null
            override var throttleTime: Double = 0.0
            override var deliveredThrottleTime: Double = 0.0
            override var shouldSendMessageReceipts: Boolean = false
            override suspend fun throttleAndSendMessageReceipt(
                event: MessageReceiptType,
                messageId: String
            ): Result<PendingMessageReceipts> = Result.success(PendingMessageReceipts())
            override fun invalidateTimer() {}
            override fun handleMessageReceipt(event: MessageReceiptType, messageId: String) {}
            override fun clearPendingMessageReceipts() {}
        }
        val fakeProvider = object : ConnectionDetailsProvider {
            override fun updateChatDetails(newDetails: ChatDetails) {}
            override fun getConnectionDetails(): ConnectionDetails = fakeConnectionDetails
            override fun updateConnectionDetails(newDetails: ConnectionDetails) {}
            override fun getChatDetails(): ChatDetails = ChatDetails(participantToken = "token")
            override fun isChatSessionActive(): Boolean = true
            override fun setChatSessionState(isActive: Boolean) {}
            override fun reset() {}
            override var chatSessionState: StateFlow<Boolean> = MutableStateFlow(true)
        }
        val fakeAwsClient = object : AWSClient() {
            override suspend fun createParticipantConnection(participantToken: String) =
                Result.success(fakeConnectionDetails)

            override suspend fun sendMessage(
                connectionToken: String,
                contentType: ContentType,
                message: String
            ) = Result.success(SendMessageResponse {})

            override suspend fun sendEvent(
                connectionToken: String,
                contentType: ContentType,
                content: String
            ) = Result.success(SendEventResponse {})
        }

        val service = ChatServiceImpl(
            context,
            fakeAwsClient,
            fakeProvider,
            webSocketManager,
            metricsManager,
            attachmentsManager,
            fakeReceiptsManager
        )

        val failure = AtomicReference<Throwable?>(null)

        // The CME in the reported stack trace is thrown inside coroutineScope.launch, i.e. on a
        // dispatcher thread owned by the service, NOT on the threads this test spawns. That scope
        // uses a plain Job with no CoroutineExceptionHandler, so without this hook the exception is
        // merely printed, silently cancels the scope, and the test would still pass green.
        //
        // The handler is process-wide, so record only throwables originating in SDK code. Otherwise
        // unrelated noise (another test class's leftover coroutines, Robolectric internals, or a
        // RejectedExecutionException from closing the pool) would fail this test.
        val previousHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { _, throwable ->
            val fromSdk = throwable.stackTrace.any {
                it.className.startsWith("com.amazon.connect.chat.sdk")
            }
            if (fromSdk) failure.compareAndSet(null, throwable)
        }

        try {
            // Start the session so the websocket transcript subscription is collecting.
            runBlocking { service.createChatSession(ChatDetails(participantToken = "token")) }

            // Wait deterministically for the collector to subscribe. transcriptSharedFlow has zero
            // replay, so emitting before it subscribes would drop every event on the floor and the
            // test would pass while exercising nothing.
            val subscribed = (1..100).any {
                if (transcriptSharedFlow.subscriptionCount.value > 0) true
                else { Thread.sleep(50); false }
            }
            assertTrue("Transcript collector never subscribed", subscribed)

            val threadCount = 8
            val iterations = 150
            val startLatch = CountDownLatch(1)
            val doneLatch = CountDownLatch(threadCount)

            repeat(threadCount) { threadIndex ->
                Thread {
                    try {
                        startLatch.await()
                        repeat(iterations) { i ->
                            runBlocking {
                                if (threadIndex % 2 == 0) {
                                    // Inserts into the transcript: goes through
                                    // sendSingleUpdateToClient -> handleTranscriptItemUpdate, and
                                    // iterates transcriptDict via getRecentDisplayName.
                                    service.sendMessage(
                                        ContentType.PLAIN_TEXT,
                                        "message $threadIndex-$i"
                                    )
                                } else {
                                    // Typing events and agent messages: the agent branch calls
                                    // removeTypingIndicators, whose removeIf structurally modifies
                                    // internalTranscript concurrently with the inserts above.
                                    transcriptSharedFlow.emit(
                                        Event(
                                            id = "typing-$threadIndex-$i",
                                            timeStamp = "2024-01-01T00:00:00.${i}Z",
                                            contentType = ContentType.TYPING.type
                                        ) to true
                                    )
                                    transcriptSharedFlow.emit(
                                        Message(
                                            id = "agent-$threadIndex-$i",
                                            timeStamp = "2024-01-01T00:00:00.${i}Z",
                                            participant = Constants.AGENT,
                                            contentType = ContentType.PLAIN_TEXT.type,
                                            text = "agent message $i"
                                        ) to true
                                    )
                                }
                            }
                        }
                    } catch (t: Throwable) {
                        failure.compareAndSet(null, t)
                    } finally {
                        doneLatch.countDown()
                    }
                }.start()
            }

            startLatch.countDown()
            assertTrue("Concurrency test timed out", doneLatch.await(60, TimeUnit.SECONDS))

            // Let coroutines already dispatched to the service scope finish, so exceptions thrown
            // there reach the handler above before we assert. Wait for the pool to actually go idle
            // rather than sleeping a fixed interval, which on a loaded machine would let a genuine
            // regression slip through green.
            runBlocking { service.reset() }
            val drained = (1..200).any {
                if (executor.activeCount == 0 && executor.queue.isEmpty()) true
                else { Thread.sleep(50); false }
            }
            assertTrue("Service coroutines never drained", drained)

            failure.get()?.let {
                val origin = it.stackTrace.firstOrNull { frame ->
                    frame.className.startsWith("com.amazon.connect.chat.sdk")
                }
                fail("Concurrent transcript access threw ${it::class.java.name} at $origin")
            }
        } finally {
            Dispatchers.setMain(testDispatcher)
            realDispatcher.close()
            Thread.setDefaultUncaughtExceptionHandler(previousHandler)
        }
    }

    /**
     * Two concurrent retries of the same failed message must send it only once. The Failed check
     * and the removal in resendFailedMessage share one lock, so exactly one retry can pass the check.
     */
    @Test
    fun test_concurrentResendOfSameFailedMessage_sendsItOnlyOnce() {
        val sendCounts = ConcurrentHashMap<String, AtomicInteger>()
        val fakeAwsClient = object : AWSClient() {
            override suspend fun sendMessage(
                connectionToken: String,
                contentType: ContentType,
                message: String
            ): Result<SendMessageResponse> {
                sendCounts.computeIfAbsent(message) { AtomicInteger() }.incrementAndGet()
                return Result.failure(RuntimeException("Network error"))
            }
        }

        withConcurrentService(fakeAwsClient) { service ->
            repeat(300) { i ->
                val text = "message $i"
                runBlocking { service.sendMessage(ContentType.PLAIN_TEXT, text) }
                val messageId = transcriptDictOf(service) {
                    it.values.filterIsInstance<Message>().first { m -> m.text == text }.id
                }

                val barrier = CyclicBarrier(2)
                val accepted = AtomicInteger()
                val threads = List(2) {
                    Thread {
                        barrier.await()
                        val result = runBlocking { service.resendFailedMessage(messageId) }
                        // A retry that passes the check resends, which fails again with the
                        // network error; a rejected retry fails with "Unable to find".
                        if (result.exceptionOrNull()?.message != "Unable to find the failed message") {
                            accepted.incrementAndGet()
                        }
                    }.apply { start() }
                }
                threads.forEach { it.join(10_000) }

                assertEquals("Iteration $i: exactly one retry should pass the Failed check", 1, accepted.get())
                assertEquals("Iteration $i: original send plus one retry", 2, sendCounts.getValue(text).get())
            }
        }
    }

    /**
     * getTranscript must not lose a fetched page when another thread empties the transcript while
     * the response is processed. The empty check and the oldest-item read share one lock, so first()
     * can no longer run against a list that was emptied after the check.
     */
    @Test
    fun test_getTranscript_whileTranscriptIsEmptiedConcurrently_doesNotFail() {
        val fakeAwsClient = object : AWSClient() {
            override suspend fun getTranscript(request: GetTranscriptRequest): Result<GetTranscriptResponse> =
                Result.success(GetTranscriptResponse {
                    transcript = listOf(createMockItem("server-item", "2024-01-01T00:00:00.000Z"))
                })
        }

        withConcurrentService(fakeAwsClient) { service ->
            val running = AtomicBoolean(true)
            val mutator = Thread {
                var n = 0
                while (running.get()) {
                    transcriptDictOf(service) {
                        service.internalTranscript.add(
                            Message(
                                id = "local-${n++}",
                                timeStamp = "2024-01-01T00:00:01.000Z",
                                participant = Constants.CUSTOMER,
                                contentType = ContentType.PLAIN_TEXT.type,
                                text = "local"
                            )
                        )
                    }
                    transcriptDictOf(service) { service.internalTranscript.clear() }
                }
            }.apply { start() }

            try {
                repeat(3_000) { i ->
                    val result = runBlocking { service.getTranscript(null, null, null, null, null) }
                    result.exceptionOrNull()?.let { fail("getTranscript call $i failed with $it") }
                }
            } finally {
                running.set(false)
                mutator.join(10_000)
            }
        }
    }

    /**
     * Every transcript item updateTranscriptDict stores must be published, even if another thread
     * removes it from the dictionary right after the update. The item is read in the same lock
     * block as the update, so the removal cannot make the per-item publish silently skip it.
     */
    @Test
    fun test_updateTranscriptDict_whileItemsAreRemovedConcurrently_publishesEveryItem() {
        withConcurrentService(object : AWSClient() {}) { service ->
            val published = ConcurrentHashMap.newKeySet<String>()
            val collector = CoroutineScope(Dispatchers.IO).launch {
                service.transcriptPublisher.collect { published.add(it.id) }
            }
            // MutableSharedFlow has no replay, so wait for the collector before publishing.
            val publisherField = ChatServiceImpl::class.java.getDeclaredField("_transcriptPublisher").apply { isAccessible = true }
            val publisher = publisherField.get(service) as MutableSharedFlow<*>
            assertTrue("Collector never subscribed", (1..100).any {
                if (publisher.subscriptionCount.value > 0) true else { Thread.sleep(20); false }
            })

            val update = ChatServiceImpl::class.java.getDeclaredMethod(
                "updateTranscriptDict", TranscriptItem::class.java, Boolean::class.javaPrimitiveType
            ).apply { isAccessible = true }
            val running = AtomicBoolean(true)
            val remover = Thread {
                while (running.get()) transcriptDictOf(service) { it.clear() }
            }.apply { start() }

            val count = 5_000
            try {
                repeat(count) { i ->
                    val item = Message(
                        id = "item-$i",
                        timeStamp = "2024-01-01T00:00:00.000Z",
                        participant = Constants.CUSTOMER,
                        contentType = ContentType.PLAIN_TEXT.type,
                        text = "text $i"
                    )
                    update.invoke(service, item, false)
                }
            } finally {
                running.set(false)
                remover.join(10_000)
            }

            assertTrue("Only ${published.size} of $count items were published", (1..200).any {
                if (published.size == count) true else { Thread.sleep(50); false }
            })
            collector.cancel()
        }
    }

    /** Runs [block] against a service on a real multi-threaded Main dispatcher with thread-safe fakes. */
    private fun withConcurrentService(awsClient: AWSClient, block: (ChatServiceImpl) -> Unit) {
        val executor = Executors.newFixedThreadPool(4)
        val realDispatcher = executor.asCoroutineDispatcher()
        Dispatchers.setMain(realDispatcher)
        val fakeConnectionDetails = createMockConnectionDetails("valid_token")
        val fakeProvider = object : ConnectionDetailsProvider {
            override fun updateChatDetails(newDetails: ChatDetails) {}
            override fun getConnectionDetails(): ConnectionDetails = fakeConnectionDetails
            override fun updateConnectionDetails(newDetails: ConnectionDetails) {}
            override fun getChatDetails(): ChatDetails = ChatDetails(participantToken = "token")
            override fun isChatSessionActive(): Boolean = true
            override fun setChatSessionState(isActive: Boolean) {}
            override fun reset() {}
            override var chatSessionState: StateFlow<Boolean> = MutableStateFlow(true)
        }
        val service = ChatServiceImpl(
            context,
            awsClient,
            fakeProvider,
            webSocketManager,
            metricsManager,
            attachmentsManager,
            messageReceiptsManager
        )
        try {
            block(service)
        } finally {
            Dispatchers.setMain(testDispatcher)
            realDispatcher.close()
        }
    }

    /** Runs [block] on the service's transcript dictionary while holding its transcript lock. */
    private fun <T> transcriptDictOf(service: ChatServiceImpl, block: (MutableMap<String, TranscriptItem>) -> T): T {
        val lock = ChatServiceImpl::class.java.getDeclaredField("transcriptLock").apply { isAccessible = true }
            .get(service)
        val dictField = ChatServiceImpl::class.java.getDeclaredField("transcriptDict").apply { isAccessible = true }
        synchronized(lock) {
            @Suppress("UNCHECKED_CAST")
            return block(dictField.get(service) as MutableMap<String, TranscriptItem>)
        }
    }

    private fun createMockConnectionDetails(token : String): ConnectionDetails {
        return ConnectionDetails(
            connectionToken = token,
            websocketUrl = "mockedWebsocketUrl",
            expiry = "mockedExpiryTime"
        )
    }


    private fun serviceErrorFromHttpResponse(statusCode: Int, errorType: String): Throwable {
        val server = MockWebServer()
        server.start()
        server.enqueue(
            MockResponse()
                .setResponseCode(statusCode)
                .setHeader("Content-Type", "application/json")
                .setHeader("x-amzn-ErrorType", errorType)
                .setBody("""{"message":"error"}""")
        )
        val client = DefaultAWSClient.createConnectParticipantClient(Region.US_WEST_2).withConfig {
            endpointUrl = Url.parse(server.url("/").toString())
            retryStrategy { maxAttempts = 1 }
        }
        try {
            return runBlocking {
                runCatching { client.createParticipantConnection(CreateParticipantConnectionRequest { participantToken = "token" }) }
            }.exceptionOrNull() ?: throw AssertionError("Expected a service error")
        } finally {
            client.close()
            server.shutdown()
        }
    }

    private suspend fun TestScope.requestNewWebSocketUrlFailingWith(error: Throwable): List<ChatEventPayload> {
        whenever(webSocketManager.isReconnecting).thenReturn(MutableStateFlow(false))
        whenever(connectionDetailsProvider.getChatDetails()).thenReturn(ChatDetails(participantToken = "token"))
        `when`(awsClient.createParticipantConnection("token")).thenReturn(Result.failure(error))

        val events = mutableListOf<ChatEventPayload>()
        val collector = chatService.eventPublisher.onEach { events.add(it) }.launchIn(this)
        advanceUntilIdle()
        newWsUrlFlow.emit(Unit)
        advanceUntilIdle()
        collector.cancel()
        return events
    }

    @Test
    fun test_newWsUrlRequest_accessDeniedServiceError_endsChat() = runTest {
        val error = serviceErrorFromHttpResponse(403, "AccessDeniedException")
        assertTrue(error is AccessDeniedException)

        val events = requestNewWebSocketUrlFailingWith(error)

        assertTrue(events.any { it.chatEvent == ChatEvent.ChatEnded })
        verify(connectionDetailsProvider).setChatSessionState(false)
    }

    @Test
    fun test_newWsUrlRequest_otherServiceError_doesNotEndChat() = runTest {
        val error = serviceErrorFromHttpResponse(500, "InternalServerException")

        val events = requestNewWebSocketUrlFailingWith(error)

        assertTrue(events.none { it.chatEvent == ChatEvent.ChatEnded })
        verify(connectionDetailsProvider, never()).setChatSessionState(false)
    }

    @Test
    fun test_newWsUrlRequest_customClientErrorMentioning403_endsChat() = runTest {
        val events = requestNewWebSocketUrlFailingWith(RuntimeException("HTTP 403 Forbidden"))

        assertTrue(events.any { it.chatEvent == ChatEvent.ChatEnded })
        verify(connectionDetailsProvider).setChatSessionState(false)
    }

    // ==================== Authenticate Customer events ====================

    private fun authItem(id: String, contentType: ContentType, time: String) = Item {
        this.id = id
        this.contentType = contentType.type
        this.type = ChatItemType.Event
        this.absoluteTime = time
        this.content = "{\"SessionId\":\"session-$id\"}"
        this.participantRole = ParticipantRole.System
    }

    /** Parses serialized transcript items the way the real WebSocketManager does for common events. */
    private suspend fun stubTranscriptItemParsing() {
        whenever(webSocketManager.parseTranscriptItemFromJson(anyString())).thenAnswer { invocation ->
            val json = org.json.JSONObject(invocation.getArgument<String>(0))
            Event(
                id = json.optString("Id"),
                timeStamp = json.optString("AbsoluteTime"),
                contentType = json.optString("ContentType"),
                text = json.optString("Content")
            )
        }
    }

    /**
     * Starts a chat, seeds the transcript with [knownItems], and returns the collected service events.
     * The catch-up returns [catchUpItems] first, then each of [nextPages] in order; every page but the
     * last has a next token.
     */
    private suspend fun TestScope.reconnectWithCatchUp(
        knownItems: List<TranscriptItem>,
        catchUpItems: List<Item>,
        nextPages: List<List<Item>> = emptyList(),
        beforeReconnect: suspend () -> Unit = {}
    ): List<ChatEventPayload> {
        `when`(connectionDetailsProvider.getConnectionDetails()).thenReturn(createMockConnectionDetails("valid_token"))
        chatService.createChatSession(ChatDetails(participantToken = "token"))
        advanceUntilIdle()
        stubTranscriptItemParsing()

        val pages = listOf(catchUpItems) + nextPages
        val responses = pages.mapIndexed { index, items ->
            val response = mock<GetTranscriptResponse>()
            `when`(response.initialContactId).thenReturn("")
            `when`(response.transcript).thenReturn(items)
            `when`(response.nextToken).thenReturn(if (index < pages.lastIndex) "page-${index + 2}" else null)
            Result.success(response)
        }
        `when`(awsClient.getTranscript(anyOrNull())).thenReturn(responses.first(), *responses.drop(1).toTypedArray())
        chatService.internalTranscript.addAll(knownItems)

        val events = mutableListOf<ChatEventPayload>()
        val collector = chatService.eventPublisher.onEach { events.add(it) }.launchIn(this)
        // ChatSession always listens here; with a listener, getTranscript suspends while it publishes.
        val transcriptListCollector = chatService.transcriptListPublisher.onEach { }.launchIn(this)
        advanceUntilIdle()
        beforeReconnect()
        eventSharedFlow.emit(ChatEventPayload(ChatEvent.ConnectionReEstablished))
        advanceUntilIdle()
        collector.cancel()
        transcriptListCollector.cancel()
        return events
    }

    @Test
    fun test_reconnect_publishesAuthenticationEventsMissedWhileDisconnected() = runTest {
        val lastKnown = Message(id = "msg-1", timeStamp = "2026-12-08T10:00:00.000Z", participant = "CUSTOMER", contentType = "text/plain", text = "Hi")

        val events = reconnectWithCatchUp(
            knownItems = listOf(lastKnown),
            catchUpItems = listOf(
                authItem("auth-cancelled", ContentType.AUTHENTICATION_CANCELLED, "2026-12-08T10:01:00.000Z"),
                authItem("auth-initiated", ContentType.AUTHENTICATION_INITIATED, "2026-12-08T10:02:00.000Z")
            )
        )

        val authEvents = events.filter { it.chatEvent == ChatEvent.Authentication }
        assertEquals(listOf("auth-cancelled", "auth-initiated"), authEvents.map { it.eventObject?.id })
        assertEquals(ContentType.AUTHENTICATION_CANCELLED.type, authEvents[0].eventObject?.contentType)
        assertEquals("{\"SessionId\":\"session-auth-initiated\"}", authEvents[1].eventObject?.text)
    }

    @Test
    fun test_reconnect_doesNotRepublishKnownOrAlreadyDeliveredAuthenticationEvents() = runTest {
        // Already in the transcript before the disconnect.
        val knownAuthEvent = Event(id = "auth-known", timeStamp = "2026-12-08T10:00:00.000Z", contentType = ContentType.AUTHENTICATION_INITIATED.type)
        // Delivered live just before the reconnect, so it is in both the live stream and the catch-up.
        val liveAuthEvent = Event(id = "auth-live", timeStamp = "2026-12-08T10:01:00.000Z", contentType = ContentType.AUTHENTICATION_SUCCESSFUL.type)

        val events = reconnectWithCatchUp(
            knownItems = listOf(knownAuthEvent),
            catchUpItems = listOf(
                authItem("auth-known", ContentType.AUTHENTICATION_INITIATED, "2026-12-08T10:00:00.000Z"),
                authItem("auth-live", ContentType.AUTHENTICATION_SUCCESSFUL, "2026-12-08T10:01:00.000Z")
            ),
            beforeReconnect = {
                eventSharedFlow.emit(ChatEventPayload(ChatEvent.Authentication, liveAuthEvent))
                eventSharedFlow.emit(ChatEventPayload(ChatEvent.Authentication, liveAuthEvent))
                advanceUntilIdle()
            }
        )

        val authEventIds = events.filter { it.chatEvent == ChatEvent.Authentication }.map { it.eventObject?.id }
        assertEquals(listOf("auth-live"), authEventIds)
    }

    @Test
    fun test_reconnect_withoutMissedAuthenticationEvents_publishesNone() = runTest {
        val lastKnown = Message(id = "msg-1", timeStamp = "2026-12-08T10:00:00.000Z", participant = "CUSTOMER", contentType = "text/plain", text = "Hi")
        val catchUpMessage = Item {
            id = "msg-2"
            contentType = "text/plain"
            type = ChatItemType.Message
            absoluteTime = "2026-12-08T10:01:00.000Z"
            content = "Hello"
            participantRole = ParticipantRole.Agent
        }

        val events = reconnectWithCatchUp(knownItems = listOf(lastKnown), catchUpItems = listOf(catchUpMessage))

        assertTrue(events.none { it.chatEvent == ChatEvent.Authentication })
    }

    private fun agentMessage(id: String, time: String) = Item {
        this.id = id
        contentType = "text/plain"
        type = ChatItemType.Message
        absoluteTime = time
        content = "Message $id"
        participantRole = ParticipantRole.Agent
    }

    private val lastKnownMessage = Message(id = "msg-1", timeStamp = "2026-12-08T10:00:00.000Z", participant = "CUSTOMER", contentType = "text/plain", text = "Hi")

    private fun authIds(events: List<ChatEventPayload>) =
        events.filter { it.chatEvent == ChatEvent.Authentication }.map { it.eventObject?.id }

    @Test
    fun test_reconnect_followsNextTokenAndDeliversSignInResultFromPageTwo() = runTest {
        val events = reconnectWithCatchUp(
            knownItems = listOf(lastKnownMessage),
            catchUpItems = listOf(
                authItem("auth-cancelled", ContentType.AUTHENTICATION_CANCELLED, "2026-12-08T10:01:00.000Z"),
                agentMessage("msg-page-1", "2026-12-08T10:02:00.000Z")
            ),
            nextPages = listOf(listOf(
                agentMessage("msg-page-2", "2026-12-08T10:03:00.000Z"),
                authItem("auth-succeeded", ContentType.AUTHENTICATION_SUCCESSFUL, "2026-12-08T10:04:00.000Z")
            ))
        )

        val requests = argumentCaptor<GetTranscriptRequest>()
        verify(awsClient, times(2)).getTranscript(requests.capture())
        assertEquals("Page 2 must be requested with page 1's nextToken", "page-2", requests.secondValue.nextToken)
        assertEquals(listOf("auth-cancelled", "auth-succeeded"), authIds(events))
        assertTrue("Page 2 messages must not be lost", chatService.internalTranscript.any { it.id == "msg-page-2" })
    }

    @Test
    fun test_reconnect_skipsInitiatedWhenItsResultWasAlsoMissed() = runTest {
        val events = reconnectWithCatchUp(
            knownItems = listOf(lastKnownMessage),
            catchUpItems = listOf(
                authItem("auth-initiated", ContentType.AUTHENTICATION_INITIATED, "2026-12-08T10:01:00.000Z"),
                authItem("auth-succeeded", ContentType.AUTHENTICATION_SUCCESSFUL, "2026-12-08T10:02:00.000Z")
            )
        )

        assertEquals("Only the result is delivered, so the app doesn't start sign-in again", listOf("auth-succeeded"), authIds(events))
    }

    @Test
    fun test_reconnect_skipsInitiatedAcrossPages() = runTest {
        val events = reconnectWithCatchUp(
            knownItems = listOf(lastKnownMessage),
            catchUpItems = listOf(authItem("auth-initiated", ContentType.AUTHENTICATION_INITIATED, "2026-12-08T10:01:00.000Z")),
            nextPages = listOf(listOf(authItem("auth-failed", ContentType.AUTHENTICATION_FAILED, "2026-12-08T10:02:00.000Z")))
        )

        assertEquals(listOf("auth-failed"), authIds(events))
    }

    @Test
    fun test_reconnect_deliversResultTheAppFetchedWhileDisconnected() = runTest {
        // The first response answers the app's own getTranscript call; the second is the catch-up.
        val events = reconnectWithCatchUp(
            knownItems = listOf(lastKnownMessage),
            catchUpItems = listOf(authItem("auth-succeeded", ContentType.AUTHENTICATION_SUCCESSFUL, "2026-12-08T10:01:00.000Z")),
            nextPages = listOf(emptyList()),
            beforeReconnect = {
                eventSharedFlow.emit(ChatEventPayload(ChatEvent.ConnectionBroken))
                advanceUntilIdle()
                chatService.getTranscript(ScanDirection.FORWARD, SortKey.ASCENDING, 100, null, null)
                advanceUntilIdle()
                assertTrue(chatService.internalTranscript.any { it.id == "auth-succeeded" })
            }
        )

        assertEquals(listOf("auth-succeeded"), authIds(events))
    }
}
