package dev.mibot.runtime.remote

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.assertNotNull
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class RemoteWebRtcHubDeviceTest {
    @Test fun oneViewerPeerCreationFailurePreservesSharedMediaUntilLastPeerCloses() {
        var attempts = 0
        val hub = RemoteWebRtcHub(InstrumentationRegistry.getInstrumentation().targetContext, peerConnectionCreator = { factory, config, observer ->
            if (++attempts == 1) factory.createPeerConnection(config, observer) else null
        })
        try {
            hub.acceptOffer("viewer-a", OFFER) { _, _ -> }
            assertTrue(hub.hasPeer("viewer-a"))
            assertNotNull(sharedVideoSource(hub))

            hub.acceptOffer("viewer-b", OFFER) { _, _ -> }
            assertTrue("failed viewer must not evict the active peer", hub.hasPeer("viewer-a"))
            assertNotNull("failed viewer must not dispose the shared frame source", sharedVideoSource(hub))
        } finally {
            hub.closePeer("viewer-a")
            assertNull("shared media is released when the last viewer closes", sharedVideoSource(hub))
            hub.closeAll()
        }
    }

    @Test fun failedFirstPeerReleasesIdleSharedMedia() {
        val hub = RemoteWebRtcHub(InstrumentationRegistry.getInstrumentation().targetContext, peerConnectionCreator = { _, _, _ -> null })
        try {
            hub.acceptOffer("viewer-a", OFFER) { _, _ -> }
            assertTrue(!hub.hasViewers())
            assertNull("failed offer with no viewers must release the source", sharedVideoSource(hub))
        } finally {
            hub.closeAll()
        }
    }

    private fun sharedVideoSource(hub: RemoteWebRtcHub) = RemoteWebRtcHub::class.java
        .getDeclaredField("videoSource").apply { isAccessible = true }.get(hub)

    private companion object {
        const val OFFER = "v=0\r\no=- 1 1 IN IP4 127.0.0.1\r\ns=-\r\nt=0 0\r\n"
    }
}
