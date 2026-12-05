/* Copyright (C) 2026 Dennis Sheirer. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.dsheirer.module.decode.ip.mototrbo.lrrp.token;

import io.github.dsheirer.bits.CorrectedBinaryMessage;

/** APX Public edition 1.0 section 6.6: one opaque transaction-identity octet. */
public class ShortIdentity extends Token
{
    public ShortIdentity(CorrectedBinaryMessage message, int offset) { super(message, offset); }
    @Override public TokenType getTokenType() { return TokenType.SHORT_IDENTITY; }
    public int getID() { return Byte.toUnsignedInt(getMessage().getByte(getOffset() + 8)); }
    @Override public String toString() { return String.format("ID:%02X", getID()); }
}
