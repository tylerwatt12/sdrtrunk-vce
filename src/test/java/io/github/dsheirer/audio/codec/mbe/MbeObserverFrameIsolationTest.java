/* Copyright (C) 2026 Dennis Sheirer. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.dsheirer.audio.codec.mbe;

import static org.junit.jupiter.api.Assertions.*;
import io.github.dsheirer.bits.BinaryMessage;
import io.github.dsheirer.bits.CorrectedBinaryMessage;
import io.github.dsheirer.module.decode.p25.phase1.message.ldu.LDU1Message;
import io.github.dsheirer.module.decode.p25.phase2.timeslot.Voice2Timeslot;
import io.github.dsheirer.module.decode.p25.phase2.timeslot.Voice4Timeslot;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

class MbeObserverFrameIsolationTest
{
    @Test void phaseOneObserverCopiesAreIndependentOfTheDecoderCacheAndItsMonitor() throws Exception
    {
        var ldu = new LDU1Message(pattern(1600), 0x293, 1000);
        List<String> expected = ldu.getIMBEFrames().stream().map(HexFormat.of()::formatHex).toList();
        try(var worker = Executors.newSingleThreadExecutor())
        {
            synchronized(ldu)
            {
                assertEquals(expected, worker.submit(() -> ldu.copyIMBEFrames().stream()
                    .map(HexFormat.of()::formatHex).toList()).get(1, TimeUnit.SECONDS));
            }
        }
        ldu.getIMBEFrames().getFirst()[0] ^= 1;
        assertEquals(expected, ldu.copyIMBEFrames().stream().map(HexFormat.of()::formatHex).toList(),
            "An audio consumer cannot change the observer's recorded frames through the shared cache");
    }

    @Test void bothPhaseTwoFrameLayoutsAvoidTheDecoderMonitorAndReturnIndependentFrames() throws Exception
    {
        for(var timeslot: List.of(new Voice2Timeslot(pattern(320), new BinaryMessage(320), 1, 1000),
            new Voice4Timeslot(pattern(320), new BinaryMessage(320), 2, 1000)))
        {
            List<String> expected = timeslot.getVoiceFrames().stream().map(BinaryMessage::toHexString).toList();
            try(var worker = Executors.newSingleThreadExecutor())
            {
                synchronized(timeslot)
                {
                    assertEquals(expected, worker.submit(() -> timeslot.copyVoiceFrames().stream()
                        .map(BinaryMessage::toHexString).toList()).get(1, TimeUnit.SECONDS));
                }
            }
            timeslot.getVoiceFrames().getFirst().flip(0);
            assertEquals(expected, timeslot.copyVoiceFrames().stream().map(BinaryMessage::toHexString).toList());
        }
    }

    private static CorrectedBinaryMessage pattern(int size)
    {
        var message = new CorrectedBinaryMessage(size);
        for(int bit = 0; bit < size; bit += 3) message.set(bit);
        return message;
    }
}
