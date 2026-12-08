package net.pilgrim.vxml.storage;

import java.net.InetAddress;
import java.net.UnknownHostException;

public final class NetworkAddressGuard {

    private NetworkAddressGuard() {}

    public static void assertPublicHost(String host) {
        if (host == null || host.isBlank()) {
            throw new SecurityException("SSRF blocked: host is blank or null");
        }
        try {
            InetAddress[] addrs = InetAddress.getAllByName(host);
            for (InetAddress addr : addrs) {
                if (isRestrictedIp(addr)) {
                    throw new SecurityException("SSRF blocked: host '" + host + "' resolves to restricted address: " + addr.getHostAddress());
                }
            }
        } catch (UnknownHostException e) {
            throw new SecurityException("SSRF blocked: failed to resolve host '" + host + "'", e);
        }
    }

    public static boolean isRestrictedIp(InetAddress addr) {
        if (addr.isLoopbackAddress() || addr.isAnyLocalAddress() || addr.isLinkLocalAddress() || addr.isSiteLocalAddress() || addr.isMulticastAddress()) {
            return true;
        }

        byte[] bytes = addr.getAddress();
        if (bytes.length == 4) {
            int b0 = bytes[0] & 0xFF;
            int b1 = bytes[1] & 0xFF;

            // 0.0.0.0/8
            if (b0 == 0) return true;
            // 10.0.0.0/8
            if (b0 == 10) return true;
            // 100.64.0.0/10 (CGNAT 100.64.0.0 - 100.127.255.255)
            if (b0 == 100 && (b1 & 0xC0) == 64) return true;
            // 127.0.0.0/8
            if (b0 == 127) return true;
            // 169.254.0.0/16
            if (b0 == 169 && b1 == 254) return true;
            // 172.16.0.0/12 (172.16.0.0 - 172.31.255.255)
            if (b0 == 172 && (b1 & 0xF0) == 16) return true;
            // 192.168.0.0/16
            if (b0 == 192 && b1 == 168) return true;
            // 255.0.0.0/8
            if (b0 == 255) return true;
        } else if (bytes.length == 16) {
            // Check IPv4-mapped IPv6 ::ffff:x.x.x.x
            if (isIpv4Mapped(bytes)) {
                byte[] ipv4 = new byte[4];
                System.arraycopy(bytes, 12, ipv4, 0, 4);
                try {
                    return isRestrictedIp(InetAddress.getByAddress(ipv4));
                } catch (UnknownHostException e) {
                    return true;
                }
            }

            // fc00::/7 (Unique local address)
            int b0 = bytes[0] & 0xFF;
            if ((b0 & 0xFE) == 0xFC) return true;

            // fe80::/10 (Link-local address)
            if (b0 == 0xFE && (bytes[1] & 0xC0) == 0x80) return true;
        }

        return false;
    }

    private static boolean isIpv4Mapped(byte[] bytes) {
        for (int i = 0; i < 10; i++) {
            if (bytes[i] != 0) return false;
        }
        return (bytes[10] & 0xFF) == 0xFF && (bytes[11] & 0xFF) == 0xFF;
    }
}
