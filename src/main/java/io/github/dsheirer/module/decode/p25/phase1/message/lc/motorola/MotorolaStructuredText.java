/* Copyright (C) 2026 Dennis Sheirer. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.dsheirer.module.decode.p25.phase1.message.lc.motorola;

import io.github.dsheirer.bits.BinaryMessage;

/** Format zero is a separate text report, with no radio identity (APX public reference 1.0, section 4.7). */
public record MotorolaStructuredText(String firstText, String secondText, int value,
                                      int attribute1, int attribute2, int attribute3)
{
    static MotorolaStructuredText decode(BinaryMessage message, int crcOffset)
    {
        if(crcOffset < 4) return null;
        int count = MotorolaTalkerAliasPayload.byteAt(message, 3);
        int firstEnd = 4 + count * 2;
        int secondStart = 2 * (count + 7);
        int attributeOffset = 6 + (byte)(2 * (count - 1));
        if(firstEnd > crcOffset || secondStart > crcOffset || attributeOffset < 0 ||
            attributeOffset + 3 > crcOffset) return null;
        int attributes = MotorolaTalkerAliasPayload.byteAt(message, attributeOffset);
        int value = (MotorolaTalkerAliasPayload.byteAt(message, attributeOffset + 1) << 8) |
            MotorolaTalkerAliasPayload.byteAt(message, attributeOffset + 2);
        return new MotorolaStructuredText(text(message, 4, firstEnd),
            text(message, secondStart, crcOffset - ((crcOffset - secondStart) & 1)), value,
            (attributes >>> 7) & 1, (attributes >>> 6) & 1, (attributes >>> 3) & 7);
    }

    private static String text(BinaryMessage message, int start, int end)
    {
        StringBuilder result = new StringBuilder((end - start) / 2);
        for(int offset = start; offset + 1 < end; offset += 2)
            result.append((char)((MotorolaTalkerAliasPayload.byteAt(message, offset) << 8) |
                MotorolaTalkerAliasPayload.byteAt(message, offset + 1)));
        return result.toString();
    }
}
