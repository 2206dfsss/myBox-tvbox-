package com.github.mytv.box.remote

import com.github.mytv.box.remote.dlna.SsdpAdvertiser
import com.github.mytv.box.remote.dlna.Upnp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress
import java.net.MulticastSocket
import java.net.NetworkInterface
import java.net.SocketAddress
import java.net.SocketException

class SsdpAdvertiserTest {
    @Test
    fun `join failure is logged and leaves advertiser stopped`() {
        val socket = FailingMulticastSocket()
        val events = mutableListOf<Pair<String, Throwable?>>()
        val advertiser = SsdpAdvertiser(
            udn = "uuid:test",
            deviceType = Upnp.MEDIA_RENDERER,
            services = emptyList(),
            location = { "http://127.0.0.1/d.xml" },
            interfaceAddress = { null },
            logger = { message, error -> events += message to error },
            socketFactory = { socket },
        )

        advertiser.start()

        assertFalse(advertiser.isRunning)
        assertTrue(socket.isClosed)
        assertEquals(1, events.size)
        assertEquals("SSDP 启动失败", events.single().first)
        assertTrue(events.single().second is SocketException)
    }

    @Test
    fun `failed start can be retried`() {
        val sockets = mutableListOf<FailingMulticastSocket>()
        val advertiser = SsdpAdvertiser(
            udn = "uuid:test",
            deviceType = Upnp.MEDIA_RENDERER,
            services = emptyList(),
            location = { "http://127.0.0.1/d.xml" },
            interfaceAddress = { null },
            socketFactory = { FailingMulticastSocket().also(sockets::add) },
        )

        advertiser.start()
        advertiser.start()

        assertEquals(2, sockets.size)
        assertTrue(sockets.all { it.isClosed })
        assertFalse(advertiser.isRunning)
    }

    private class FailingMulticastSocket : MulticastSocket(null) {
        override fun bind(bindpoint: SocketAddress?) = Unit

        override fun joinGroup(group: SocketAddress?, interf: NetworkInterface?) {
            throw SocketException("setsockopt failed: ENODEV (No such device)")
        }

        @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
        override fun joinGroup(group: InetAddress?) {
            throw SocketException("setsockopt failed: ENODEV (No such device)")
        }
    }
}
