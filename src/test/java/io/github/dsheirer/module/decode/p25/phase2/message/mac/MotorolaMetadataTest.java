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
import io.github.dsheirer.module.decode.p25.phase1.P25P1DataUnitID;
import io.github.dsheirer.module.decode.p25.phase1.message.IFrequencyBand;
import io.github.dsheirer.module.decode.p25.phase1.message.tsbk.motorola.osp.MotorolaTrafficChannel;
import io.github.dsheirer.module.decode.p25.phase2.message.mac.structure.OpaqueMacStructure;
import io.github.dsheirer.module.decode.p25.phase2.message.mac.structure.motorola.*;
import java.util.List;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class MotorolaMetadataTest
{
    //APX Public 1.0 §§4.8–4.10: synthetic metadata examples, not a subscriber/RF interoperability qualification.
    @Test void identifierDescriptorsAreValuesNotSeparators()
    {
        MotorolaIdentifierRecords records = parse("82900A09010203040506", MotorolaIdentifierRecords.class);
        assertEquals(List.of(new MotorolaIdentifierRecords.Entry(0x010203, 1, 9),
            new MotorolaIdentifierRecords.Entry(0x040506, 1, 9)), records.getEntries());
        records = parse("8290113700000001020323112233FFFFFF", MotorolaIdentifierRecords.class);
        assertEquals(4, records.getEntries().size());
        assertEquals(List.of(7, 6, 3, 4), records.getEntries().stream().map(MotorolaIdentifierRecords.Entry::sideValue).toList());
        records = parse("8F90088805010203", MotorolaIdentifierRecords.class);
        assertEquals("88", records.getStatusCode());
        assertEquals(5, records.getEntries().getFirst().sideValue());
        assertTrue(records.getIdentifiers().isEmpty(), "list entries do not establish current talker or affiliation");
        assertInstanceOf(OpaqueMacStructure.class, parse("8F9009000000000000", Object.class));
    }

    @Test void implicitInventoryRecordsAreIndependentAndKeepActionsAndDuplicates()
    {
        MotorolaChannelInventory inventory = parse("8B900FFFFFFF80402A01402AC10000", MotorolaChannelInventory.class);
        assertEquals(3, inventory.getEntries().size(), "missing first record does not suppress later records");
        assertEquals(0x402A, inventory.getEntries().get(0).primary());
        assertEquals(0x402A, inventory.getEntries().get(1).primary());
        assertEquals(MotorolaChannelInventory.Action.ADD_OR_REFRESH, inventory.getEntries().get(0).action());
        assertEquals(MotorolaChannelInventory.Action.REMOVE, inventory.getEntries().get(1).action());
        assertEquals(0, inventory.getEntries().get(2).primary(), "zero channel remains present");
        assertTrue(inventory.getEntries().get(2).bothSlots());
        assertEquals(1, inventory.getEntries().get(2).modeMask());
        assertEquals(3, inventory.getChannels().size());
        assertSame(inventory.getChannels().getFirst(), inventory.getChannels().getFirst(), "retain frequency enrichment");
    }

    @Test void explicitCompanionsAndRemovalKeysRemainDistinct()
    {
        MotorolaChannelInventory inventory = parse("8C900DC1A123B45641C126789A", MotorolaChannelInventory.class);
        assertEquals(2, inventory.getEntries().size());
        assertEquals(0xB456, inventory.getEntries().getFirst().companion());
        assertTrue(inventory.getEntries().getFirst().explicit());
        assertTrue(inventory.getEntries().getFirst().bothSlots());
        assertEquals(MotorolaChannelInventory.Action.REMOVE, inventory.getEntries().get(1).action());
        inventory = parse("8E9008B456A123A7", MotorolaChannelInventory.class);
        assertEquals(new MotorolaChannelInventory.Entry(0xA123, 0xB456, true, -1,
            MotorolaChannelInventory.Action.REMOVE), inventory.getEntries().getFirst());
        assertEquals(inventory.getEntries(), parse("8E9008B456A12315", MotorolaChannelInventory.class).getEntries());
        inventory = parse("989005A123", MotorolaChannelInventory.class);
        assertEquals(0xFFFF, inventory.getEntries().getFirst().companion());
        assertFalse(inventory.getEntries().getFirst().explicit());
        inventory = parse("8C900DC1A123FFFF41C126789A", MotorolaChannelInventory.class);
        assertTrue(inventory.getEntries().getFirst().explicit(), "explicit FFFF is not implicit mode");
    }

    @Test void contextAnnouncementDoesNotInventHeldPrimary()
    {
        MotorolaChannelInventory shortForm = parse("BF9003", MotorolaChannelInventory.class);
        assertNull(shortForm.getEntries().getFirst().primary());
        assertFalse(shortForm.getEntries().getFirst().explicit());
        MotorolaChannelInventory explicit = parse("BF9005402B", MotorolaChannelInventory.class);
        assertNull(explicit.getEntries().getFirst().primary());
        assertTrue(explicit.getEntries().getFirst().explicit());
        assertEquals(0x402B, explicit.getEntries().getFirst().companion());
        assertTrue(explicit.getChannels().isEmpty());
    }

    @Test void siteFlagsAreObservationsNotLatchedFeatureState()
    {
        MotorolaSiteMetadata metadata = parse("9C900B8040C0123456B8A5", MotorolaSiteMetadata.class);
        assertTrue(metadata.isInventoryEnabled());
        assertTrue(metadata.isSensorAlertObserved());
        assertTrue(metadata.isEdgeTrunkingObserved());
        assertEquals(0x25, metadata.getTsubId());
    }

    @Test void foreignBandPlansHaveQualifiedKeysAndExactIntegerFrequencies()
    {
        MotorolaForeignBandPlan plan = parse("9D900FA1ABCDE12301234567848D55", MotorolaForeignBandPlan.class);
        assertEquals(new MotorolaForeignBandPlan.Key(0xABCDE, 0x123, 0xA), plan.getKey());
        assertEquals(1, plan.getRawType());
        assertEquals(0x01234567L * 5, plan.getBaseFrequencyHz());
        assertEquals(0x155 * 125, plan.getSpacingHz());
        assertEquals(0x123L * 0x155 * 125, plan.getTransmitOffsetHz());
        assertFalse(IFrequencyBand.class.isAssignableFrom(plan.getClass()), "foreign plan cannot replace local plan by four-bit ID");
        CorrectedBinaryMessage fdma = hex("9D900FA1ABCDE12300000000000000");
        fdma.load(64, 32, 146000000);
        fdma.load(97, 13, 4);
        fdma.load(110, 10, 100);
        plan = assertInstanceOf(MotorolaForeignBandPlan.class, MacMessageFactory.createMacStructure(fdma, 0));
        assertEquals(730050000L, plan.getDownlinkFrequencyHz(0xA004));
        assertEquals(730000000L, plan.getUplinkFrequencyHz(0xA004));
        assertEquals(0, plan.getSlot(0xA004));
        assertNull(plan.getDownlinkFrequencyHz(0xB004));
        fdma.load(28, 4, 3); fdma.set(96);
        plan = assertInstanceOf(MotorolaForeignBandPlan.class, MacMessageFactory.createMacStructure(fdma, 0));
        assertEquals(730025000L, plan.getDownlinkFrequencyHz(0xA004));
        assertEquals(730075000L, plan.getUplinkFrequencyHz(0xA004));
        assertEquals(1, plan.getSlot(0xA005));
        fdma.load(52, 12, 0x124);
        assertNotEquals(plan.getKey(), parse(fdma, MotorolaForeignBandPlan.class).getKey());
        fdma.load(28, 4, 2);
        assertNull(parse(fdma, MotorolaForeignBandPlan.class).getDownlinkFrequencyHz(0xA004));
    }

    @Test void foreignChannelRetainsTupleAndReuseIndicationWithoutLocalResolution()
    {
        MotorolaForeignChannel channel = parse("9E901045F1230871A234B67801ABCDE0", MotorolaForeignChannel.class);
        assertEquals(new MotorolaForeignBandPlan.Key(0xABCDE, 0x123, 0xA), channel.getCandidatePlanKey());
        assertFalse(channel.isVariantQualified());
        assertEquals(0xA234, channel.getPrimary());
        assertEquals(0xB678, channel.getCompanion());
        assertFalse(channel.isPlanReuseIndicated());
        assertTrue(parse("9E901045F1230871A234B67801ABCDE2", MotorolaForeignChannel.class).isPlanReuseIndicated());
        assertTrue(channel.getIdentifiers().isEmpty());
    }

    @Test void phase1SystemBroadcastExposesOnlyStandardizedLopCapability()
    {
        MotorolaTrafficChannel supported = new MotorolaTrafficChannel(P25P1DataUnitID.TRUNKING_SIGNALING_BLOCK_1,
            hex("8590403F7F0000FF00005FBF"), 0x123, 1000);
        assertTrue(supported.isLocationOnPttSupported());
        MotorolaTrafficChannel unavailable = new MotorolaTrafficChannel(P25P1DataUnitID.TRUNKING_SIGNALING_BLOCK_1,
            hex("8590403F3F0000FF000035AF"), 0x123, 1000);
        assertFalse(unavailable.isLocationOnPttSupported());
    }

    private static CorrectedBinaryMessage hex(String hex) { return CorrectedBinaryMessage.loadHex(hex); }
    private static <T> T parse(String hex, Class<T> type) { return parse(hex(hex), type); }
    private static <T> T parse(CorrectedBinaryMessage bits, Class<T> type)
    {
        return assertInstanceOf(type, MacMessageFactory.createMacStructure(bits, 0));
    }
}
