/* Copyright (C) 2026. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.dsheirer.module.decode.p25.phase1;

import static org.junit.jupiter.api.Assertions.*;
import io.github.dsheirer.bits.BinaryMessage;
import io.github.dsheirer.bits.CorrectedBinaryMessage;
import io.github.dsheirer.bits.IntField;
import io.github.dsheirer.controller.channel.Channel;
import io.github.dsheirer.dsp.symbol.Dibit;
import io.github.dsheirer.module.decode.event.DecodeEventType;
import io.github.dsheirer.module.decode.event.IDecodeEvent;
import io.github.dsheirer.module.decode.p25.P25TrafficChannelManager;
import io.github.dsheirer.module.decode.p25.phase1.message.SymbolMessage;
import io.github.dsheirer.module.decode.p25.phase1.message.lc.LinkControlWordFactory;
import io.github.dsheirer.module.decode.p25.phase1.message.lc.l3harris.*;
import io.github.dsheirer.module.decode.p25.phase1.message.tsbk.*;
import io.github.dsheirer.module.decode.p25.phase1.message.tsbk.harris.L3HarrisRepeaterMessage;
import io.github.dsheirer.module.decode.p25.phase1.message.tsbk.harris.osp.L3HarrisEmergencyCancellation;
import io.github.dsheirer.module.decode.p25.reference.Direction;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/** Independent literal fields and ideal-symbol factory transport; not a radio recording. */
class HarrisVendorSignalingTest
{
    @Test void explicitHarrisVoiceAndUpdateUseTheirOwnLayouts()
    {
        var voice=assertInstanceOf(LCHarrisGroupVoiceChannelUser.class,LinkControlWordFactory.create(
            CorrectedBinaryMessage.loadHex("00A483001234010203"),1000,false));
        assertEquals(0x1234,voice.getGroupAddress().getValue());
        assertEquals(0x010203,voice.getSourceAddress().getValue());
        assertTrue(voice.getServiceOptions().isEmergency());
        var update=assertInstanceOf(LCHarrisGroupVoiceChannelUpdate.class,LinkControlWordFactory.create(
            CorrectedBinaryMessage.loadHex("02A41234ABCDAABBCC"),1000,false));
        assertEquals(0x1234,update.getGroupAddress().getValue());
        assertEquals("AABBCC",update.getOpaqueTail());
        assertEquals(0xA,update.getChannel().getFrequencyBandIdentifiers()[0]);
        assertFalse(LinkControlWordFactory.create(CorrectedBinaryMessage.loadHex("02001234ABCDAABBCC"),1000,false)
            instanceof LCHarrisGroupVoiceChannelUpdate);
    }

    @Test void workingControlVoiceFramePublishesBothAddressesWithConciseDetails()
    {
        var channel=new Channel("Harris passive traffic",Channel.ChannelType.TRAFFIC);
        channel.setDecodeConfiguration(new DecodeConfigP25Phase1());
        var manager=new P25TrafficChannelManager(channel);
        var state=new P25P1DecoderState(channel,manager);
        var events=new ArrayList<IDecodeEvent>();state.addDecodeEventListener(events::add);
        var states=new ArrayList<io.github.dsheirer.channel.state.DecoderStateEvent>();state.setDecoderStateListener(states::add);
        var word=LinkControlWordFactory.create(CorrectedBinaryMessage.loadHex("0AA45AFFFFFC102030"),1000,false);
        word.setValid(true);state.receive(P25P1HarrisGpsLifecycleTest.ldu(word,1000,0x293));
        assertEquals(1,events.size());assertEquals(DecodeEventType.RESPONSE,events.getFirst().getEventType());
        assertEquals(0xFFFFFC,events.getFirst().getIdentifierCollection().getFromIdentifier().getValue());
        assertEquals(0x102030,events.getFirst().getIdentifierCollection().getToIdentifier().getValue());
        assertEquals("L3Harris working-channel control (opcode 10)",events.getFirst().getDetails());
        assertTrue(word.toString().contains("CONTEXT DEPENDENT"));
        assertTrue(word.toString().contains("UNK:5A"));
        assertTrue(states.stream().noneMatch(e -> e.getEvent() == io.github.dsheirer.channel.state.DecoderStateEvent.Event.END));
        word.getMessage().set(0);state.receive(P25P1HarrisGpsLifecycleTest.ldu(word,1100,0x293));assertEquals(1,events.size());
        state.dispose();manager.dispose();
    }

