/* Copyright (C) 2026. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.dsheirer.module.decode.ip.mototrbo.ars;

import static org.junit.jupiter.api.Assertions.*;
import io.github.dsheirer.bits.CorrectedBinaryMessage;
import java.util.HexFormat;
import org.junit.jupiter.api.Test;

/**
 * Literal profile fixtures from Open25 Go main 25ec16b5ada6aefcf17ff34f19960bb3c06ba084,
 * internal/motorola/ars_test.go. Firmware/profile evidence, not qualification of every handset/revision.
 * Device 1234 and the credential-presence example are synthetic, non-private identities.
 */
class ARSProfileTest
{
    private static final String[] PROFILE = {"0009f02004313233340000", "0009f04004313233340000",
        "0007bf080467748580", "0002bf01", "00013f", "0002ff00", "000131"};

    @Test void initialAndRenewalKeepDeviceIdentityAndDistinctEvents()
    {
        DeviceRegistration initial = assertInstanceOf(DeviceRegistration.class, packet(PROFILE[0]).getHeader());
        DeviceRegistration renewal = assertInstanceOf(DeviceRegistration.class, packet(PROFILE[1]).getHeader());
        assertTrue(initial.isValid());
        assertTrue(initial.isInitialEvent());
        assertFalse(initial.isRefreshEvent());
        assertTrue(renewal.isValid());
        assertTrue(renewal.isRefreshEvent());
        assertFalse(renewal.isInitialEvent());
        assertEquals("1234", initial.getDevice().getValue());
        assertEquals(1, initial.getIdentifiers().size());
    }

    @Test void acknowledgementsKeepUnitsTimestampAndFailureSeparate()
    {
        RegistrationAcknowledgement ack = ack(PROFILE[2]);
        assertTrue(ack.isSuccessful());
        assertEquals(8, ack.getPayloadValue());
        assertEquals(240, ack.getRefreshMinutes());
        assertEquals(1735689600L, ack.getUnixTime());
        assertTrue(ack.toString().contains("2025-01-01T00:00:00Z"));
        assertEquals(30, ack(PROFILE[3]).getRefreshMinutes());
        RegistrationAcknowledgement plain = ack(PROFILE[4]);
        assertTrue(plain.isSuccessful());
        assertNull(plain.getRefreshMinutes(), "No extension does not invent a zero-minute refresh");
        RegistrationAcknowledgement negative = ack(PROFILE[5]);
        assertFalse(negative.isSuccessful());
        assertEquals(0, negative.getPayloadValue());
        assertNull(negative.getRefreshMinutes());
        assertTrue(negative.toString().contains("UNAUTHORIZED DEVICE"));
        RegistrationAcknowledgement extendedNegative = ack("0003ff8001");
        assertFalse(extendedNegative.isSuccessful());
        assertEquals(30, extendedNegative.getRefreshMinutes());
        assertInstanceOf(DeviceDeRegistration.class, packet(PROFILE[6]).getHeader());
    }

    @Test void everyLiteralTruncationAndInconsistentLengthRemainSafe()
    {
        for(String hex: PROFILE)
        {
            byte[] bytes = HexFormat.of().parseHex(hex);
            for(int length = 0; length < bytes.length; length++)
            {
                ARSPacket truncated = packet(hex.substring(0, length * 2));
                assertFalse(truncated.getHeader().isValid(), hex + " length " + length);
                assertDoesNotThrow(truncated::toString);
                assertTrue(truncated.getIdentifiers().isEmpty());
            }
        }
        for(String hex: new String[]{"0003bf0180", "0002bf81", "0003ff8080", "0009f0200431323334000000",
            "0009f02004313233340001", "0002bf"})
        {
            assertFalse(packet(hex).getHeader().isValid(), hex);
            assertDoesNotThrow(packet(hex)::toString);
        }
    }

    @Test void embeddedPayloadUsesItsActualOffset()
    {
        var message = CorrectedBinaryMessage.loadHex(("000000" + PROFILE[0]).toUpperCase(java.util.Locale.ROOT));
        var header = assertInstanceOf(DeviceRegistration.class, new ARSPacket(message, 24).getHeader());
        assertTrue(header.isValid());
        assertEquals("1234", header.getDevice().getValue());
    }

    @Test void userAndPasswordContentsNeverBecomeTextOrIdentifiers()
    {
        for(String hex: new String[]{"000ff02004313233340375737203707764", "000e3504313233340375737203707764"})
        {
            ARSPacket packet = packet(hex);
            assertTrue(packet.getHeader().isValid());
            assertTrue(packet.toString().contains("CREDENTIALS PRESENT (REDACTED)"));
            assertFalse(packet.toString().contains("usr"));
            assertFalse(packet.toString().contains("pwd"));
            assertEquals(1, packet.getIdentifiers().size());
            assertEquals("1234", packet.getIdentifiers().getFirst().getValue());
        }
        ARSPacket unsupported = packet("000f3204313233340375737203707764");
        assertFalse(unsupported.toString().contains("757372"));
        assertFalse(unsupported.toString().contains("usr"));
        assertTrue(unsupported.getIdentifiers().isEmpty());
    }

    private static ARSPacket packet(String hex) { return new ARSPacket(CorrectedBinaryMessage.loadHex(hex.toUpperCase(java.util.Locale.ROOT)), 0); }
    private static RegistrationAcknowledgement ack(String hex)
    {
        RegistrationAcknowledgement ack = assertInstanceOf(RegistrationAcknowledgement.class, packet(hex).getHeader());
        assertTrue(ack.isValid(), hex);
        return ack;
    }
}
