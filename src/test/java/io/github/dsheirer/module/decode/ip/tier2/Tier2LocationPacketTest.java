/* Copyright (C) 2026 Dennis Sheirer. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.dsheirer.module.decode.ip.tier2;

import static org.junit.jupiter.api.Assertions.*;
import io.github.dsheirer.bits.CorrectedBinaryMessage;
import io.github.dsheirer.module.decode.ip.PacketMessageFactory;
import io.github.dsheirer.module.decode.ip.UnknownPacket;
import io.github.dsheirer.module.decode.ip.udp.UDPPort;
import org.junit.jupiter.api.Test;

class Tier2LocationPacketTest
{
    private static final String REPORT = "A00050035235416204B1C097ABD049";
    @Test void publicApxPointReportsUseExistingUdpPayloadPath()
    {
        var report = parse(REPORT);
        assertTrue(report.getHeader().isValid());
        assertEquals("523541", report.getTransactionIdentity());
        assertEquals(37.625, report.getLocation().getLatitude());
        assertEquals(-122.375, report.getLocation().getLongitude());
        var alternate = parse("A0005003523541622180A2A349");
        assertTrue(alternate.getHeader().isValid());
        assertEquals(-12.5, alternate.getLocation().getLatitude());
        assertEquals(42.25, alternate.getLocation().getLongitude());
        var carry = parse("A00050035235416204A007A009");
        assertEquals(37, carry.getLocation().getLatitude());
        assertEquals(122, carry.getLocation().getLongitude());
        assertInstanceOf(Tier2LocationPacket.class, PacketMessageFactory.createUDPPayload(
            UDPPort.createFrom(4001), UDPPort.createTo(49198), CorrectedBinaryMessage.loadHex(REPORT), 0));
    }

    @Test void everyTruncationAndUnknownGrammarRemainsUnknown()
    {
        for(int end = 0; end < REPORT.length(); end += 2)
        {
            var message = end == 0 ? new CorrectedBinaryMessage(0) : CorrectedBinaryMessage.loadHex(REPORT.substring(0, end));
            assertFalse(new Tier2LocationPacket(message, 0).getHeader().isValid(), "length " + end / 2);
            assertInstanceOf(UnknownPacket.class, PacketMessageFactory.createUDPPayload(
                UDPPort.createFrom(4001), UDPPort.createTo(49198), message, 0));
        }
        for(String changed : new String[]{"A001" + REPORT.substring(4), "A00040" + REPORT.substring(6), REPORT + "00"})
            assertFalse(parse(changed).getHeader().isValid(), changed);
    }
    private static Tier2LocationPacket parse(String hex) { return new Tier2LocationPacket(CorrectedBinaryMessage.loadHex(hex), 0); }
}
