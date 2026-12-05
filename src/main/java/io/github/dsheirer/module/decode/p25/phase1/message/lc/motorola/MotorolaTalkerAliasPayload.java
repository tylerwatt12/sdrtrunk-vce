/* Copyright (C) 2026 Dennis Sheirer. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.dsheirer.module.decode.p25.phase1.message.lc.motorola;

import io.github.dsheirer.bits.BinaryMessage;

/** Shared Motorola assembled-content framing (APX public reference 1.0, sections 4.7 and 5.5). */
public final class MotorolaTalkerAliasPayload
{
    static final int SUID_BITS = 56;
    static final int CRC_BITS = 16;
    //Receiver resource policy; not an asserted Motorola wire maximum.
    public static final int MAXIMUM_PAYLOAD_BITS = SUID_BITS + 64 * 16 + CRC_BITS;
    private MotorolaTalkerAliasPayload() {}

    /** The explicit trailer count places CRC-16. A partial final octet is zero-filled, not discarded. */
    static int findPayloadEnd(BinaryMessage message, int trailerLength)
    {
        int octets = (message.size() + 7) / 8;
        int crcOffset = octets - trailerLength - 2;
        if(trailerLength < 0 || trailerLength > 15 || crcOffset < 0 ||
            octets * 8 > MAXIMUM_PAYLOAD_BITS + 15 * 8 + 8) return -1;
        int crc = 0;
        for(int octet = 0; octet < crcOffset; octet++) crc = updateCrc(crc, byteAt(message, octet));
        int received = (byteAt(message, crcOffset) << 8) | byteAt(message, crcOffset + 1);
        return (crc ^ 0xFFFF) == received ? (crcOffset + 2) * 8 : -1;
    }

    static int byteAt(BinaryMessage message, int octet)
    {
        int value = 0;
        for(int bit = 0; bit < 8; bit++)
        {
            int offset = octet * 8 + bit;
            value = (value << 1) | (offset < message.size() && message.get(offset) ? 1 : 0);
        }
        return value;
    }

    private static int updateCrc(int crc, int value)
    {
        crc ^= value << 8;
        for(int bit = 0; bit < 8; bit++)
            crc = ((crc << 1) ^ ((crc & 0x8000) != 0 ? 0x1021 : 0)) & 0xFFFF;
        return crc;
    }
}
