package com.kidslauncher.mdm.server

import java.net.InetAddress
import java.net.UnknownHostException
import okhttp3.Dns
import org.junit.Assert.assertEquals
import org.junit.Test

class ManagementDnsTest {
    private val address = listOf(InetAddress.getByAddress(byteArrayOf(192.toByte(), 0, 2, 1)))
    private val unavailable = object : Dns {
        override fun lookup(hostname: String): List<InetAddress> = throw UnknownHostException()
    }

    @Test fun managementOriginResolvesEvenWhenFilterDnsIsUnavailable() {
        val dns = ManagementDns("mdm.example", unavailable) { address }
        assertEquals(address, dns.lookup("mdm.example"))
    }

    @Test fun otherHostsAndTailnetNamesDoNotUseManagementException() {
        val system = object : Dns {
            override fun lookup(hostname: String) = address
        }
        for ((origin, lookup) in listOf("mdm.example" to "other.example", "device.ts.net" to "device.ts.net")) {
            val dns = ManagementDns(origin, system) { error("unexpected uplink lookup: $it") }
            assertEquals(address, dns.lookup(lookup))
        }
    }

    @Test fun ordinarySetupAndNetworkHandoffCanStillUseSystemDns() {
        val system = object : Dns {
            override fun lookup(hostname: String) = address
        }
        assertEquals(address, ManagementDns("mdm.example", system) { null }.lookup("mdm.example"))
        assertEquals(address, ManagementDns("mdm.example", system) { throw UnknownHostException() }.lookup("mdm.example"))
    }
}
