package com.limelight;

import com.limelight.nvstream.NetworkClassifier;
import com.limelight.nvstream.http.ComputerDetails;

import org.junit.Test;

import java.net.InetAddress;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

public class NetworkClassifierTest {
    @Test
    public void detectsTailscaleCgnatRange() throws Exception {
        assertTrue(NetworkClassifier.isTailscaleCgnatAddress(InetAddress.getByName("100.70.89.46")));
        assertTrue(NetworkClassifier.isTailscaleCgnatAddress(InetAddress.getByName("100.64.0.1")));
        assertTrue(NetworkClassifier.isTailscaleCgnatAddress(InetAddress.getByName("100.127.255.254")));
        assertFalse(NetworkClassifier.isTailscaleCgnatAddress(InetAddress.getByName("100.63.255.254")));
        assertFalse(NetworkClassifier.isTailscaleCgnatAddress(InetAddress.getByName("100.128.0.1")));
        assertFalse(NetworkClassifier.isTailscaleCgnatAddress(InetAddress.getByName("192.168.1.9")));
        assertFalse(NetworkClassifier.isTailscaleCgnatAddress((InetAddress) null));
    }

    @Test
    public void detectsPrivateLanIps() {
        assertTrue(NetworkClassifier.isLanPrivateAddress("192.168.1.9"));
        assertTrue(NetworkClassifier.isLanPrivateAddress("10.0.0.5"));
        assertTrue(NetworkClassifier.isLanPrivateAddress("172.16.0.1"));
        assertTrue(NetworkClassifier.isLanPrivateAddress("172.31.255.254"));
        assertFalse(NetworkClassifier.isLanPrivateAddress("172.32.0.1"));
        assertFalse(NetworkClassifier.isLanPrivateAddress("100.70.89.46"));
        assertFalse(NetworkClassifier.isLanPrivateAddress(""));
        assertFalse(NetworkClassifier.isLanPrivateAddress(null));
    }

    @Test
    public void promotesLanOverTailscaleWithoutLosingTailscaleRemote() {
        ComputerDetails existing = new ComputerDetails();
        existing.localAddress = new ComputerDetails.AddressTuple("100.70.89.46", 47989);

        ComputerDetails discovered = new ComputerDetails();
        discovered.localAddress = new ComputerDetails.AddressTuple("192.168.1.9", 47989);

        NetworkClassifier.promoteLanOverTailscale(existing, discovered);

        assertNotNull(existing.localAddress);
        assertEquals("192.168.1.9", existing.localAddress.address);
        assertNotNull(existing.remoteAddress);
        assertEquals("100.70.89.46", existing.remoteAddress.address);
    }
}
