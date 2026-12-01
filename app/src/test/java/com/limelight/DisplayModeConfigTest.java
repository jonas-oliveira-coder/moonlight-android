package com.limelight;

import android.content.pm.ActivityInfo;

import com.limelight.nvstream.NvConnection;
import com.limelight.nvstream.http.ComputerDetails;
import com.limelight.nvstream.http.NvHTTP;

import org.junit.Test;

import java.io.IOException;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class DisplayModeConfigTest {
    @Test
    public void buildLaunchQuery_includesDisplayModeAndTargetSession() {
        String q = NvHTTP.appendDisplayModeParams("appid=1", "join_session", "42");
        assertTrue(q.contains("displayMode=join_session"));
        assertTrue(q.contains("targetSessionId=42"));
    }

    @Test
    public void buildLaunchQuery_omitsEmptyParams() {
        String q = NvHTTP.appendDisplayModeParams("appid=1", null, "");
        assertEquals("appid=1", q);
        assertFalse(q.contains("displayMode"));
        assertFalse(q.contains("targetSessionId"));
    }

    @Test
    public void parseActiveSessions_extractsSessionAttributes() throws Exception {
        String xml = "<root status_code=\"200\"><ActiveSessions>" +
                "<Session id=\"42\" clientName=\"Pixel 8\" displayMode=\"extend_virtual\" outputName=\"VDD-1\"/>" +
                "<Session id=\"99\" clientName=\"Tab\" displayMode=\"mirror_pc\" outputName=\"DP-1\"/>" +
                "</ActiveSessions></root>";
        List<ComputerDetails.ActiveSession> sessions = NvHTTP.parseActiveSessions(xml);
        assertEquals(2, sessions.size());
        assertEquals("42", sessions.get(0).id);
        assertEquals("Pixel 8", sessions.get(0).clientName);
        assertEquals("extend_virtual", sessions.get(0).displayMode);
        assertEquals("VDD-1", sessions.get(0).outputName);
        assertEquals("99", sessions.get(1).id);
    }

    @Test
    public void parseActiveSessions_returnsEmptyWhenAbsent() throws Exception {
        String xml = "<root status_code=\"200\"><hostname>PC</hostname></root>";
        List<ComputerDetails.ActiveSession> sessions = NvHTTP.parseActiveSessions(xml);
        assertTrue(sessions.isEmpty());
    }

    @Test(expected = IOException.class)
    public void parseActiveSessions_rejectsDoctypeXxe() throws Exception {
        String xml = "<?xml version=\"1.0\"?><!DOCTYPE root [<!ENTITY xxe SYSTEM \"file:///etc/passwd\">]>" +
                "<root><ActiveSessions><Session id=\"1\" clientName=\"&xxe;\"/></ActiveSessions></root>";
        NvHTTP.parseActiveSessions(xml);
    }

    @Test
    public void shouldLaunchNewSession_checksDisplayMode() {
        assertTrue(NvConnection.shouldLaunchNewSession("mirror_pc"));
        assertTrue(NvConnection.shouldLaunchNewSession("extend_virtual"));
        assertTrue(NvConnection.shouldLaunchNewSession("device_only"));
        assertFalse(NvConnection.shouldLaunchNewSession("join_session"));
        assertFalse(NvConnection.shouldLaunchNewSession(""));
        assertFalse(NvConnection.shouldLaunchNewSession(null));
    }

    @Test
    public void getPreferredOrientation_allowsPortraitForPortraitStreams() {
        assertEquals(
                ActivityInfo.SCREEN_ORIENTATION_USER_PORTRAIT,
                Game.getPreferredOrientation(false, false, 1080, 2400)
        );
        assertEquals(
                ActivityInfo.SCREEN_ORIENTATION_USER_PORTRAIT,
                Game.getPreferredOrientation(true, true, 1080, 2400)
        );
        assertEquals(
                ActivityInfo.SCREEN_ORIENTATION_USER_LANDSCAPE,
                Game.getPreferredOrientation(false, false, 1920, 1080)
        );
        assertEquals(
                ActivityInfo.SCREEN_ORIENTATION_FULL_USER,
                Game.getPreferredOrientation(false, false, 1080, 1080)
        );
    }

    @Test
    public void resolveOrientationDimensions_swapsInPortraitExceptMirrorPc() {
        int[] extendPortrait = Game.resolveOrientationDimensions(1280, 800, true, "extend_virtual");
        assertEquals(800, extendPortrait[0]);
        assertEquals(1280, extendPortrait[1]);

        int[] deviceOnlyPortrait = Game.resolveOrientationDimensions(1280, 800, true, "device_only");
        assertEquals(800, deviceOnlyPortrait[0]);
        assertEquals(1280, deviceOnlyPortrait[1]);

        int[] mirrorPortrait = Game.resolveOrientationDimensions(1280, 800, true, "mirror_pc");
        assertEquals(1280, mirrorPortrait[0]);
        assertEquals(800, mirrorPortrait[1]);

        int[] extendLandscape = Game.resolveOrientationDimensions(1280, 800, false, "extend_virtual");
        assertEquals(1280, extendLandscape[0]);
        assertEquals(800, extendLandscape[1]);
    }
}
