/* Copyright (C) 2026 Dennis Sheirer. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.dsheirer.module.decode.ip.mototrbo.tms;

import io.github.dsheirer.bits.CorrectedBinaryMessage;
import io.github.dsheirer.module.decode.event.DecodeEventType;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HexFormat;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class TMSPacketTest
{
    // Independent literal wire vectors, Open25 Go main 25ec16b5ada6aefcf17ff34f19960bb3c06ba084,
    // internal/messaging/tms_test.go TestTMSIndependentWireVectors, firmware-derived R28/R40 profile.
    // These are not an RF replay or a claim of handset display qualification.
    private static final String TEXT = "0012C00A31003000300030003400870448004900";

    @Test void literalTextSeparatesAddressSequenceAndTrailingZeroUtf16()
    {
        TMSPacket tms = packet(TEXT);
        assertTrue(tms.getHeader().isValid());
        assertEquals(TMSPacket.Type.TEXT, tms.getType());
        assertEquals("10004", tms.getSenderAddress());
        assertEquals(7, tms.getSequence());
        assertEquals("HI", tms.getTextMessage());
        assertEquals(2, tms.getHeader().getCharacterCount());
        assertEquals(128, tms.getHeader().getLength());
        assertEquals(DecodeEventType.TEXT_MESSAGE, tms.getEventType());
        assertEquals(0xC0, tms.getControlByte());
        assertEquals(0x87, tms.getFirstExtensionByte());
        assertEquals(4, tms.getSecondExtensionByte());
    }

    @Test void independentAcknowledgementsKeepSequenceAndOutcomeSeparate()
    {
        String[] wires = {"0003BF0007", "0003FF0007", "0004BF008020", "0004BF009F60", "00023F00", "00027F00", "0007BF043100320007"};
        Integer[] sequences = {7, 7, 32, 127, null, null, 7};
        for(int i = 0; i < wires.length; i++)
        {
            TMSPacket tms = packet(wires[i]);
            assertTrue(tms.getHeader().isValid(), wires[i]);
            assertEquals(sequences[i], tms.getSequence(), wires[i]);
            assertEquals("", tms.getTextMessage());
            assertEquals("", tms.getSenderAddress(), "ACK address is not assumed to be a text sender");
            boolean negative = i == 1 || i == 5;
            assertEquals(negative ? TMSPacket.Type.NEGATIVE_ACKNOWLEDGEMENT : TMSPacket.Type.ACKNOWLEDGEMENT, tms.getType());
            assertEquals(negative ? DecodeEventType.RESPONSE : DecodeEventType.ACKNOWLEDGE, tms.getEventType());
        }
        assertEquals("12", packet(wires[6]).getAddress());
    }

    @Test void everyTruncationAndInconsistentApplicationLengthStaysUnknown()
    {
        byte[] wire = HexFormat.of().parseHex(TEXT);
        for(int end = 0; end < wire.length; end++)
        {
            TMSPacket tms = new TMSPacket(message(Arrays.copyOf(wire, end)), 0);
            assertFalse(tms.getHeader().isValid(), "truncation " + end);
            assertEquals(TMSPacket.Type.UNKNOWN, tms.getType());
            assertEquals("", tms.getTextMessage());
        }
        for(int declared : new int[]{0, 17, 19, 65535})
        {
            byte[] changed = wire.clone(); changed[0] = (byte)(declared >>> 8); changed[1] = (byte)declared;
            assertFalse(new TMSPacket(message(changed), 0).getHeader().isValid());
        }
    }

    @Test void unknownFlagsMalformedAddressesAndUtf16DoNotBecomeText()
    {
        TMSPacket readReceiptText = packet("0004C000C704");
        assertTrue(readReceiptText.getHeader().isValid());
        assertTrue(readReceiptText.getHeader().isReadReceiptRequested());
        assertEquals(0xC7, readReceiptText.getFirstExtensionByte(), "Read-receipt bit remains available in raw flags");
        for(String wire : new String[]{"0004C0008705", "0004D0008704", "0003BF0080", "0004BF008001", "0003BF0027", "0004BF000700", "0003C00100"})
            assertFalse(packet(wire).getHeader().isValid(), wire);
        for(byte[] body : new byte[][]{{0}, {0, (byte)0xD8}, {0, (byte)0xDC}, {0, (byte)0xD8, 1, 0}})
            assertFalse(new TMSPacket(message(text(body)), 0).getHeader().isValid());
        assertEquals("Café 東京 🙂", new TMSPacket(message(text("Café 東京 🙂".getBytes(StandardCharsets.UTF_16LE))), 0).getTextMessage());
        assertTrue(new TMSPacket(message(text(new byte[0])), 0).getHeader().isValid());
    }

    @Test void c0AndE0AreOrdinaryTextAndFneSendLimitIsNotAReceiveLimit()
    {
        byte[] wire = HexFormat.of().parseHex(TEXT); wire[2] = (byte)0xE0;
        assertEquals(TMSPacket.Type.TEXT, new TMSPacket(message(wire), 0).getType());
        String body = "A".repeat(201);
        assertEquals(body, new TMSPacket(message(text(body.getBytes(StandardCharsets.UTF_16LE))), 0).getTextMessage());
        assertFalse(packet("3030303448004900").getHeader().isValid(), "An old speculative four-ASCII-length form is not an independently qualified format");
    }

    @Test void publicApxReadReceiptAndResultVectors()
    {
        TMSPacket text = packet("0008C0025A00C9044100");
        assertTrue(text.getHeader().isValid());
        assertEquals("A", text.getTextMessage());
        assertTrue(text.getHeader().isReadReceiptRequested());
        assertEquals(9, text.getSequence());
        for(String wire : new String[]{"0003F1001F", "0004F1009F60", "0005F1025A0009"})
        {
            TMSPacket receipt = packet(wire);
            assertTrue(receipt.getHeader().isValid(), wire);
            assertEquals(TMSPacket.Type.READ_RECEIPT, receipt.getType());
            assertEquals("", receipt.getTextMessage());
        }
        assertEquals(TMSPacket.Type.ACKNOWLEDGEMENT, packet("00059F025A0009").getType());
        assertEquals(TMSPacket.Type.NEGATIVE_ACKNOWLEDGEMENT, packet("0005DF025A0009").getType());
        assertEquals(TMSPacket.Type.SERVICE_ADVERTISEMENT, packet("00021000").getType());
        assertFalse(packet("0003F10080").getHeader().isValid());
        assertFalse(packet("0004F1008001").getHeader().isValid());
    }

    private static TMSPacket packet(String hex) { return new TMSPacket(CorrectedBinaryMessage.loadHex(hex), 0); }
    private static byte[] text(byte[] body)
    {
        byte[] wire = new byte[6 + body.length];
        wire[0] = (byte)((wire.length - 2) >>> 8); wire[1] = (byte)(wire.length - 2);
        wire[2] = (byte)0xC0; wire[4] = (byte)0x87; wire[5] = 4;
        System.arraycopy(body, 0, wire, 6, body.length); return wire;
    }
    private static CorrectedBinaryMessage message(byte[] bytes)
    {
        return bytes.length == 0 ? new CorrectedBinaryMessage(0) :
            CorrectedBinaryMessage.loadHex(HexFormat.of().withUpperCase().formatHex(bytes));
    }
}
