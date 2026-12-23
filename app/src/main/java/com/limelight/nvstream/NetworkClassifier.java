package com.limelight.nvstream;

import com.limelight.nvstream.http.ComputerDetails;

import java.net.Inet4Address;
import java.net.InetAddress;

public final class NetworkClassifier {
    private NetworkClassifier() {}

    /**
     * Returns true if address falls in RFC 6598 CGNAT (100.64.0.0/10), used by Tailscale.
     */
    public static boolean isTailscaleCgnatAddress(InetAddress address) {
        if (!(address instanceof Inet4Address)) {
            return false;
        }
        byte[] bytes = address.getAddress();
        int b0 = bytes[0] & 0xFF;
        int b1 = bytes[1] & 0xFF;
        return b0 == 100 && (b1 & 0xC0) == 64;
    }

    public static boolean isTailscaleCgnatAddress(String host) {
        int[] octets = parseIpv4Octets(host);
        if (octets == null) {
            return false;
        }
        return octets[0] == 100 && (octets[1] & 0xC0) == 64;
    }

    public static boolean isLanPrivateAddress(String host) {
        int[] octets = parseIpv4Octets(host);
        if (octets == null) {
            return false;
        }
        if (octets[0] == 10) {
            return true;
        }
        if (octets[0] == 172 && octets[1] >= 16 && octets[1] <= 31) {
            return true;
        }
        return octets[0] == 192 && octets[1] == 168;
    }

    /**
     * When mDNS discovers a real LAN IP for a PC whose localAddress was previously set to a
     * Tailscale CGNAT IP, preserve the Tailscale IP in remoteAddress and promote the LAN IP.
     */
    public static void promoteLanOverTailscale(ComputerDetails target, ComputerDetails incoming) {
        if (target == null || incoming == null || incoming.localAddress == null || target.localAddress == null) {
            return;
        }
        if (isTailscaleCgnatAddress(target.localAddress.address) && isLanPrivateAddress(incoming.localAddress.address)) {
            if (target.remoteAddress == null) {
                target.remoteAddress = target.localAddress;
            }
            target.localAddress = incoming.localAddress;
        }
    }

    private static int[] parseIpv4Octets(String host) {
        if (host == null || host.isEmpty()) {
            return null;
        }
        String[] parts = host.split("\\.", -1);
        if (parts.length != 4) {
            return null;
        }
        int[] octets = new int[4];
        for (int i = 0; i < 4; i++) {
            if (parts[i].isEmpty() || parts[i].length() > 3) {
                return null;
            }
            int val = 0;
            for (int j = 0; j < parts[i].length(); j++) {
                char c = parts[i].charAt(j);
                if (c < '0' || c > '9') {
                    return null;
                }
                val = val * 10 + (c - '0');
            }
            if (val > 255) {
                return null;
            }
            octets[i] = val;
        }
        return octets;
    }
}
