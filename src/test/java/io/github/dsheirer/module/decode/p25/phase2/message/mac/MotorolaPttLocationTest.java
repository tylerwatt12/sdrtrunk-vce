/* Copyright (C) 2026. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.dsheirer.module.decode.p25.phase2.message.mac;

import io.github.dsheirer.bits.BinaryMessage;
import io.github.dsheirer.bits.CorrectedBinaryMessage;
import io.github.dsheirer.module.decode.p25.phase1.message.pdu.PDUHeader;
import io.github.dsheirer.module.decode.p25.phase1.message.pdu.PDUHeaderFactory;
import io.github.dsheirer.module.decode.p25.phase1.message.pdu.PDUMessageFactory;
import io.github.dsheirer.module.decode.p25.phase1.message.pdu.PDUSequence;
import io.github.dsheirer.module.decode.p25.phase1.message.pdu.block.DataBlock;
import io.github.dsheirer.module.decode.p25.phase1.message.pdu.umbtc.MotorolaConventionalLocation;
import io.github.dsheirer.module.decode.p25.phase2.message.mac.structure.OpaqueMacStructure;
import io.github.dsheirer.module.decode.p25.phase2.message.mac.structure.motorola.MotorolaPttLocation;
import io.github.dsheirer.module.decode.p25.reference.MotorolaLocationReport;
import io.github.dsheirer.controller.channel.Channel;
import io.github.dsheirer.channel.state.State;
import io.github.dsheirer.module.decode.p25.phase1.DecodeConfigP25Conventional;
import io.github.dsheirer.module.decode.p25.phase1.DecodeConfigP25Phase1;
import io.github.dsheirer.module.decode.p25.phase1.P25P1DecoderState;
import io.github.dsheirer.module.decode.p25.identifier.radio.APCO25RadioIdentifier;
import io.github.dsheirer.module.decode.event.IDecodeEvent;
import io.github.dsheirer.module.decode.event.DecodeEventType;
import io.github.dsheirer.module.decode.event.PlottableDecodeEvent;
import java.util.ArrayList;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class MotorolaPttLocationTest
{
    private static final String MAC = "A19011202468012345118ECE918AD44645";
    private static final String HEADER = "15FD90012345820A0000A551";
    private static final String PAYLOAD = "2020118ECE918AD4464500000000000000000000A6D943F2";

    @Test void decodesDocumentedMacAndConventionalContainersWithoutDateOrExactSpeedGuess()
    {
        //TIA-102.BBAD-A-1 §3.101 / APX public 1.0 §6.5 synthetic prepared vectors; not RF replay.
        MotorolaPttLocation mac = assertInstanceOf(MotorolaPttLocation.class,
            MacMessageFactory.createMacStructure(hex(MAC), 0));
        assertEquals(0x2468, mac.getGroup().getValue());
        assertEquals(0x012345, mac.getSource().getValue());
        checkPoint(mac.getReport());
        assertNotNull(mac.getLocation());
        assertSame(mac.getLocation(), mac.getLocation());
        assertSame(mac.getGeoPosition(), mac.getGeoPosition());
        assertTrue(mac.getIdentifiers().contains(mac.getLocation()));
        assertEquals(1, mac.getIdentifiers().stream().filter(identifier -> identifier == mac.getLocation()).count());
        PDUSequence sequence = sequence(hex(HEADER), hex(PAYLOAD), true);
        assertTrue(sequence.getHeader().isValid(), "actual documented header CRC");
        assertTrue(sequence.isValid(), "actual documented packet CRC");
        MotorolaConventionalLocation conventional = assertInstanceOf(MotorolaConventionalLocation.class,
            PDUMessageFactory.create(sequence, 0x123, 1000));
        assertEquals(mac.getReport(), conventional.getReport());
        assertSame(conventional.getLocation(), conventional.getLocation());
        assertSame(conventional.getGeoPosition(), conventional.getGeoPosition());
        assertTrue(conventional.getIdentifiers().contains(conventional.getLocation()));
        assertEquals(1, conventional.getIdentifiers().stream().filter(identifier -> identifier == conventional.getLocation()).count());
        assertEquals(0x012345, conventional.getSource().getValue());
        assertTrue(conventional.toString().contains("hour/date unknown"));
    }

    @Test void preservesFlagsReservedTypesDirectionValidityAndSpeedRanges()
    {
        CorrectedBinaryMessage bits = hex(MAC);
        bits.load(24, 8, 3); //No direction validity, emergency/encrypted call flags.
        MotorolaPttLocation mac = assertInstanceOf(MotorolaPttLocation.class, MacMessageFactory.createMacStructure(bits, 0));
        assertTrue(mac.getReport().emergency());
        assertTrue(mac.getServiceOptions().isEmergency());
        assertTrue(mac.getServiceOptions().isEncrypted());
        assertNull(mac.getReport().headingDegrees());
        bits.load(24, 8, 0x40); //Reserved point type must not become a plotted coordinate.
        assertNull(assertInstanceOf(MotorolaPttLocation.class, MacMessageFactory.createMacStructure(bits, 0)).getLocation());
        assertNull(new MotorolaLocationReport(0, 1, 1, 0xFC, 0).adjustedMinute());
        assertEquals("at least 60 m/s", new MotorolaLocationReport(0, 1, 1, 0, 31).speedDescription());
        assertEquals("greater than 0 to below 2 m/s", new MotorolaLocationReport(0, 1, 1, 0, 1).speedDescription());
        assertFalse(new MotorolaLocationReport(0, 0, 0, 0, 0).validPoint());
    }

    @Test void malformedMacHeaderAndTruncatedBodyRemainOpaque()
    {
        for(String input : new String[]{MAC.substring(0, 32), MAC.replace("A19011", "A19010"), MAC.replace("A19011", "A190D1")})
            assertInstanceOf(OpaqueMacStructure.class, MacMessageFactory.createMacStructure(hex(input), 0));
        assertFalse(MacMessageFactory.createMacStructure(hex(MAC.replace("A190", "A1A4")), 0) instanceof MotorolaPttLocation);
    }

    @Test void conventionalQualificationRequiresExactEnvelopeAndValidPacketIntegrity()
    {
        CorrectedBinaryMessage damaged = hex(PAYLOAD); damaged.flip(40);
        assertFalse(MotorolaConventionalLocation.matches(sequence(hex(HEADER), damaged, true)));
        for(int[] change : new int[][]{{16, 8, 0xA4}, {10, 6, 63}, {59, 5, 9}, {74, 6, 1}})
        {
            CorrectedBinaryMessage header = hex(HEADER); header.load(change[0], change[1], change[2]);
            //Supplied header validity isolates envelope dispatch; packet CRC remains the documented real CRC.
            assertFalse(MotorolaConventionalLocation.matches(sequence(header, hex(PAYLOAD), false)));
        }
        CorrectedBinaryMessage outbound = hex(HEADER); outbound.set(2);
        assertFalse(MotorolaConventionalLocation.matches(sequence(outbound, hex(PAYLOAD), false)));
    }

    @Test void conventionalLocationUsesPacketSourceAndRetainsCurrentVoiceUsers()
    {
        Channel channel = new Channel("Conventional test");
        channel.setDecodeConfiguration(new DecodeConfigP25Conventional());
        P25P1DecoderState state = new P25P1DecoderState(channel);
        var events = new ArrayList<IDecodeEvent>();
        state.addDecodeEventListener(events::add);
        var stateChanges = new ArrayList<State>();
        state.setDecoderStateListener(event -> stateChanges.add(event.getState()));
        var caller = APCO25RadioIdentifier.createFrom(0x012345);
        state.getIdentifierCollection().update(caller);
        state.receive(PDUMessageFactory.create(sequence(hex(HEADER), hex(PAYLOAD), true), 0x123, 1000));
        assertEquals(1, events.stream().filter(event -> event.getEventType() == DecodeEventType.GPS).count());
        PlottableDecodeEvent event = assertInstanceOf(PlottableDecodeEvent.class, events.getFirst());
        assertEquals(12.34535, event.getLocation().getLatitude(), 0.00002);
        assertEquals(90.0, event.getHeading());
        assertNull(event.getLocationDetails(), "a minute within an unknown hour is not seconds since midnight");
        assertTrue(event.getIdentifierCollection().getIdentifiers().contains(caller));
        assertTrue(state.getIdentifierCollection().getIdentifiers().contains(caller), "GPS metadata must not clear the voice caller");
        assertFalse(stateChanges.contains(State.DATA), "GPS metadata must not change voice to DATA state");
    }

    @Test void conventionalLocationDoesNotBecomeATrunkedControlLocation()
    {
        Channel channel = new Channel("Trunked control test");
        channel.setDecodeConfiguration(new DecodeConfigP25Phase1());
        P25P1DecoderState state = new P25P1DecoderState(channel);
        var events = new ArrayList<IDecodeEvent>();
        state.addDecodeEventListener(events::add);
        state.receive(PDUMessageFactory.create(sequence(hex(HEADER), hex(PAYLOAD), true), 0x123, 1000));
        assertTrue(events.stream().noneMatch(event -> event.getEventType() == DecodeEventType.GPS));
    }

    private static void checkPoint(MotorolaLocationReport report)
    {
        assertTrue(report.validPoint());
        assertEquals(12.34535, report.latitude(), 0.00002);
        assertEquals(-24.66886, report.longitude(), 0.00003);
        assertEquals(17, report.adjustedMinute());
        assertEquals(30, report.adjustedSecond());
        assertEquals(90.0, report.headingDegrees());
        assertEquals(5, report.speedCode());
        assertEquals("8 to below 10 m/s", report.speedDescription());
        assertFalse(report.emergency());
    }
    private static CorrectedBinaryMessage hex(String hex) { return CorrectedBinaryMessage.loadHex(hex); }
    private static PDUSequence sequence(CorrectedBinaryMessage header, CorrectedBinaryMessage payload, boolean validateHeader)
    {
        PDUSequence sequence = new PDUSequence(validateHeader ? PDUHeaderFactory.getPDUHeader(header) : new PDUHeader(header, true), 1000, 0x123);
        sequence.addDataBlock(new Block(payload.getSubMessage(0, 96)));
        sequence.addDataBlock(new Block(payload.getSubMessage(96, 192)));
        return sequence;
    }
    private static class Block extends DataBlock
    {
        private final BinaryMessage mBits;
        private Block(BinaryMessage bits) { mBits = bits; }
        @Override public BinaryMessage getMessage() { return mBits; }
        @Override public int getBitErrorsCount() { return 0; }
        @Override public boolean isValid() { return true; }
    }
}
