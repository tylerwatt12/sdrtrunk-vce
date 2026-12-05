/* Copyright (C) 2026. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.dsheirer.module.decode.p25.phase1;

import static org.junit.jupiter.api.Assertions.*;
import io.github.dsheirer.bits.CorrectedBinaryMessage;
import io.github.dsheirer.bits.IntField;
import io.github.dsheirer.controller.channel.Channel;
import io.github.dsheirer.identifier.patch.PatchGroupManager;
import io.github.dsheirer.module.decode.event.DecodeEventType;
import io.github.dsheirer.module.decode.event.IDecodeEvent;
import io.github.dsheirer.module.decode.p25.P25TrafficChannelManager;
import io.github.dsheirer.module.decode.p25.phase1.message.tsbk.Opcode;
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
        assertEquals(Opcode.ISP_EMERGENCY_ALARM_REQUEST,shortAck.getAcknowledgedService());
        state.receive(mac(shortAck,1000));
        var extendedBits=new CorrectedBinaryMessage(180);extendedBits.setInt(0xE0,IntField.length8(0));
        extendedBits.setInt(18,IntField.length6(10));extendedBits.setInt(22,IntField.length8(16));
        extendedBits.setInt(0x27,IntField.length6(26));extendedBits.setInt(0x789ABC,IntField.length24(120));
        var extended=new AcknowledgeResponseFNEExtended(extendedBits,0);
        var continuation=new CorrectedBinaryMessage(64);continuation.setInt(8,IntField.length6(10));
        continuation.setInt(0x123456,IntField.length24(40));
        extended.addContinuationMessage(new MultiFragmentContinuationMessage(continuation,0));
        state.receive(mac(extended,1100));
        state.receive(mac(new AcknowledgeResponseFNEAbbreviated(CorrectedBinaryMessage.loadHex("600000000000123456"),0),1200));
        state.receive(mac(new MotorolaAcknowledgeResponse(CorrectedBinaryMessage.loadHex("A8900A27000000123456"),0),1300));
        assertEquals(List.of(DecodeEventType.EMERGENCY_ALARM_ACKNOWLEDGED,DecodeEventType.EMERGENCY_ALARM_ACKNOWLEDGED,
            DecodeEventType.ACKNOWLEDGE,DecodeEventType.ACKNOWLEDGE),events.stream().map(IDecodeEvent::getEventType).toList());
        assertEquals(0x123456,events.get(1).getIdentifierCollection().getToIdentifier().getValue());
        var invalid=mac(shortAck,1400);invalid.setValid(false);state.receive(invalid);assertEquals(4,events.size());
        state.dispose();manager.dispose();
    }

    private static MacMessage mac(MacStructure structure,long timestamp)
    {
        var mac=new MacMessage(0,DataUnitID.UNSCRAMBLED_LCCH,new CorrectedBinaryMessage(180),timestamp,structure);
        mac.setNAC(0x293);return mac;
    }
}
