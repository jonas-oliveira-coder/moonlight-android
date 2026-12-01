package com.limelight;

import com.limelight.computers.UsbTunnelManager;

import org.junit.Test;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

public class UsbTunnelManagerTest {
    @Test
    public void encodeAndDecodeUdpFrame_roundTripsPayload() {
        byte[] payload = new byte[] {(byte) 0xAA, (byte) 0xBB, (byte) 0xCC};
        byte[] framed = UsbTunnelManager.encodeUdpFrame(47998, payload, 0, payload.length);

        assertEquals(7, framed.length);
        UsbTunnelManager.UdpFrame decoded = UsbTunnelManager.decodeUdpFrame(framed);
        assertNotNull(decoded);
        assertEquals(47998, decoded.channelId);
        assertArrayEquals(payload, decoded.payload);
    }

    @Test
    public void decodeUdpFrame_rejectsTruncatedFrames() {
        assertNull(UsbTunnelManager.decodeUdpFrame(null));
        assertNull(UsbTunnelManager.decodeUdpFrame(new byte[] {0x01, 0x02, 0x03}));
        // Header claims 5 bytes, only 2 present
        assertNull(UsbTunnelManager.decodeUdpFrame(new byte[] {(byte) 0xBB, 0x7E, 0x00, 0x05, 0x01, 0x02}));
    }

    @Test
    public void isUsbTetheringInterfaceName_matchesExpectedPrefixes() {
        assertTrue(UsbTunnelManager.isUsbTetheringInterfaceName("usb0"));
        assertTrue(UsbTunnelManager.isUsbTetheringInterfaceName("rndis0"));
        assertTrue(UsbTunnelManager.isUsbTetheringInterfaceName("ncm0"));
        assertFalse(UsbTunnelManager.isUsbTetheringInterfaceName("wlan0"));
        assertFalse(UsbTunnelManager.isUsbTetheringInterfaceName("lo"));
        assertFalse(UsbTunnelManager.isUsbTetheringInterfaceName(null));
    }
}
