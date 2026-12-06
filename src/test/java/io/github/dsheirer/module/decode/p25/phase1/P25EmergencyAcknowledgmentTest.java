/* Copyright (C) 2026. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.dsheirer.module.decode.p25.phase1;

import static org.junit.jupiter.api.Assertions.*;
import io.github.dsheirer.bits.CorrectedBinaryMessage;
import io.github.dsheirer.bits.BinaryMessage;
import io.github.dsheirer.edac.CRCP25;
import io.github.dsheirer.message.IMessage;
import io.github.dsheirer.message.SyncLossMessage;
import io.github.dsheirer.protocol.Protocol;
import io.github.dsheirer.module.decode.p25.phase2.message.SuperFrameFragment;
import io.github.dsheirer.module.decode.p25.phase2.message.mac.MacMessageFactory;
import io.github.dsheirer.module.decode.p25.phase2.timeslot.AbstractSignalingTimeslot;
import io.github.dsheirer.module.decode.p25.phase2.timeslot.Timeslot;
import io.github.dsheirer.module.decode.p25.phase2.timeslot.ScramblingSequence;
import io.github.dsheirer.controller.channel.Channel;
import io.github.dsheirer.identifier.patch.PatchGroupManager;
import io.github.dsheirer.module.decode.event.DecodeEventType;
import io.github.dsheirer.module.decode.event.IDecodeEvent;
import io.github.dsheirer.module.decode.p25.P25TrafficChannelManager;
import io.github.dsheirer.module.decode.p25.phase2.*;
import io.github.dsheirer.module.decode.p25.phase2.enumeration.DataUnitID;
import io.github.dsheirer.module.decode.p25.phase2.message.mac.MacMessage;
import io.github.dsheirer.module.decode.p25.phase2.message.mac.structure.*;
import io.github.dsheirer.module.decode.p25.phase2.message.mac.structure.motorola.MotorolaAcknowledgeResponse;
import io.github.dsheirer.module.decode.p25.reference.Direction;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

class P25EmergencyAcknowledgmentTest
{
    //Constructed standard §3.14 Figures48–49 fields. CRC-16 C60C covers exactly the 22 information octets (§4.7).
    private static final String ACK_BASE = "E012182712345678010203ABCDE123789ABC";
    private static final String ACK_TAIL = "100AFFFFFC123456C60C";
    @Test void phase1FactoryStateDistinguishesNetworkAcknowledgmentFromDirectAlarmAndOrdinaryAck()
    {
        var channel=new Channel("Synthetic acknowledgments");channel.setDecodeConfiguration(new DecodeConfigP25Phase1());
        var manager=new P25TrafficChannelManager(channel);var state=new P25P1DecoderState(channel,manager);
        var events=new ArrayList<IDecodeEvent>();state.addDecodeEventListener(events::add);
        state.receive(HarrisVendorSignalingTest.decode("A0002700000000123456",Direction.OUTBOUND));
        state.receive(HarrisVendorSignalingTest.decode("A0000000000000123456",Direction.OUTBOUND));
        state.receive(HarrisVendorSignalingTest.decode("88902700000000123456",Direction.OUTBOUND));
        state.receive(HarrisVendorSignalingTest.decode("A7000000123410123456",Direction.INBOUND));
        assertEquals(List.of(DecodeEventType.EMERGENCY_ALARM_ACKNOWLEDGED,DecodeEventType.RESPONSE,
            DecodeEventType.ACKNOWLEDGE,DecodeEventType.EMERGENCY),events.stream().map(IDecodeEvent::getEventType).toList());
        assertEquals(0x123456,events.getFirst().getIdentifierCollection().getToIdentifier().getValue());
        assertTrue(events.getFirst().getDetails().contains("acknowledged by network"));
        var bad=HarrisVendorSignalingTest.decode("A0002700000000123456",Direction.OUTBOUND);
        bad.setValid(false);state.receive(bad);bad.setValid(true);bad.getMessage().set(1);state.receive(bad);
        assertEquals(4,events.size());state.dispose();manager.dispose();
    }

    @Test void phase2StandardFneServicesUseInboundNamespaceForBothAddressForms()
    {
        var channel=new Channel("Synthetic TDMA acknowledgments");channel.setDecodeConfiguration(new DecodeConfigP25Phase2());
        var manager=new P25TrafficChannelManager(channel);var state=new P25P2DecoderState(channel,0,manager,new PatchGroupManager());
        var events=new ArrayList<IDecodeEvent>();state.addDecodeEventListener(events::add);
        var shortBits=CorrectedBinaryMessage.loadHex("602700000000123456");
        var shortAck=new AcknowledgeResponseFNEAbbreviated(shortBits,0);
        assertEquals(0x27,shortAck.getServiceTypeValue());
        assertTrue(shortAck.isEmergencyAlarmAcknowledgment());
        state.receive(mac(shortAck,1000));
        var extended = new AcknowledgeResponseFNEExtended(bits(ACK_BASE), 0);
        assertFalse(extended.isComplete());
        state.receive(mac(extended,1050));
        assertEquals(1,events.size(), "an incomplete extended ACK must not emit an anonymous event");
        extended.addContinuationMessage(new MultiFragmentContinuationMessage(bits(ACK_TAIL),0));
        assertTrue(extended.hasValidCombinedCrc());
        state.receive(mac(extended,1100));
        state.receive(mac(new AcknowledgeResponseFNEAbbreviated(CorrectedBinaryMessage.loadHex("600000000000123456"),0),1200));
        state.receive(mac(new MotorolaAcknowledgeResponse(CorrectedBinaryMessage.loadHex("A8900A27000000123456"),0),1300));
        assertEquals(List.of(DecodeEventType.EMERGENCY_ALARM_ACKNOWLEDGED,DecodeEventType.EMERGENCY_ALARM_ACKNOWLEDGED,
            DecodeEventType.ACKNOWLEDGE,DecodeEventType.ACKNOWLEDGE),events.stream().map(IDecodeEvent::getEventType).toList());
        assertEquals(0x123456,events.get(1).getIdentifierCollection().getToIdentifier().getValue());
        var invalid=mac(shortAck,1400);invalid.setValid(false);state.receive(invalid);assertEquals(4,events.size());
        state.dispose();manager.dispose();
    }

    @Test void extendedAckEmitsOnceAfterCompleteValidContinuationOnBothProductionRoutes()
    {
        for(int[] route : new int[][]{{1,1}, {2,2}, {1,2}})
        {
            try(var pipeline = new AckPipeline(route[0]))
            {
                pipeline.feed(ACK_BASE, route[0], 1000);
                assertTrue(pipeline.events.isEmpty());
                pipeline.feed(ACK_TAIL, route[1], 1100);
                assertEquals(1,pipeline.events.size());
                assertEquals(DecodeEventType.EMERGENCY_ALARM_ACKNOWLEDGED,pipeline.events.getFirst().getEventType());
                assertEquals(0x123456,pipeline.events.getFirst().getIdentifierCollection().getToIdentifier().getValue());
                assertEquals(2,pipeline.events.getFirst().getIdentifierCollection().getIdentifiers().stream()
                    .filter(id -> id instanceof io.github.dsheirer.identifier.radio.RadioIdentifier).count());
                pipeline.feed(ACK_TAIL, route[1], 1200);
                assertEquals(1,pipeline.events.size(), "an orphan/repeated continuation must not produce a second ACK");
            }
        }
    }

    @Test void combinedCrcExcludesPduEnvelopesNacAndFollowingPackedFiller()
    {
        for(String filler : List.of("0808AAAAAAAAAAAA", "0808555555555555"))
        {
            try(var pipeline = new AckPipeline(1))
            {
                pipeline.feed(ACK_BASE,1,1000);
                pipeline.feed(ACK_TAIL+filler,1,1100);
                assertEquals(1,pipeline.events.size());
            }
        }
        //Reserved header values are retained, not treated as a receiver-side rejection rule.
        try(var pipeline = new AckPipeline(1))
        {
            pipeline.feed(ACK_BASE.replace("E012", "E0D2"),1,1000);
            pipeline.feed(ACK_TAIL.replace("100A", "10CA"),1,1100);
            assertEquals(1,pipeline.events.size());
        }
    }

    @Test void missingMalformedOrCorruptCombinedCrcCannotCreateEventsOrIdentifiers()
    {
        for(String tail : List.of("1008FFFFFC123456", "100AFFFFFC1234560000", "100AFFFFFC123456C60D", "100AFFFFFC123457C60C"))
        {
            try(var pipeline = new AckPipeline(1))
            {
                pipeline.feed(ACK_BASE,1,1000);
                assertTrue(pipeline.events.isEmpty());
                pipeline.feed(tail,1,1100);
                assertTrue(pipeline.events.isEmpty(),tail);
                pipeline.feed(ACK_TAIL,1,1200);
                assertTrue(pipeline.events.isEmpty(),"bad transaction retired before orphan continuation");
            }
        }
        var base = new AcknowledgeResponseFNEExtended(bits(ACK_BASE),0);
        base.addContinuationMessage(new MultiFragmentContinuationMessage(bits(ACK_TAIL.substring(0,16)),0));
        assertFalse(base.isComplete(),"a declared ten-octet continuation with only eight actual octets is truncated");
        assertFalse(base.hasValidCombinedCrc());
        assertTrue(base.getIdentifiers().isEmpty());
        for(String first : List.of(ACK_BASE.replace("E01218", "E01216"),ACK_BASE.replace("E012", "E011")))
        {
            try(var pipeline = new AckPipeline(1))
            {
                pipeline.feed(first,1,1000);pipeline.feed(ACK_TAIL,1,1100);
                assertTrue(pipeline.events.isEmpty(),first);
            }
        }
    }

    @Test void invalidOuterPduAndSyncLossRetireOnlyPendingExtendedAck()
    {
        for(boolean syncLoss : new boolean[]{false,true})
        {
            try(var pipeline = new AckPipeline(1))
            {
                pipeline.feed(ACK_BASE,1,1000);
                if(syncLoss) pipeline.processor.receive(new SyncLossMessage(1050,100,Protocol.APCO25_PHASE2));
                else
                {
                    CorrectedBinaryMessage damaged=lcch(ACK_TAIL);damaged.flip(179);
                    assertFalse(CRCP25.crc16Lcch(damaged));
                    pipeline.feed(damaged,1,1050);
                }
                pipeline.feed(ACK_TAIL,1,1100);
                assertTrue(pipeline.events.isEmpty());
                pipeline.feed(ACK_BASE,1,1200);pipeline.feed(ACK_TAIL,1,1300);
                assertEquals(1,pipeline.events.size(),"fresh valid transaction still works");
            }
        }
    }

    @Test void oppositeControlSlotCorruptionRetiresSecondSlotAck()
    {
        try(var pipeline = new AckPipeline(2))
        {
            pipeline.feed(ACK_BASE,2,1000);
            CorrectedBinaryMessage damaged=lcch(ACK_TAIL);damaged.flip(179);
            pipeline.feed(damaged,1,1050);
            pipeline.feed(ACK_TAIL,2,1100);
            assertTrue(pipeline.events.isEmpty(),"an unreadable LCCH can contain the missing tail on either physical slot");
            pipeline.feed(ACK_BASE,2,1200);pipeline.feed(ACK_TAIL,2,1300);
            assertEquals(1,pipeline.events.size());
        }
    }

    @Test void completeOrdinaryExtendedAckKeepsItsAcknowledgmentMeaning()
    {
        CorrectedBinaryMessage first=bits(ACK_BASE);first.load(26,6,0x2C);
        CorrectedBinaryMessage continuation=bits(ACK_TAIL);
        BinaryMessage data=new BinaryMessage(176);
        data.load(0,first.getSubMessage(16,144));data.load(128,continuation.getSubMessage(16,64));
        continuation.load(64,16,checksum(data,176,16,0x11021));
        try(var pipeline=new AckPipeline(1))
        {
            pipeline.feed(first.toHexString(),1,1000);pipeline.feed(continuation.toHexString(),1,1100);
            assertEquals(1,pipeline.events.size());
            assertEquals(DecodeEventType.ACKNOWLEDGE,pipeline.events.getFirst().getEventType());
            assertTrue(pipeline.events.getFirst().getDetails().contains("UNIT REGISTRATION REQUEST"));
        }
    }

    private static CorrectedBinaryMessage bits(String hex) { return CorrectedBinaryMessage.loadHex(hex); }

    private static CorrectedBinaryMessage lcch(String content)
    {
        CorrectedBinaryMessage payload=bits(content);
        assertTrue(payload.size()<=144,"LCCH contains at most eighteen structure octets");
        CorrectedBinaryMessage pdu=new CorrectedBinaryMessage(180);
        pdu.load(8,payload);pdu.load(152,12,0x293);
        pdu.load(164,16,checksum(pdu,164,16,0x11021));
        assertTrue(CRCP25.crc16Lcch(pdu));
        return pdu;
    }

    /** Independent long division with zero augmentation and final complement, per BBAD-A §4.7. */
    private static int checksum(BinaryMessage data,int dataBits,int width,int polynomial)
    {
        int remainder=0;
        for(int bit=0;bit<dataBits+width;bit++)
        {
            remainder=(remainder<<1)|(bit<dataBits&&data.get(bit)?1:0);
            if((remainder&(1<<width))!=0) remainder^=polynomial;
        }
        return remainder^((1<<width)-1);
    }

    private static class AckPipeline implements AutoCloseable
    {
        final P25P2MessageProcessor processor=new P25P2MessageProcessor(false);
        final P25TrafficChannelManager manager;
        final P25P2DecoderState state;
        final ArrayList<IDecodeEvent> events=new ArrayList<>();
        AckPipeline(int slot)
        {
            Channel channel=new Channel("Bounded extended ACK fixture");channel.setDecodeConfiguration(new DecodeConfigP25Phase2());
            manager=new P25TrafficChannelManager(channel);state=new P25P2DecoderState(channel,slot,manager,new PatchGroupManager());
            state.addDecodeEventListener(events::add);
            processor.setMessageListener(message->{if(message!=null)state.receive(message);});
        }
        void feed(String content,int slot,long time) { feed(lcch(content),slot,time); }
        void feed(CorrectedBinaryMessage pdu,int slot,long time)
        {
            List<MacMessage> messages=MacMessageFactory.create(slot,DataUnitID.UNSCRAMBLED_LCCH,pdu,time,152);
            AbstractSignalingTimeslot signaling=new AbstractSignalingTimeslot(new CorrectedBinaryMessage(320),
                DataUnitID.UNSCRAMBLED_LCCH,slot,time)
            {
                @Override public List<MacMessage> getMacMessages(){return messages;}
            };
            processor.receive(new SuperFrameFragment(new CorrectedBinaryMessage(1440),time,new ScramblingSequence())
            {
                @Override public List<Timeslot> getTimeslots(){return List.of(signaling);}
            });
        }
        @Override public void close(){state.dispose();manager.dispose();}
    }

    private static MacMessage mac(MacStructure structure,long timestamp)
    {
        var mac=new MacMessage(0,DataUnitID.UNSCRAMBLED_LCCH,new CorrectedBinaryMessage(180),timestamp,structure);
        mac.setNAC(0x293);return mac;
    }
}
