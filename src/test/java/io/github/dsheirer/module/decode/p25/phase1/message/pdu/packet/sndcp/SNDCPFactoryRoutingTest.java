/* Copyright (C) 2026. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.dsheirer.module.decode.p25.phase1.message.pdu.packet.sndcp;

import static org.junit.jupiter.api.Assertions.*;
import io.github.dsheirer.bits.BinaryMessage;
import io.github.dsheirer.bits.CorrectedBinaryMessage;
import io.github.dsheirer.module.decode.p25.phase1.P25P1DataUnitID;
import io.github.dsheirer.module.decode.p25.phase1.message.pdu.*;
import io.github.dsheirer.module.decode.p25.phase1.message.pdu.block.DataBlock;
import io.github.dsheirer.module.decode.p25.phase1.message.pdu.packet.PacketHeader;
import io.github.dsheirer.module.decode.p25.phase1.message.pdu.packet.PacketMessage;
import io.github.dsheirer.module.decode.p25.phase1.message.tsbk.standard.isp.SNDCPDataPageResponse;
import io.github.dsheirer.module.decode.p25.reference.PDUType;
import io.github.dsheirer.module.decode.p25.reference.MDPConfigurationOption;
import org.junit.jupiter.api.Test;

class SNDCPFactoryRoutingTest
{
    @Test void dataTypesCannotFallThroughToContextAcceptInEitherDirection()
    {
        assertData("40", true, PDUType.OUTBOUND_SNDCP_RF_UNCONFIRMED_DATA);
        assertData("50", true, PDUType.OUTBOUND_SNDCP_RF_CONFIRMED_DATA);
        assertData("50", false, PDUType.INBOUND_SNDCP_RF_CONFIRMED_DATA);
        assertEquals(PDUType.INBOUND_UNKNOWN, SNDCPMessageFactory.create(BinaryMessage.loadHex("40"), false).getPDUType());
        assertEquals(PDUType.OUTBOUND_UNKNOWN, SNDCPMessageFactory.create(new BinaryMessage(0), true).getPDUType());
    }

    @Test void normalPacketSapAndUnexpectedControlSapKeepSeparateFactories()
    {
        for(int sap: new int[]{0, 4, 6})
        {
            CorrectedBinaryMessage bits = CorrectedBinaryMessage.loadHex("35000000007B810700000000");
            bits.setInt(sap, io.github.dsheirer.bits.IntField.length6(10));
            PDUSequence sequence = new PDUSequence(new PacketHeader(bits, true), 0, 0x293);
            sequence.addDataBlock(block("400000000000000000000000"));
            var packet = PDUMessageFactory.createPacketData(sequence, 0x293, 0);
            if(sap == 6)
            {
                SNDCPPacketMessage control = assertInstanceOf(SNDCPPacketMessage.class, packet);
                assertEquals(SNDCPMessage.class, control.getSNDCPMessage().getClass());
                assertEquals(PDUType.OUTBOUND_SNDCP_RF_UNCONFIRMED_DATA, control.getSNDCPMessage().getPDUType());
            }
            else assertEquals(PacketMessage.class, packet.getClass());
        }
    }

    @Test void existingContextFieldsAndCorrectPageResponseDacRemainUnchanged()
    {
        // Capture-shaped control fixtures; the accept address and page radio ID are synthetic public test values.
        ActivateTdsContextRequest request = assertInstanceOf(ActivateTdsContextRequest.class,
            SNDCPMessageFactory.create(BinaryMessage.loadHex("01110000000000000000"), false));
        assertEquals(1, request.getVersion());
        assertEquals(1, request.getNSAPI());
        assertEquals(MDPConfigurationOption.UNKNOWN_INTERFACE, request.getMDPConfigurationOptions());
        ActivateTdsContextAccept accept = assertInstanceOf(ActivateTdsContextAccept.class,
            SNDCPMessageFactory.create(BinaryMessage.loadHex("014631C000020A000040000001"), true));
        assertEquals(1, accept.getNSAPI());
        assertEquals(java.util.List.of(16), accept.getDataAccessGroups());
        SNDCPDataPageResponse response = new SNDCPDataPageResponse(P25P1DataUnitID.TRUNKING_SIGNALING_BLOCK_1,
            CorrectedBinaryMessage.loadHex("930001200001000001230000"), 0x293, 0);
        assertEquals(1, response.getDataAccessControl());
        assertEquals(0x123, response.getSourceAddress().getValue());
    }

    @Test void mdpInterfaceAndScanAreIndependentAndReservedBitsDoNotShiftTheInterface()
    {
        // TIA-102.BAEB-C 6.2.5 Table 20 (PDF79/printed63); request/accept maps Figures16/19
        // (PDF95/97, printed79/81), corpus document p25_6de0013c1971ba7c. No captured address is used.
        for(int wire = 0; wire < 16; wire++)
        {
            BinaryMessage requestBits = BinaryMessage.loadHex("01110000000000000000");
            requestBits.setInt(0xF0 | wire, io.github.dsheirer.bits.IntField.length8(72));
            ActivateTdsContextRequest request = new ActivateTdsContextRequest(requestBits, false);
            BinaryMessage acceptBits = BinaryMessage.loadHex("014631C000020A000040000001");
            acceptBits.setInt(0xF0 | wire, io.github.dsheirer.bits.IntField.length8(80));
            ActivateTdsContextAccept accept = new ActivateTdsContextAccept(acceptBits, true);
            MDPConfigurationOption expected = switch(wire & 7)
            {
                case 0 -> MDPConfigurationOption.UNKNOWN_INTERFACE;
                case 1 -> MDPConfigurationOption.INTERNAL;
                case 2 -> MDPConfigurationOption.MDP_SLIP;
                case 3 -> MDPConfigurationOption.MDP_PPP;
                default -> MDPConfigurationOption.UNKNOWN;
            };
            assertEquals(wire, request.getRawMDPConfigurationOptions());
            assertEquals(wire, accept.getRawMDPConfigurationOptions());
            assertEquals(expected, request.getMDPConfigurationOptions());
            assertEquals(expected, accept.getMDPConfigurationOptions());
            assertEquals((wire & 8) != 0, request.isSNDCPScanMode());
            assertEquals((wire & 8) != 0, accept.isSNDCPScanMode());
            assertEquals(java.util.List.of(16), accept.getDataAccessGroups());
        }
    }

    @Test void truncatedControlHeadersCannotManufactureAcceptanceOrZeroValuedDetails()
    {
        for(String hex: new String[]{"014631C000020A000040000001", "01110000000000000000", "3100", "2100"})
        {
            boolean outbound = !hex.startsWith("0111");
            BinaryMessage complete = BinaryMessage.loadHex(hex);
            for(int length = 0; length < complete.size(); length++)
            {
                SNDCPMessage truncated = SNDCPMessageFactory.create(complete.getSubMessage(0, length), outbound);
                assertEquals(SNDCPMessage.class, truncated.getClass());
                assertFalse(truncated.isValid());
                assertEquals("TRUNCATED SNDCP MESSAGE", truncated.toString());
            }
        }
    }

    private static void assertData(String hex, boolean outbound, PDUType type)
    {
        SNDCPMessage message = SNDCPMessageFactory.create(BinaryMessage.loadHex(hex), outbound);
        assertEquals(SNDCPMessage.class, message.getClass());
        assertEquals(type, message.getPDUType());
        assertFalse(message.toString().contains("READY TIMER"));
    }
    private static DataBlock block(String hex)
    {
        BinaryMessage bits = BinaryMessage.loadHex(hex);
        return new DataBlock()
        {
            public BinaryMessage getMessage() { return bits; }
            public int getBitErrorsCount() { return 0; }
            public boolean isValid() { return true; }
        };
    }
}
