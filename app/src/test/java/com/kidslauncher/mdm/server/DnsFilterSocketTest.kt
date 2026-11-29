package com.kidslauncher.mdm.server

import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class DnsFilterSocketTest {
    @Test fun protectReceivesBoundSocketBeforeUpstreamConnect() {
        ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { upstream ->
            Socket().use { client ->
                var protectedPort = -1
                DnsFilterEngine.connectProtected(client, upstream.localSocketAddress as InetSocketAddress) {
                    assertTrue(it.isBound)
                    assertFalse(it.isConnected)
                    protectedPort = it.localPort
                    true
                }
                upstream.soTimeout = 1000
                upstream.accept().use { peer -> assertEquals(protectedPort, peer.port) }
            }
        }
    }

    @Test fun refusedProtectionNeverConnectsUnprotected() {
        Socket().use { client ->
            val error = assertThrows(IOException::class.java) {
                DnsFilterEngine.connectProtected(client, InetSocketAddress(InetAddress.getLoopbackAddress(), 853)) { false }
            }
            assertEquals("VPN refused to protect upstream DNS socket", error.message)
            assertFalse(client.isConnected)
        }
    }
}
