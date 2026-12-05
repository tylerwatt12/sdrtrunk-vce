/* Copyright (C) 2026. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.dsheirer.module.decode.p25.phase2;

import static org.junit.jupiter.api.Assertions.*;
import io.github.dsheirer.bits.CorrectedBinaryMessage;
import io.github.dsheirer.bits.IntField;
import io.github.dsheirer.controller.channel.Channel;
import io.github.dsheirer.identifier.patch.PatchGroupManager;
import io.github.dsheirer.module.decode.event.IDecodeEvent;
import io.github.dsheirer.module.decode.event.LocationDetails;
import io.github.dsheirer.module.decode.event.PlottableDecodeEvent;
import io.github.dsheirer.module.decode.p25.P25TrafficChannelManager;
import io.github.dsheirer.module.decode.p25.phase2.enumeration.DataUnitID;
import io.github.dsheirer.module.decode.p25.phase2.message.mac.MacMessage;
import io.github.dsheirer.module.decode.p25.phase2.message.mac.structure.l3harris.L3HarrisTalkerGpsLocation;
import java.util.ArrayList;
import org.junit.jupiter.api.Test;

class P25P2HarrisGpsStateTest
{
    @Test void qualifiedActiveSacchCarriesFixCourseSpeedAndStatusWithoutInventingAnOwner()
    {
        var channel=new Channel("Harris GPS traffic",Channel.ChannelType.TRAFFIC);
        channel.setDecodeConfiguration(new DecodeConfigP25Phase2());
        var manager=new P25TrafficChannelManager(channel);var state=new P25P2DecoderState(channel,1,manager,new PatchGroupManager());
        var events=new ArrayList<IDecodeEvent>();state.addDecodeEventListener(events::add);
        state.receive(gps(DataUnitID.SCRAMBLED_SACCH,4,1,"17",1000));
        assertEquals(1,events.size());var event=assertInstanceOf(PlottableDecodeEvent.class,events.getFirst());
        assertTrue(event.isValidLocation());assertEquals(90.0,event.getHeading());assertEquals(12.3*1.852,event.getSpeed(),1e-9);
        assertEquals(60,event.getLocationDetails().secondsSinceMidnight());
        assertNull(event.getLocationDetails().inferredFixTimestampMs());
        assertNull(event.getIdentifierCollection().getFromIdentifier());
        assertTrue(event.getDetails().contains("satellites 7"));
        state.receive(gps(DataUnitID.UNSCRAMBLED_SACCH,4,1,"47",1100));
        var nofix=assertInstanceOf(PlottableDecodeEvent.class,events.getLast());
        assertEquals(LocationDetails.FixQuality.NO_FIX,nofix.getLocationDetails().quality());assertFalse(nofix.isValidLocation());
        assertTrue(nofix.getDetails().contains("emergency active"));
        for(var duid:new DataUnitID[]{DataUnitID.UNSCRAMBLED_FACCH,DataUnitID.UNSCRAMBLED_LCCH})
            state.receive(gps(duid,4,1,"17",1200));
        state.receive(gps(DataUnitID.SCRAMBLED_SACCH,3,1,"17",1300));
        state.receive(gps(DataUnitID.SCRAMBLED_SACCH,4,2,"17",1400));
        assertEquals(2,events.size());state.dispose();manager.dispose();
    }

    @Test void motorolaPointNeedsActiveTrafficSacchAndKeepsItsOwnRadioGroupAndRange()
    {
        var channel=new Channel("Motorola GPS traffic",Channel.ChannelType.TRAFFIC);
        channel.setDecodeConfiguration(new DecodeConfigP25Phase2());
        var manager=new P25TrafficChannelManager(channel);var state=new P25P2DecoderState(channel,1,manager,new PatchGroupManager());
        var events=new ArrayList<IDecodeEvent>();state.addDecodeEventListener(events::add);
        state.setCurrentFrequency(851012500L);
        var point=new io.github.dsheirer.module.decode.p25.phase2.message.mac.structure.motorola.MotorolaPttLocation(
            CorrectedBinaryMessage.loadHex("A19011202468012345118ECE918AD44645"),0);
        for(var duid:new DataUnitID[]{DataUnitID.UNSCRAMBLED_FACCH,DataUnitID.UNSCRAMBLED_LCCH})
            state.receive(point(duid,4,point));
        state.receive(point(DataUnitID.UNSCRAMBLED_SACCH,3,point));
        assertTrue(events.isEmpty());
        state.receive(point(DataUnitID.UNSCRAMBLED_SACCH,4,point));
        assertEquals(1,events.size());
        var event=assertInstanceOf(PlottableDecodeEvent.class,events.getFirst());
        assertEquals(0x012345,event.getIdentifierCollection().getFromIdentifier().getValue());
        assertEquals(0x2468,event.getIdentifierCollection().getToIdentifier().getValue());
        assertTrue(event.isValidLocation());assertEquals(90.0,event.getHeading());assertNull(event.getLocationDetails());
        assertTrue(event.getDetails().contains("8 to below 10 m/s"));
        assertTrue(event.getDetails().contains("hour/date unknown"));
        assertEquals(0x012345,state.getIdentifierCollection().getFromIdentifier().getValue());
        assertEquals(0x2468,state.getIdentifierCollection().getToIdentifier().getValue());
        var accepted=manager.processP2TrafficVoice(851012500L,1,1100);
        assertNotNull(accepted);assertEquals(0x012345,accepted.attribution().source().getValue());
        var old=new io.github.dsheirer.module.decode.p25.phase2.message.mac.structure.motorola.MotorolaPttLocation(
            CorrectedBinaryMessage.loadHex("A19011202468023456118ECE918AD44645"),0);
        var oldBody=new CorrectedBinaryMessage(180);oldBody.setInt(4,IntField.length3(0));
        state.receive(new MacMessage(1,DataUnitID.UNSCRAMBLED_SACCH,oldBody,900,old));
        assertEquals(0x012345,state.getIdentifierCollection().getFromIdentifier().getValue());
        assertEquals(0x012345,manager.processP2TrafficVoice(851012500L,1,1200).attribution().source().getValue());
        state.dispose();manager.dispose();
    }

    private static MacMessage point(DataUnitID duid,int pdu,io.github.dsheirer.module.decode.p25.phase2.message.mac.structure.MacStructure structure)
    {
        var body=new CorrectedBinaryMessage(180);body.setInt(pdu,IntField.length3(0));
        return new MacMessage(1,duid,body,1000,structure);
    }

    private static MacMessage gps(DataUnitID duid,int pdu,int slot,String status,long timestamp)
    {
        var structure=new L3HarrisTalkerGpsLocation(CorrectedBinaryMessage.loadHex("AAA41100001E2800008F4A003C847B03"+status),0);
        var body=new CorrectedBinaryMessage(180);body.setInt(pdu,IntField.length3(0));
        return new MacMessage(slot,duid,body,timestamp,structure);
    }
}
