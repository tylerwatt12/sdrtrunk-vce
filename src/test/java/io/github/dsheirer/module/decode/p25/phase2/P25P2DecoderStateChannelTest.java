/* Copyright (C) 2026 Dennis Sheirer. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.dsheirer.module.decode.p25.phase2;

import io.github.dsheirer.bits.CorrectedBinaryMessage;
import io.github.dsheirer.bits.IntField;
import io.github.dsheirer.controller.channel.Channel;
import io.github.dsheirer.identifier.patch.PatchGroupManager;
import io.github.dsheirer.module.decode.event.IDecodeEvent;
import io.github.dsheirer.module.decode.p25.P25TrafficChannelManager;
import io.github.dsheirer.module.decode.p25.identifier.channel.APCO25Channel;
import io.github.dsheirer.module.decode.p25.phase1.message.P25FrequencyBand;
import io.github.dsheirer.module.decode.p25.phase2.enumeration.DataUnitID;
import io.github.dsheirer.module.decode.p25.phase2.message.mac.MacMessage;
import io.github.dsheirer.module.decode.p25.phase2.message.mac.structure.DenyResponse;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;

class P25P2DecoderStateChannelTest
{
    @Test
    void singleSlotBandKeepsCarrierWhileEventsRetainTheDecoderTimeslot()
    {
        for(int timeslot = 1; timeslot <= 2; timeslot++)
        {
            StateProbe state = state(timeslot);
            APCO25Channel channel = APCO25Channel.create(0, 135);
            channel.setFrequencyBand(new P25FrequencyBand(0, 851_006_250L, -45_000_000L,
                6_250L, 12_500, 1));
            state.setCurrentChannel(channel);

            assertSame(channel, state.currentChannel());
            //The band describes carriers; the decoder/event separately identifies the actual slot.
            assertEquals(1, state.currentChannel().getTimeslot());
            assertEvent(state, timeslot, 851_850_000L);
        }
    }

    @Test
    void twoSlotBandSelectsEitherDecoderSlotWithoutChangingCarrier()
    {
        for(int channelNumber: new int[]{134, 135})
        {
            for(int timeslot = 1; timeslot <= 2; timeslot++)
            {
                StateProbe state = state(timeslot);
                APCO25Channel channel = APCO25Channel.create(0, channelNumber);
                channel.setFrequencyBand(new P25FrequencyBand(0, 851_000_000L, -45_000_000L,
                    12_500L, 12_500, 2));
                state.setCurrentChannel(channel);

                assertEquals(timeslot, state.currentChannel().getTimeslot());
                assertEquals(133 + timeslot, state.currentChannel().getValue().getChannelNumber());
                assertEvent(state, timeslot, 851_837_500L);
            }
        }
    }

    @Test
    void unknownBandRetainsSlotNumberingAndUnresolvedFrequency()
    {
        StateProbe state = state(2);
        state.setCurrentChannel(APCO25Channel.create(0, 134));

        assertEquals(135, state.currentChannel().getValue().getChannelNumber());
        assertEvent(state, 2, 0L);
    }

    private static void assertEvent(StateProbe state, int timeslot, long frequency)
    {
        List<IDecodeEvent> events = new ArrayList<>();
        state.addDecodeEventListener(events::add);
        CorrectedBinaryMessage bits = new CorrectedBinaryMessage(80);
        bits.setInt(0x67, IntField.length8(0));
        bits.setInt(0x31, IntField.length8(16));
        bits.setInt(202, IntField.length24(48));
        state.receive(new MacMessage(timeslot, DataUnitID.UNSCRAMBLED_FACCH,
            new CorrectedBinaryMessage(180), 1_100L, new DenyResponse(bits, 0)));

        assertEquals(1, events.size());
        assertEquals(timeslot, events.getFirst().getTimeslot());
        assertSame(state.currentChannel(), events.getFirst().getChannelDescriptor());
        assertEquals(frequency, events.getFirst().getChannelDescriptor().getDownlinkFrequency());
    }

    private static StateProbe state(int timeslot)
    {
        Channel channel = new Channel("Traffic", Channel.ChannelType.TRAFFIC);
        DecodeConfigP25Phase2 config = new DecodeConfigP25Phase2();
        config.setTrafficChannelPoolSize(0);
        channel.setDecodeConfiguration(config);
        return new StateProbe(channel, timeslot);
    }

    private static class StateProbe extends P25P2DecoderState
    {
        StateProbe(Channel channel, int timeslot)
        {
            super(channel, timeslot, new P25TrafficChannelManager(channel), new PatchGroupManager());
        }

        APCO25Channel currentChannel()
        {
            return (APCO25Channel)getCurrentChannel();
        }
    }
}