    @Test void realTsbkFactoryDistinguishesRepeaterDirectionsAndCancellationSentinel()
    {
        var request=assertInstanceOf(L3HarrisRepeaterMessage.class,decode("ACA41234102030000000",Direction.INBOUND));
        var response=assertInstanceOf(L3HarrisRepeaterMessage.class,decode("ACA41234AABBCCDDEEFF",Direction.OUTBOUND));
        var activate=assertInstanceOf(L3HarrisRepeaterMessage.class,decode("ABA41234AABBCCDDEEFF",Direction.INBOUND));
        assertEquals(Direction.INBOUND,request.getDirection());assertTrue(request.isAvailabilityRequest());
        assertEquals(0x102030,request.getIdentifiers().getFirst().getValue());
        assertEquals("AABBCCDDEEFF",response.getOpaqueTail());assertEquals(response.getOpaqueTail(),activate.getOpaqueTail());
        assertTrue(response.getIdentifiers().isEmpty());
        assertEquals(Direction.OUTBOUND,response.getDirection());
        assertFalse(decode("AB001234AABBCCDDEEFF",Direction.INBOUND) instanceof L3HarrisRepeaterMessage);
        assertFalse(decode("ABA41234AABBCCDDEEFF",Direction.OUTBOUND) instanceof L3HarrisRepeaterMessage);
        var cancel=assertInstanceOf(L3HarrisEmergencyCancellation.class,decode("A2A4AABBCC1234FFFFFD",Direction.OUTBOUND));
        assertTrue(cancel.hasCancellationSentinel());assertEquals("AABBCC",cancel.getOpaquePrefix());
        assertEquals(0x1234,cancel.getGroupAddress().getValue());
        var invalid=assertInstanceOf(L3HarrisEmergencyCancellation.class,decode("A2A4AABBCC1234FFFFFC",Direction.OUTBOUND));
        assertFalse(invalid.hasCancellationSentinel());
        var channel=new Channel("Harris passive control");channel.setDecodeConfiguration(new DecodeConfigP25Phase1());
        var manager=new P25TrafficChannelManager(channel);var state=new P25P1DecoderState(channel,manager);
        var events=new ArrayList<IDecodeEvent>();state.addDecodeEventListener(events::add);
        state.receive(cancel);state.receive(invalid);state.receive(request);state.receive(response);state.receive(activate);
        assertEquals(List.of(DecodeEventType.STATUS,DecodeEventType.REQUEST,DecodeEventType.RESPONSE,DecodeEventType.REQUEST),
            events.stream().map(IDecodeEvent::getEventType).toList());
        cancel.setValid(false);state.receive(cancel);assertEquals(4,events.size());
        state.dispose();manager.dispose();
    }

    public static TSBKMessage decode(String body,Direction direction)
    {
        var bits=CorrectedBinaryMessage.loadHex(body+"0000");int crc=0;
        for(int i=0;i<80;i++)
        {
            boolean feedback=((crc&0x8000)!=0)^bits.get(i);crc=(crc<<1)&0xFFFF;if(feedback)crc^=0x1021;
        }
        bits.setInt(crc^0xFFFF,IntField.length16(80));
        int[][] transitions={{2,12,1,15},{14,0,13,3},{9,7,10,4},{5,11,6,8}};
        var coded=new BinaryMessage(196);int state=0;
        for(int i=0;i<49;i++)
        {
            int next=i<48?bits.getInt(i*2,i*2+1):0;int symbol=transitions[state][next];
            for(int b=0;b<4;b++)if((symbol&(8>>b))!=0)coded.set(i*4+b);state=next;
        }
        P25P1Interleave.interleaveData(coded,0,196);var symbols=new SymbolMessage(98);
        for(int i=0;i<98;i++)symbols.add(Dibit.fromValue(coded.getInt(i*2,i*2+1)).getIdealPhase());
        return TSBKMessageFactory.create(direction,P25P1DataUnitID.TRUNKING_SIGNALING_BLOCK_1,symbols,0x293,1000);
    }
}
