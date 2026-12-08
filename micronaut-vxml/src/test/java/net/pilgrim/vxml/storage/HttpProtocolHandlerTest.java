package net.pilgrim.vxml.storage;

import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.InetAddress;
import java.net.URI;

import static org.junit.jupiter.api.Assertions.*;

class HttpProtocolHandlerTest {

    @Test
    void testSsrfBlocking() {
        HttpProtocolHandler handler = new HttpProtocolHandler();
        
        // Loopback and metadata IPs should throw SecurityException
        assertThrows(SecurityException.class, () -> handler.read(URI.create("http://127.0.0.1/audio.wav")));
        assertThrows(SecurityException.class, () -> handler.read(URI.create("http://169.254.169.254/latest/meta-data/")));
        assertThrows(SecurityException.class, () -> handler.read(URI.create("http://[::1]/audio.wav")));
    }

    @Test
    void testNetworkAddressGuardRestrictedIps() throws Exception {
        assertTrue(NetworkAddressGuard.isRestrictedIp(InetAddress.getByName("127.0.0.1")));
        assertTrue(NetworkAddressGuard.isRestrictedIp(InetAddress.getByName("100.64.0.1")));
        assertTrue(NetworkAddressGuard.isRestrictedIp(InetAddress.getByName("::ffff:127.0.0.1")));
        assertTrue(NetworkAddressGuard.isRestrictedIp(InetAddress.getByName("fc00::1")));

        assertFalse(NetworkAddressGuard.isRestrictedIp(InetAddress.getByName("8.8.8.8")));
    }

    @Test
    void testReadBounded() throws Exception {
        ByteArrayInputStream bais2 = new ByteArrayInputStream(new byte[1024]);
        assertThrows(IOException.class, () -> HttpProtocolHandler.readBounded(bais2, 512));

        ByteArrayInputStream bais3 = new ByteArrayInputStream(new byte[100]);
        byte[] exact = HttpProtocolHandler.readBounded(bais3, 512);
        assertEquals(100, exact.length);
    }
}
