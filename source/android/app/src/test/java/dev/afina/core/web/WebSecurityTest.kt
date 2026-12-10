package dev.afina.core.web

import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress

class WebSecurityTest {
    @Test fun privateAndMetadataAddressesAreBlocked() {
        assertTrue(AddressPolicy.blocked(InetAddress.getByName("127.0.0.1")))
        assertTrue(AddressPolicy.blocked(InetAddress.getByName("10.1.2.3")))
        assertTrue(AddressPolicy.blocked(InetAddress.getByName("169.254.169.254")))
        assertTrue(AddressPolicy.blocked(InetAddress.getByName("192.168.1.1")))
        assertTrue(AddressPolicy.blocked(InetAddress.getByName("::1")))
        assertFalse(AddressPolicy.blocked(InetAddress.getByName("1.1.1.1")))
        assertFalse(AddressPolicy.blocked(InetAddress.getByName("2606:4700:4700::1111")))
    }

    @Test fun localhostAndPrivateResolutionRejectedByDefault() {
        assertThrows(WebFetchException::class.java) { AddressPolicy.resolve("localhost", false) }
        assertThrows(WebFetchException::class.java) { AddressPolicy.resolve("127.0.0.1", false) }
        assertThrows(WebFetchException::class.java) { AddressPolicy.resolve("10.0.0.7", false) }
    }
}
