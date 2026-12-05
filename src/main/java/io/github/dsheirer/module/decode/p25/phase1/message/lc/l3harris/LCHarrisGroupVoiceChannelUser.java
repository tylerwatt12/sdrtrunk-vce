/* Copyright (C) 2026. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.dsheirer.module.decode.p25.phase1.message.lc.l3harris;

import io.github.dsheirer.bits.CorrectedBinaryMessage;
import io.github.dsheirer.bits.IntField;
import io.github.dsheirer.module.decode.p25.phase1.message.lc.standard.LCGroupVoiceChannelUser;

/** Explicit Harris 00: shared group/source and source-extension fields; vendor-specific EPP semantics stay unassigned. */
public class LCHarrisGroupVoiceChannelUser extends LCGroupVoiceChannelUser
{
    public LCHarrisGroupVoiceChannelUser(CorrectedBinaryMessage message, long timestamp, boolean isTerminator)
    {
        super(message, timestamp, isTerminator);
    }

    @Override public String toString()
    {
        return super.toString() + " OPTIONS:" + getMessage().getHex(IntField.length8(16)) +
            " SOURCE FLAGS:" + getMessage().getHex(IntField.length8(24)) + " (Harris EPP semantics unconfirmed)";
    }
}
