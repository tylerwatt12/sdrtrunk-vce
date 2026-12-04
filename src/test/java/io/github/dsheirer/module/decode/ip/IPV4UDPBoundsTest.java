/* Copyright (C) 2026 Dennis Sheirer. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.dsheirer.module.decode.ip;

import io.github.dsheirer.bits.CorrectedBinaryMessage;
import io.github.dsheirer.bits.BinaryMessage;
import io.github.dsheirer.module.decode.p25.phase1.message.pdu.PDUHeaderFactory;
import io.github.dsheirer.module.decode.p25.phase1.message.pdu.PDUSequence;
import io.github.dsheirer.module.decode.p25.phase1.message.pdu.PDUMessageFactory;
import io.github.dsheirer.module.decode.p25.phase1.message.pdu.block.DataBlock;
import io.github.dsheirer.module.decode.p25.phase1.message.pdu.packet.PacketMessage;

import io.github.dsheirer.module.decode.ip.ipv4.IPV4Packet;
import io.github.dsheirer.module.decode.ip.mototrbo.tms.TMSPacket;
import io.github.dsheirer.module.decode.ip.udp.UDPPacket;
import java.util.Arrays;
import java.util.HexFormat;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class IPV4UDPBoundsTest
{
    // Independent RFC791/768 framing + firmware-derived application literal from Open25 Go main
    // 25ec16b5ada6aefcf17ff34f19960bb3c06ba084, TestTMSPacketChecksumsProfileAndMaximum.
    private static final byte[] WIRE = HexFormat.of().parseHex("4500003000004000401126BA0A0000030A0000010FA70FA7001CFF410012C00A31003000300030003400870448004900");

    @Test void actualIpUdpFactoryPathPreservesTheFullTextAndIgnoresOuterPadding()
    {
        byte[] padded = Arrays.copyOf(WIRE, WIRE.length + 12);
        Arrays.fill(padded, WIRE.length, padded.length, (byte)0xFF);
        IPV4Packet ip = (IPV4Packet)PacketMessageFactory.create(message(padded), 0);
        UDPPacket udp = assertInstanceOf(UDPPacket.class, ip.getPayload());
        TMSPacket tms = assertInstanceOf(TMSPacket.class, udp.getPayload());
        assertEquals("HI", tms.getTextMessage());
        assertEquals("10004", tms.getSenderAddress());
        assertEquals(7, tms.getSequence());
    }

    @Test void udpDeclaredLengthClampsApplicationPayloadAndCannotReadPastIp()
    {
        byte[] shortUdp = WIRE.clone(); shortUdp[25] = 12;
        IPV4Packet ip = new IPV4Packet(message(shortUdp), 0);
        assertInstanceOf(UnknownPacket.class, ((UDPPacket)ip.getPayload()).getPayload());
        for(int length : new int[]{0, 7, 29, 65535})
        {
            byte[] wire = WIRE.clone(); wire[24] = (byte)(length >>> 8); wire[25] = (byte)length;
            UDPPacket udp = (UDPPacket)new IPV4Packet(message(wire), 0).getPayload();
            assertFalse(udp.getHeader().isValid());
            assertInstanceOf(UnknownPacket.class, udp.getPayload());
            assertTrue(udp.getPayload().toString().contains("PAYLOAD OMITTED"));
            assertTrue(udp.getIdentifiers().isEmpty());
        }
    }

    @Test void ipTruncationBadHeaderLengthAndFragmentsNeverBecomeApplicationMessages()
    {
        for(int end = 0; end < WIRE.length; end++)
        {
            IPV4Packet ip = new IPV4Packet(message(Arrays.copyOf(WIRE, end)), 0);
            assertFalse(ip.getHeader().isValid(), "truncation " + end);
            assertInstanceOf(UnknownPacket.class, ip.getPayload());
            assertTrue(ip.getIdentifiers().isEmpty());
            assertFalse(ip.toString().contains("0012C00A"), "Invalid transport must not render payload bytes");
        }
        byte[] shortHeader = WIRE.clone(); shortHeader[0] = 0x44;
        assertFalse(new IPV4Packet(message(shortHeader), 0).getHeader().isValid());
        for(int[] fragment : new int[][]{{0x20, 0}, {0, 1}})
        {
            byte[] wire = WIRE.clone(); wire[6] = (byte)fragment[0]; wire[7] = (byte)fragment[1];
            assertInstanceOf(UnknownPacket.class, new IPV4Packet(message(wire), 0).getPayload());
        }
    }

    @Test void passiveReceiverKeepsValidIpOptionsZeroUdpChecksumAndNonzeroContainerOffset()
    {
        byte[] options = new byte[WIRE.length + 4];
        System.arraycopy(WIRE, 0, options, 0, 20);
        System.arraycopy(WIRE, 20, options, 24, WIRE.length - 20);
        options[0] = 0x46; options[3] = (byte)options.length;
        options[30] = 0; options[31] = 0; // IPv4 permits an omitted UDP checksum.
        byte[] prefixed = new byte[options.length + 2]; System.arraycopy(options, 0, prefixed, 2, options.length);
        IPV4Packet ip = new IPV4Packet(message(prefixed), 16);
        assertTrue(ip.getHeader().isValid());
        TMSPacket tms = assertInstanceOf(TMSPacket.class, ((UDPPacket)ip.getPayload()).getPayload());
        assertEquals("HI", tms.getTextMessage());
    }

    @Test void confirmedPduReassemblySndcpIpUdpAndTmsUseTheirActualFactories()
    {
        // Synthetic post-FEC confirmed blocks, independently calculated CRC32 using polynomial
        // 0x104C11DB7 and final inversion FFFFFFFF, as TIA-102.BAAA-A 6.3.3. The IP/application
        // bytes are the independent literal above. No RF/trellis/CRC9 or handset qualification is claimed.
        var header = PDUHeaderFactory.getPDUHeader(CorrectedBinaryMessage.loadHex("7600003D227F840A00020000"));
        var sequence = new PDUSequence(header, 1000, 0x293);
        for(String hex : new String[]{"51004500003000004000401126BA0A00","00030A0000010FA70FA7001CFF410012","C00A3100300030003000340087044800","4900AAAAAAAAAAAAAAAAAAAACD0C2F24"})
        {
            BinaryMessage bits = BinaryMessage.loadHex(hex);
            sequence.addDataBlock(new DataBlock()
            {
                @Override public BinaryMessage getMessage() { return bits; }
                @Override public int getBitErrorsCount() { return 0; }
                @Override public boolean isValid() { return true; }
            });
        }
        assertTrue(sequence.isComplete());
        assertTrue(sequence.passesPacketCRC());
        PacketMessage packet = assertInstanceOf(PacketMessage.class, PDUMessageFactory.create(sequence, 0x293, 1000));
        IPV4Packet ip = assertInstanceOf(IPV4Packet.class, packet.getPacket());
        UDPPacket udp = assertInstanceOf(UDPPacket.class, ip.getPayload());
        TMSPacket tms = assertInstanceOf(TMSPacket.class, udp.getPayload());
        assertEquals("HI", tms.getTextMessage());
        assertEquals(7, tms.getSequence());
        assertEquals("10004", tms.getSenderAddress());
    }
    private static CorrectedBinaryMessage message(byte[] bytes)
    {
        return bytes.length == 0 ? new CorrectedBinaryMessage(0) :
            CorrectedBinaryMessage.loadHex(HexFormat.of().withUpperCase().formatHex(bytes));
    }
}
