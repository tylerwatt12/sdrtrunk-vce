/* Copyright (C) 2026. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.dsheirer.module.decode.p25.phase1.message.pdu;

import static org.junit.jupiter.api.Assertions.*;
import io.github.dsheirer.bits.BinaryMessage;
import io.github.dsheirer.bits.CorrectedBinaryMessage;
import io.github.dsheirer.bits.IntField;
import io.github.dsheirer.module.decode.p25.phase1.message.pdu.block.DataBlock;
import io.github.dsheirer.module.decode.p25.phase1.message.pdu.packet.PacketHeader;
import io.github.dsheirer.module.log.EventLogger;
import io.github.dsheirer.module.log.MessageEventLogger;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class KeyManagementDiagnosticPrivacyTest
{
    @TempDir Path directory;
    // Opaque synthetic sentinel, deliberately not an actual key or captured KMM transaction.
    private static final String SENTINEL = "0C0005AABBCCDDEE";

    @Test void clearAndProtectedUnknownBodiesAreRedactedForBothPacketFormatsAndDirections()
    {
        for(int format: new int[]{21, 22})
            for(int sap: new int[]{40, 41})
                for(boolean outbound: new boolean[]{false, true})
                {
                    PDUSequence sequence = sequence(format, sap, outbound, true, true, true);
                    assertTrue(sequence.isValid());
                    var message = PDUMessageFactory.create(sequence, 0x293, 1000);
                    assertInstanceOf(PDUSequenceMessage.class, message);
                    assertTrue(message.isValid());
                    assertSafe(message.toString());
                    assertSafe(sequence.toString());
                }
    }

    @Test void invalidHeaderInvalidBlockAndIncompleteSequencesCannotExposeTheFallbackBody()
    {
        for(PDUSequence sequence: new PDUSequence[]{sequence(22, 40, true, false, true, true),
            sequence(22, 41, true, true, false, true), sequence(21, 40, false, true, true, false)})
        {
            assertFalse(sequence.isValid());
            var message = PDUMessageFactory.create(sequence, 0x293, 1000);
            assertFalse(message.isValid());
            assertSafe(message.toString());
        }
    }

    @Test void decodedMessageLoggerUsesTheSameSafeBoundary() throws Exception
    {
        MessageEventLogger logger = new MessageEventLogger(directory, "privacy.log", MessageEventLogger.Type.DECODED, 1);
        logger.start();
        try
        {
            logger.receive(PDUMessageFactory.create(sequence(22, 40, true, true, true, true), 0x293, 1000));
            logger.receive(PDUMessageFactory.create(sequence(21, 41, true, false, true, true), 0x293, 1001));
        }
        finally { logger.stop(); EventLogger.flushPendingWrites(); }
        try(var paths = Files.list(directory))
        {
            var files = paths.toList();
            assertEquals(1, files.size());
            assertSafe(Files.readString(files.getFirst()));
        }
    }

    @Test void ordinaryUnsupportedPacketStillHasItsExistingRawDiagnostic()
    {
        PDUSequence sequence = sequence(22, 5, true, true, true, true);
        assertFalse(sequence.isKeyManagement());
        assertTrue(sequence.toString().contains(SENTINEL));
    }

    @Test void invalidUserDataCannotBypassApplicationPrivacyThroughGenericFallback()
    {
        for(int sap: new int[]{0, 4})
            for(PDUSequence sequence: new PDUSequence[]{sequence(22, sap, true, false, true, true),
                sequence(22, sap, true, true, false, true), sequence(22, sap, true, true, true, false)})
            {
                String text = PDUMessageFactory.create(sequence, 0x293, 1000).toString();
                assertTrue(text.contains("PAYLOAD OMITTED (INCOMPLETE OR INVALID)"));
                assertFalse(text.contains(SENTINEL));
                assertFalse(text.contains(" MSG:"));
            }
    }

    private static void assertSafe(String text)
    {
        assertTrue(text.contains("KEY MANAGEMENT PAYLOAD REDACTED"), text);
        assertFalse(text.contains(SENTINEL));
        assertFalse(text.contains("AABBCCDDEE"));
        assertFalse(text.contains(" MSG:"));
    }

    private static PDUSequence sequence(int format, int sap, boolean outbound, boolean headerValid,
        boolean blockValid, boolean complete)
    {
        CorrectedBinaryMessage bits = new CorrectedBinaryMessage(96);
        bits.setInt(format, IntField.range(3, 7));
        bits.setInt(sap, IntField.length6(10));
        bits.setInt(complete ? 1 : 2, IntField.range(49, 55));
        bits.set(2, outbound);
        bits.setInt(0x123, IntField.length24(24));
        PDUHeader header = format == 22 ? new PacketHeader(bits, headerValid) : new PDUHeader(bits, headerValid);
        PDUSequence sequence = new PDUSequence(header, 1000, 0x293);
        BinaryMessage payload = BinaryMessage.loadHex(SENTINEL + "00000000");
        payload.load(64, 32, independentCRC(payload.getSubMessage(0, 64)));
        sequence.addDataBlock(new DataBlock()
        {
            public BinaryMessage getMessage() { return payload; }
            public int getBitErrorsCount() { return 0; }
            public boolean isValid() { return blockValid; }
        });
        return sequence;
    }

    /** Independent polynomial long division; production uses its existing shift-register CRC implementation. */
    private static long independentCRC(BinaryMessage data)
    {
        boolean[] dividend = new boolean[data.size() + 32];
        for(int bit = 0; bit < data.size(); bit++) dividend[bit] = data.get(bit);
        for(int bit = 0; bit < data.size(); bit++)
            if(dividend[bit])
                for(int polynomialBit = 0; polynomialBit <= 32; polynomialBit++)
                    if(((0x104C11DB7L >> (32 - polynomialBit)) & 1L) != 0)
                        dividend[bit + polynomialBit] = !dividend[bit + polynomialBit];
        long remainder = 0;
        for(int bit = data.size(); bit < dividend.length; bit++) remainder = (remainder << 1) | (dividend[bit] ? 1 : 0);
        return remainder ^ 0xFFFFFFFFL;
    }
}
