/* Copyright (C) 2026. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.dsheirer.module.decode.p25.phase1;

import io.github.dsheirer.bits.CorrectedBinaryMessage;
import io.github.dsheirer.module.decode.p25.phase1.message.lc.LinkControlWord;
import io.github.dsheirer.module.decode.p25.phase1.message.lc.standard.LCChannelIdentifierUpdate;
import io.github.dsheirer.module.decode.p25.phase1.message.lc.standard.LCGroupVoiceChannelUpdate;
import io.github.dsheirer.module.decode.p25.phase1.message.ldu.LDU1Message;
import io.github.dsheirer.module.decode.p25.phase1.message.tdu.TDULCMessage;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class P25P1ProtectedLinkControlBandTest
{
    @Test
    void protectedButFecValidLinkControlCannotSeedOrEnrichTheBandPlan()
    {
        for(boolean terminator: new boolean[]{false, true})
        {
            var processor = new P25P1MessageProcessor(false);
            processor.setMessageListener(message -> {});
            receive(processor, band(true), terminator, 1000);
            receive(processor, band(true), terminator, 1001);
            var unknown = update(false);
            receive(processor, unknown, terminator, 1002);
            assertEquals(0, unknown.getChannelA().getDownlinkFrequency());

            receive(processor, band(false), terminator, 1100);
            receive(processor, band(false), terminator, 1101);
            var clear = update(false);
            receive(processor, clear, terminator, 1102);
            assertEquals(851_018_750, clear.getChannelA().getDownlinkFrequency());
            var ciphertext = update(true);
            receive(processor, ciphertext, terminator, 1103);
            assertEquals(0, ciphertext.getChannelA().getDownlinkFrequency());
        }
    }

    private static LinkControlWord band(boolean protectedWord)
    {
        var bits = new CorrectedBinaryMessage(72);
        bits.load(0, 8, protectedWord ? 0xD8 : 0x58);
        bits.load(12, 9, 100); //12.5 kHz bandwidth
        bits.load(30, 10, 100); //12.5 kHz spacing
        bits.load(40, 32, 851_006_250 / 5);
        var word = new LCChannelIdentifierUpdate(bits);
        word.setValid(true); //Independent outer FEC admission is held constant by this decoded-LC fixture.
        return word;
    }

    private static LCGroupVoiceChannelUpdate update(boolean protectedWord)
    {
        var bits = new CorrectedBinaryMessage(72);
        bits.load(0, 8, protectedWord ? 0xC2 : 0x42);
        bits.load(12, 12, 1);
        bits.load(24, 16, 111);
        var word = new LCGroupVoiceChannelUpdate(bits);
        word.setValid(true);
        return word;
    }

    private static void receive(P25P1MessageProcessor processor, LinkControlWord word, boolean terminator, long time)
    {
        if(terminator) processor.receive(new TDULCMessage(new CorrectedBinaryMessage(288), 0x123, time)
        {
            @Override public LinkControlWord getLinkControlWord() { return word; }
        });
        else processor.receive(new LDU1Message(new CorrectedBinaryMessage(1568), 0x123, time)
        {
            @Override public LinkControlWord getLinkControlWord() { return word; }
        });
    }
}
