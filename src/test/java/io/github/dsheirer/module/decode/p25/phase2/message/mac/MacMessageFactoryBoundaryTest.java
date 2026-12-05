/*
 * *****************************************************************************
 * Copyright (C) 2014-2024 Dennis Sheirer
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <http://www.gnu.org/licenses/>
 * ****************************************************************************
 */

package io.github.dsheirer.module.decode.p25.phase2.message.mac;

import io.github.dsheirer.bits.CorrectedBinaryMessage;
import io.github.dsheirer.edac.CRCP25;
import io.github.dsheirer.module.decode.p25.phase2.enumeration.DataUnitID;
import io.github.dsheirer.module.decode.p25.phase2.message.mac.structure.OpaqueMacStructure;
import io.github.dsheirer.module.decode.p25.phase2.message.mac.structure.PowerControlSignalQuality;
import io.github.dsheirer.module.decode.p25.phase2.message.mac.structure.UnknownVendorMessage;
import io.github.dsheirer.module.decode.p25.phase2.message.mac.structure.motorola.*;
import io.github.dsheirer.module.decode.p25.reference.Vendor;
import java.util.List;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class MacMessageFactoryBoundaryTest
{
    //TIA-102.BBAD-A §§2.3.1/2.3.3.3: SACCH has twenty content octets, not a 99-bit content limit.
    @Test void parsesLaterSacchStructureAndFourShortMessages()
    {
        CorrectedBinaryMessage pdu = sacch("21000000000000000000000000003000000000");
        List<MacMessage> decoded = decode(pdu, 168);
        assertEquals(2, decoded.size());
        assertInstanceOf(PowerControlSignalQuality.class, decoded.get(1).getMacStructure());
        pdu = sacch("3000000000300000000030000000003000000000");
        assertEquals(4, decode(pdu, 168).size());
    }

    @Test void knownFixedFlagOctetsDoNotControlLength()
    {
        for(String first : List.of("8090404001010203", "8390004001402B"))
        {
            List<MacMessage> decoded = decode(sacch(first + "3000000000"), 168);
            assertEquals(2, decoded.size());
            assertInstanceOf(PowerControlSignalQuality.class, decoded.get(1).getMacStructure());
            assertEquals(first.length() * 4, decoded.getFirst().getMacStructure().getMessage().size() - decoded.getFirst().getMacStructure().getOffset());
        }
    }

    //BBAD-A §§3.92/3.93: length=5+2*n, n=1..6, independent of APX receive-context advances.
    @Test void walksEveryStandardMembershipLength()
    {
        for(int opcode : new int[]{0x81, 0x89})
        {
            for(int length = 7; length <= 17; length += 2)
            {
                String structure = String.format("%02X90%02X4001", opcode, length) + "1001".repeat((length - 5) / 2);
                CorrectedBinaryMessage pdu = sacch(structure + (length <= 15 ? "3000000000" : ""));
                List<MacMessage> decoded = decode(pdu, 168);
                assertEquals(length <= 15 ? 2 : 1, decoded.size());
                assertFalse(decoded.getFirst().getMacStructure() instanceof OpaqueMacStructure);
                assertEquals(length * 8, decoded.getFirst().getMacStructure().getMessage().size() - decoded.getFirst().getMacStructure().getOffset());
            }
        }
    }

    @Test void invalidOrTruncatedLengthStopsAtBoundedOpaqueTail()
    {
        for(String body : List.of("8190003000000000", "8190013000000000", "8190063000000000",
            "8190083000000000", "81903F3000000000", "8190113000000000"))
        {
            List<MacMessage> decoded = decode(sacch(body), 72);
            assertEquals(1, decoded.size());
            OpaqueMacStructure opaque = assertInstanceOf(OpaqueMacStructure.class, decoded.getFirst().getMacStructure());
            assertEquals(64, opaque.getMessage().size());
            assertTrue(opaque.getIdentifiers().isEmpty());
            assertDoesNotThrow(opaque::toString);
        }
    }

    @Test void unknownVendorWithValidLengthContinuesButUnknownStandardStops()
    {
        List<MacMessage> decoded = decode(sacch("86FE03" + "3000000000"), 168);
        assertEquals(2, decoded.size());
        assertInstanceOf(UnknownVendorMessage.class, decoded.getFirst().getMacStructure());
        assertEquals(24, decoded.getFirst().getMacStructure().getMessage().size() - decoded.getFirst().getMacStructure().getOffset());
        assertInstanceOf(PowerControlSignalQuality.class, decoded.get(1).getMacStructure());
        decoded = decode(sacch("043000000000"), 168);
        assertEquals(1, decoded.size());
        assertInstanceOf(OpaqueMacStructure.class, decoded.getFirst().getMacStructure());
    }

    @Test void resolvesManufacturerBeforeCompatibilityOpcodesAndNeverShiftsGps()
    {
        assertEquals(MacOpcode.PHASE1_88_UNKNOWN_LCCH_OPCODE, MacOpcode.fromValue(0x88, Vendor.STANDARD));
        assertEquals(MacOpcode.VENDOR_PARTITION_2_UNKNOWN_OPCODE, MacOpcode.fromValue(0x88, Vendor.MOTOROLA));
        List<MacMessage> decoded = decode(sacch("88900400" + "3000000000"), 168);
        assertEquals(2, decoded.size());
        assertInstanceOf(UnknownVendorMessage.class, decoded.getFirst().getMacStructure());
        decoded = decode(sacch("80AAA41100000000000000000000000000000000"), 168);
        assertEquals(1, decoded.size());
        assertInstanceOf(OpaqueMacStructure.class, decoded.getFirst().getMacStructure());
    }

    @Test void extendedFunctionUses84And85RemainsUnknown()
    {
        assertEquals(MacOpcode.MOTOROLA_84_GROUP_REGROUP_EXTENDED_FUNCTION_COMMAND, MacOpcode.fromValue(0x84, Vendor.MOTOROLA));
        assertInstanceOf(MotorolaGroupRegroupExtendedFunctionCommand.class,
            MacMessageFactory.createMacStructure(hex("84900B0000000000000000"), 0));
        assertInstanceOf(UnknownVendorMessage.class,
            MacMessageFactory.createMacStructure(hex("8590098565C61C8000"), 0));
    }

    @Test void admitsOnlyQualifiedStandardA4Variant()
    {
        List<MacMessage> decoded = decode(sacch("A4900D40402B500B4001010203" + "3000000000"), 168);
        assertEquals(2, decoded.size());
        assertInstanceOf(MotorolaGroupRegroupChannelGrantExplicit.class, decoded.getFirst().getMacStructure());
        decoded = decode(sacch("A4900A00000000000000" + "3000000000"), 168);
        assertEquals(1, decoded.size());
        assertInstanceOf(OpaqueMacStructure.class, decoded.getFirst().getMacStructure());
    }

    @Test void protectedContentsAndBadCrcDoNotBecomeSemanticMessages()
    {
        CorrectedBinaryMessage pdu = sacch("3000000000");
        pdu.set(7);
        checksum(pdu, 168, 12, 0x1897);
        assertTrue(CRCP25.crc12Sacch(pdu));
        List<MacMessage> decoded = decode(pdu, 168);
        assertEquals(1, decoded.size());
        assertFalse(decoded.getFirst().isValid());
        assertInstanceOf(OpaqueMacStructure.class, decoded.getFirst().getMacStructure());
        pdu.flip(80);
        assertFalse(decode(pdu, 168).getFirst().isValid());
    }

    @Test void doesNotReadManufacturerOrPayloadOutsideContentExtent()
    {
        List<MacMessage> decoded = decode(sacch("8090FF4001010203"), 16);
        assertInstanceOf(OpaqueMacStructure.class, decoded.getFirst().getMacStructure());
        assertEquals(8, decoded.getFirst().getMacStructure().getMessage().size());
        assertDoesNotThrow(() -> decode(new CorrectedBinaryMessage(8), 168));
        assertInstanceOf(OpaqueMacStructure.class,
            MacMessageFactory.createMacStructure(hex("80"), 0));
    }

    @Test void incompleteRegroupMemberCannotBecomePatchState()
    {
        for(String valid : List.of("B0A40D631234004280456789AB", "B0A40BA312340000010203"))
            assertFalse(MacMessageFactory.createMacStructure(hex(valid), 0) instanceof OpaqueMacStructure);
        for(String invalid : List.of("B0A40C631234004280456789", "B0A403", "B0A40CA31234000001020304"))
            assertInstanceOf(OpaqueMacStructure.class, MacMessageFactory.createMacStructure(hex(invalid), 0));
    }

    @Test void lcchNacCannotCompleteATruncatedVendorHeader()
    {
        CorrectedBinaryMessage pdu = new CorrectedBinaryMessage(180);
        CorrectedBinaryMessage content = hex("819011400110011002100310041005100680");
        for(int i = 0; i < content.size(); i++) if(content.get(i)) pdu.set(i + 8);
        pdu.load(152, 12, 0x900); //Would look like Motorola MFID if NAC were mistaken for contents.
        checksum(pdu, 164, 16, 0x11021);
        assertTrue(CRCP25.crc16Lcch(pdu));
        List<MacMessage> decoded = MacMessageFactory.create(1, DataUnitID.UNSCRAMBLED_LCCH, pdu, 1000, 180);
        assertEquals(2, decoded.size());
        assertInstanceOf(MotorolaGroupRegroupAddCommand.class, decoded.getFirst().getMacStructure());
        OpaqueMacStructure tail = assertInstanceOf(OpaqueMacStructure.class, decoded.get(1).getMacStructure());
        assertEquals(8, tail.getMessage().size());
        assertEquals("80", tail.getMessage().toHexString());
        assertEquals(0x900, decoded.getFirst().getNAC().getValue());
    }

    @Test void nullInformationKeepsItsOriginalOffsetAndBoundedContent()
    {
        CorrectedBinaryMessage pdu = sacch("00");
        pdu.setCorrectedBitCount(2);
        List<MacMessage> decoded = decode(pdu, 168);
        assertEquals(1, decoded.size());
        var structure = decoded.getFirst().getMacStructure();
        assertEquals(MacOpcode.TDMA_00_NULL_INFORMATION_MESSAGE, structure.getOpcode());
        assertEquals(8, structure.getOffset());
        assertEquals(16, structure.getMessage().size());
        assertEquals(2, structure.getMessage().getCorrectedBitCount());
    }

    @Test void boundedCopyPreservesCorrectionMetric()
    {
        CorrectedBinaryMessage pdu = sacch("3000000000");
        pdu.setCorrectedBitCount(3);
        assertEquals(3, decode(pdu, 168).getFirst().getMacStructure().getMessage().getCorrectedBitCount());
    }

    static CorrectedBinaryMessage hex(String hex) { return CorrectedBinaryMessage.loadHex(hex); }
    static CorrectedBinaryMessage sacch(String content)
    {
        assertTrue(content.length() <= 40);
        CorrectedBinaryMessage pdu = new CorrectedBinaryMessage(180);
        CorrectedBinaryMessage data = hex(content);
        for(int i = 0; i < data.size(); i++) if(data.get(i)) pdu.set(i + 8);
        checksum(pdu, 168, 12, 0x1897);
        assertTrue(CRCP25.crc12Sacch(pdu));
        return pdu;
    }
    private static List<MacMessage> decode(CorrectedBinaryMessage pdu, int end)
    {
        return MacMessageFactory.create(1, DataUnitID.UNSCRAMBLED_SACCH, pdu, 1000, end);
    }
    //Independent polynomial division of data followed by zero CRC bits. BBAD-A §4.6.
    static void checksum(CorrectedBinaryMessage pdu, int dataBits, int width, int polynomial)
    {
        int remainder = 0;
        int mask = (1 << width) - 1;
        for(int i = 0; i < dataBits + width; i++)
        {
            remainder = (remainder << 1) | (i < dataBits && pdu.get(i) ? 1 : 0);
            if((remainder & (1 << width)) != 0) remainder ^= polynomial;
        }
        pdu.load(dataBits, width, (remainder ^ mask) & mask);
    }
}
