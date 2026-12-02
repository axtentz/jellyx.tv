package dev.jdtech.jellyfin.session

import dev.jdtech.jellyfin.api.JellyfinApi
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.spyk
import io.mockk.verify
import java.net.ProtocolException
import java.util.UUID
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.jellyfin.sdk.api.client.ApiClient
import org.jellyfin.sdk.api.client.exception.InvalidStatusException
import org.jellyfin.sdk.api.sockets.SocketApi
import org.jellyfin.sdk.api.sockets.SocketApiState
import org.jellyfin.sdk.model.api.GeneralCommand
import org.jellyfin.sdk.model.api.GeneralCommandMessage
import org.jellyfin.sdk.model.api.GeneralCommandType
import org.jellyfin.sdk.model.api.PlaystateCommand
import org.jellyfin.sdk.model.api.PlaystateMessage
import org.jellyfin.sdk.model.api.PlaystateRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SessionEventManagerTest {

    private val jellyfinApi = mockk<JellyfinApi>(relaxed = true)
    private val manager = SessionEventManager(jellyfinApi)

    @Test
    fun `GeneralCommandMessage DISPLAY_MESSAGE parses header, text, and concurrent flag`() {
        val msg =
            GeneralCommandMessage(
                data =
                    GeneralCommand(
                        name = GeneralCommandType.DISPLAY_MESSAGE,
                        controllingUserId = UUID.randomUUID(),
                        arguments =
                            mapOf(
                                "Header" to "Límite de pantallas",
                                "Text" to "Solo 1 pantalla simultánea permitida.",
                                "TimeoutMs" to "8000",
                            ),
                    ),
                messageId = UUID.randomUUID(),
            )

        val event = manager.handleSocketMessage(msg)

        assertTrue(event is SessionAlertEvent.DisplayMessage)
        val display = event as SessionAlertEvent.DisplayMessage
        assertEquals("Límite de pantallas", display.header)
        assertEquals("Solo 1 pantalla simultánea permitida.", display.text)
        assertEquals(8000L, display.timeoutMs)
        assertTrue(display.isConcurrentStreamBlock)
    }

    @Test
    fun `PlaystateMessage STOP maps to ForceStopPlayback`() {
        val msg =
            PlaystateMessage(
                data =
                    PlaystateRequest(
                        command = PlaystateCommand.STOP,
                        seekPositionTicks = null,
                        controllingUserId = null,
                    ),
                messageId = UUID.randomUUID(),
            )

        val event = manager.handleSocketMessage(msg)

        assertEquals(SessionAlertEvent.ForceStopPlayback, event)
    }

    @Test
    fun `GeneralCommandMessage DISPLAY_MESSAGE detects strike and exceso keywords as concurrent block`() {
        val msg =
            GeneralCommandMessage(
                data =
                    GeneralCommand(
                        name = GeneralCommandType.DISPLAY_MESSAGE,
                        controllingUserId = UUID.randomUUID(),
                        arguments =
                            mapOf(
                                "Header" to "Advertencia · Strike 1",
                                "Text" to "Exceso de reproducciones activas en tu cuenta.",
                            ),
                    ),
                messageId = UUID.randomUUID(),
            )

        val event = manager.handleSocketMessage(msg) as SessionAlertEvent.DisplayMessage
        assertTrue(event.isConcurrentStreamBlock)
    }

    @Test
    fun `emitSessionRevoked delivers SessionRevoked event`() = runTest {
        val deferred = async(start = CoroutineStart.UNDISPATCHED) { manager.events.first() }
        manager.emitSessionRevoked("Token inválido")
        val first = deferred.await()
        assertTrue(first is SessionAlertEvent.SessionRevoked)
        assertEquals("Token inválido", (first as SessionAlertEvent.SessionRevoked).reason)
    }

    @Test
    fun `SocketApiState Disconnected with 401 InvalidStatusException stops listening and emits SessionRevoked`() =
        runTest {
            val stateFlow = MutableStateFlow<SocketApiState>(SocketApiState.Connecting)
            val webSocket = mockk<SocketApi>(relaxed = true)
            val apiClient = mockk<ApiClient>(relaxed = true)
            every { jellyfinApi.api } returns apiClient
            every { apiClient.accessToken } returns "valid-token"
            every { apiClient.webSocket } returns webSocket
            every { webSocket.state } returns stateFlow
            coEvery { webSocket.subscribeAll() } returns flow { awaitCancellation() }

            val spiedManager = spyk(SessionEventManager(jellyfinApi))
            val eventDeferred =
                async(start = CoroutineStart.UNDISPATCHED) { spiedManager.events.first() }

            spiedManager.startListening()
            stateFlow.value = SocketApiState.Disconnected(InvalidStatusException(401))

            val event = withContext(Dispatchers.Default) { withTimeout(5_000) { eventDeferred.await() } }
            assertTrue(event is SessionAlertEvent.SessionRevoked)
            verify(timeout = 2_000) { spiedManager.stopListening() }
        }

    @Test
    fun `SocketApiState Disconnected with 403 ProtocolException stops listening and emits SessionRevoked`() =
        runTest {
            val stateFlow = MutableStateFlow<SocketApiState>(SocketApiState.Connecting)
            val webSocket = mockk<SocketApi>(relaxed = true)
            val apiClient = mockk<ApiClient>(relaxed = true)
            every { jellyfinApi.api } returns apiClient
            every { apiClient.accessToken } returns "valid-token"
            every { apiClient.webSocket } returns webSocket
            every { webSocket.state } returns stateFlow
            coEvery { webSocket.subscribeAll() } returns flow { awaitCancellation() }

            val spiedManager = spyk(SessionEventManager(jellyfinApi))
            val eventDeferred =
                async(start = CoroutineStart.UNDISPATCHED) { spiedManager.events.first() }

            spiedManager.startListening()
            stateFlow.value =
                SocketApiState.Disconnected(
                    ProtocolException("Expected HTTP 101 response but was '403 Forbidden'")
                )

            val event = withContext(Dispatchers.Default) { withTimeout(5_000) { eventDeferred.await() } }
            assertTrue(event is SessionAlertEvent.SessionRevoked)
            verify(timeout = 2_000) { spiedManager.stopListening() }
        }

    @Test
    fun `isUnauthorizedError matches 401 and 403 only on word boundaries`() {
        assertTrue(manager.isUnauthorizedError(RuntimeException("HTTP 401 from server")))
        assertTrue(manager.isUnauthorizedError(RuntimeException("status=403")))
        assertTrue(manager.isUnauthorizedError(RuntimeException("401")))
        assertTrue(manager.isUnauthorizedError(InvalidStatusException(401)))
        assertTrue(manager.isUnauthorizedError(InvalidStatusException(403)))
        assertTrue(manager.isUnauthorizedError(RuntimeException("Unauthorized access")))
        assertTrue(manager.isUnauthorizedError(RuntimeException("Forbidden resource")))
        assertTrue(manager.isUnauthorizedError(RuntimeException("Invalid token supplied")))

        assertFalse(manager.isUnauthorizedError(RuntimeException("Failed connecting on port 4030")))
        assertFalse(manager.isUnauthorizedError(RuntimeException("Cannot load item a401b")))
        assertFalse(manager.isUnauthorizedError(RuntimeException("error code 14012")))
        assertFalse(manager.isUnauthorizedError(InvalidStatusException(500)))
        assertFalse(manager.isUnauthorizedError(null))
    }

    @Test
    fun `playerForeground flag toggles cleanly`() {
        assertFalse(manager.isPlayerForeground())
        manager.setPlayerForeground(true)
        assertTrue(manager.isPlayerForeground())
        manager.setPlayerForeground(false)
        assertFalse(manager.isPlayerForeground())
    }
}
