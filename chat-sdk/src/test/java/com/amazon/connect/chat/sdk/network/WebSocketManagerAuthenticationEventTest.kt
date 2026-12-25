// Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
// SPDX-License-Identifier: Apache-2.0

package com.amazon.connect.chat.sdk.network

import com.amazon.connect.chat.sdk.model.ChatEvent
import com.amazon.connect.chat.sdk.model.ChatEventPayload
import com.amazon.connect.chat.sdk.model.ContentType
import com.amazon.connect.chat.sdk.model.Event
import com.amazon.connect.chat.sdk.provider.ConnectionDetailsProvider
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mock
import org.mockito.Mockito
import org.mockito.MockitoAnnotations
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@ExperimentalCoroutinesApi
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE)
class WebSocketManagerAuthenticationEventTest {

    @Mock
    private lateinit var mockNetworkConnectionManager: NetworkConnectionManager

    @Mock
    private lateinit var mockConnectionDetailsProvider: ConnectionDetailsProvider

    private lateinit var webSocketManager: WebSocketManagerImpl

    private val authEvents = listOf(
        ContentType.AUTHENTICATION_INITIATED,
        ContentType.AUTHENTICATION_SUCCESSFUL,
        ContentType.AUTHENTICATION_FAILED,
        ContentType.AUTHENTICATION_TIMEOUT,
        ContentType.AUTHENTICATION_EXPIRED,
        ContentType.AUTHENTICATION_CANCELLED
    )

    @Before
    fun setUp() {
        MockitoAnnotations.openMocks(this)
        Mockito.`when`(mockNetworkConnectionManager.isNetworkAvailable)
            .thenReturn(MutableStateFlow(true))
        webSocketManager = WebSocketManagerImpl(
            dispatcher = StandardTestDispatcher(),
            networkConnectionManager = mockNetworkConnectionManager,
            connectionDetailsProvider = mockConnectionDetailsProvider
        )
    }

    private fun authEventJson(contentType: ContentType, isFromPastSession: Boolean = false) = """
        {
            "AbsoluteTime": "2026-12-08T10:00:00.000Z",
            "ContentType": "${contentType.type}",
            "Id": "auth-evt-1",
            "Type": "EVENT",
            "ParticipantRole": "SYSTEM",
            "DisplayName": "SYSTEM_MESSAGE",
            "Content": "{\"SessionId\":\"session-1\"}",
            "isFromPastSession": $isFromPastSession
        }
    """.trimIndent()

    @Test
    fun `authentication events emit the Authentication ChatEvent with Content as text`() = runTest {
        val received = mutableListOf<ChatEventPayload>()
        val job = launch(UnconfinedTestDispatcher(testScheduler)) {
            webSocketManager.eventPublisher.collect { received.add(it) }
        }

        authEvents.forEach { contentType ->
            received.clear()
            webSocketManager.parseTranscriptItemFromJson(authEventJson(contentType))

            assertEquals("One event expected for ${contentType.type}", 1, received.size)
            val payload = received.single()
            assertEquals(ChatEvent.Authentication, payload.chatEvent)
            val event = payload.eventObject!!
            assertEquals("auth-evt-1", event.id)
            assertEquals(contentType.type, event.contentType)
            assertEquals("{\"SessionId\":\"session-1\"}", event.text)
            assertEquals("SYSTEM", event.participant)
            assertEquals("2026-12-08T10:00:00.000Z", event.timeStamp)
        }
        job.cancel()
    }

    @Test
    fun `authentication events are added to the transcript`() = runTest {
        authEvents.forEach { contentType ->
            val item = webSocketManager.parseTranscriptItemFromJson(authEventJson(contentType)) as Event
            assertEquals("auth-evt-1", item.id)
            assertEquals(contentType.type, item.contentType)
            assertEquals("{\"SessionId\":\"session-1\"}", item.text)
        }
    }

    @Test
    fun `past-session authentication events are in the transcript but do not emit callbacks`() = runTest {
        val received = mutableListOf<ChatEventPayload>()
        val job = launch(UnconfinedTestDispatcher(testScheduler)) {
            webSocketManager.eventPublisher.collect { received.add(it) }
        }

        authEvents.forEach { contentType ->
            val item = webSocketManager.parseTranscriptItemFromJson(authEventJson(contentType, isFromPastSession = true))
            assertTrue(item is Event)
        }

        assertTrue(received.isEmpty())
        job.cancel()
    }

    @Test
    fun `isAuthenticationEvent matches only authentication content types`() {
        authEvents.forEach { assertTrue(ContentType.isAuthenticationEvent(it.type)) }
        assertFalse(ContentType.isAuthenticationEvent(ContentType.TRANSFER_FAILED.type))
        assertFalse(ContentType.isAuthenticationEvent("text/plain"))
        assertFalse(ContentType.isAuthenticationEvent(""))
    }
}
