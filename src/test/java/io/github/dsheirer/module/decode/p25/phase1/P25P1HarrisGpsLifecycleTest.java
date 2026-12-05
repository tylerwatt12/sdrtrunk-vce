/* Copyright (C) 2026. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.dsheirer.module.decode.p25.phase1;

import static org.junit.jupiter.api.Assertions.*;

import io.github.dsheirer.bits.CorrectedBinaryMessage;
import io.github.dsheirer.message.IMessage;
import io.github.dsheirer.module.decode.p25.phase1.message.hdu.HDUMessage;
import io.github.dsheirer.module.decode.p25.phase1.message.lc.LinkControlWord;
import io.github.dsheirer.module.decode.p25.phase1.message.lc.LinkControlWordFactory;
import io.github.dsheirer.module.decode.p25.phase1.message.lc.l3harris.LCHarrisTalkerGPSComplete;
import io.github.dsheirer.module.decode.p25.phase1.message.lc.standard.LCGroupVoiceChannelUser;
import io.github.dsheirer.module.decode.p25.phase1.message.ldu.LDU1Message;
import io.github.dsheirer.module.decode.p25.phase1.message.tdu.TDUMessage;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

class P25P1HarrisGpsLifecycleTest
{
    static LinkControlWord word(int opcode, boolean first)
    {
        var w=LinkControlWordFactory.create(CorrectedBinaryMessage.loadHex(String.format("%02XA4",opcode)+
            (first?"04D28C2809C4A2":"50517F00000095")),1000,false);
        w.setValid(true);return w;
    }
    static LCGroupVoiceChannelUser source(int radio,int group)
    {
        var bits=new CorrectedBinaryMessage(72);bits.load(32,16,group);bits.load(48,24,radio);
        var w=new LCGroupVoiceChannelUser(bits,900,false);w.setValid(true);return w;
    }
    static LDU1Message ldu(LinkControlWord word,long time,int nac)
    {
        return new LDU1Message(new CorrectedBinaryMessage(1568),nac,time)
        {
            @Override public LinkControlWord getLinkControlWord(){return word;}
        };
    }
    static List<LCHarrisTalkerGPSComplete> capture(P25P1MessageProcessor processor)
    {
        var results=new ArrayList<LCHarrisTalkerGPSComplete>();
        processor.setMessageListener(m->{if(m instanceof LCHarrisTalkerGPSComplete gps)results.add(gps);});
        return results;
    }
    @Test void actualFactoryProcessorPathAssemblesBothParitiesUnderAnEstablishedRadio()
    {
        for(int opcode:new int[]{42,44})
        {
            var p=new P25P1MessageProcessor();var reports=capture(p);
            p.receive(ldu(word(opcode,true),1000,1));p.receive(ldu(word(opcode+1,false),1100,1));
            assertTrue(reports.isEmpty(),"A source-less pair cannot establish identity");
            p.receive(ldu(source(101,100),1200,1));
            p.receive(ldu(word(opcode,true),1300,1));
            p.receive(ldu(source(101,100),1400,1));
            p.receive(ldu(word(opcode+1,false),1500,1));
            assertEquals(1,reports.size());assertTrue(reports.getFirst().isValid());
            assertEquals(86399000,reports.getFirst().getTimestampMs());
        }
    }
    @Test void harrisGroupVoiceUserCanAnchorTheSameGpsAndRetainsItsServiceMetadata()
    {
        var p=new P25P1MessageProcessor();var reports=capture(p);
        var voice=LinkControlWordFactory.create(CorrectedBinaryMessage.loadHex("00A483001234010203"),900,false);
        voice.setValid(true);
        p.receive(ldu(voice,900,1));p.receive(ldu(word(42,true),1000,1));p.receive(ldu(word(43,false),1100,1));
        assertEquals(1,reports.size());assertEquals(0x010203,reports.getFirst().getSourceRadio().getValue());
        assertTrue(reports.getFirst().getReport().eventDescription().contains("satellites 5"));
    }

    @Test void signalingEndpointsCannotEstablishOrReplaceAGpsTalker()
    {
        var p=new P25P1MessageProcessor();var reports=capture(p);
        var infrastructure=LinkControlWordFactory.create(CorrectedBinaryMessage.loadHex("0AA400FFFFFC000123"),950,false);
        infrastructure.setValid(true);
        p.receive(ldu(infrastructure,950,1));
        p.receive(ldu(word(42,true),1000,1));p.receive(ldu(word(43,false),1100,1));
        assertTrue(reports.isEmpty());
        p.receive(ldu(source(101,100),1200,1));p.receive(ldu(word(42,true),1300,1));
        p.receive(ldu(infrastructure,1400,1));p.receive(ldu(word(43,false),1500,1));
        assertEquals(1,reports.size());assertEquals(101,reports.getFirst().getSourceRadio().getValue());
    }

    @Test void sourceTargetCallAndNacBoundariesCannotJoinDifferentUpdates()
    {
        for(int boundary=0;boundary<8;boundary++)
        {
            var p=new P25P1MessageProcessor();var reports=capture(p);
            p.receive(ldu(source(101,100),900,1));p.receive(ldu(word(42,true),1000,1));
            switch(boundary)
            {
                case 0 -> p.receive(ldu(source(202,100),1050,1));
                case 1 -> p.receive(ldu(source(101,200),1050,1));
                case 2 -> p.receive(ldu(source(0,100),1050,1));
                case 3 -> p.receive(new TDUMessage(new CorrectedBinaryMessage(144),1,1050));
                case 4 -> p.receive(new HDUMessage(new CorrectedBinaryMessage(648),1,1050));
                case 5 -> p.resetForSourceFrequencyChange();
                case 6 -> p.receive(ldu(source(101,100),1050,2));
                case 7 -> {var invalid=word(42,true);invalid.setValid(false);p.receive(ldu(invalid,1050,1));}
            }
            p.receive(ldu(word(43,false),1100,boundary==6?2:1));
            assertTrue(reports.isEmpty(),"Boundary "+boundary+" must retire the pending report");
        }
    }
    @Test void rejectsWrongParityProtectionExpiryBackwardsTimeAndConflictingFirstParts()
    {
        for(int fault=0;fault<6;fault++)
        {
            var p=new P25P1MessageProcessor();var reports=capture(p);
            p.receive(ldu(source(101,100),900,1));
            var a=word(42,true);
            if(fault==0)a.getMessage().set(0);
            p.receive(ldu(a,1000,1));
            if(fault==1)
            {
                var competing=word(42,true);competing.getMessage().flip(18);
                p.receive(ldu(competing,1050,1));
            }
            if(fault==2)p.receive(ldu(word(42,true),2999,1)); // Duplicate cannot extend lifetime.
            var b=word(fault==3?45:43,false);
            if(fault==4)b.getMessage().set(0);
            p.receive(ldu(b,fault==2?3000:fault==5?999:1100,1));
            assertTrue(reports.isEmpty(),"Fault "+fault);
        }
    }
}
