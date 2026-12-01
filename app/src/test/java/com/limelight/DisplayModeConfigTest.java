package com.limelight;

import com.limelight.nvstream.http.ComputerDetails;
import com.limelight.nvstream.http.NvHTTP;

import org.junit.Test;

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
}
