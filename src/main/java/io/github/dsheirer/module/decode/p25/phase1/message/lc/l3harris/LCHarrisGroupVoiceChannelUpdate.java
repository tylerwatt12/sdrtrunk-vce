/* Copyright (C) 2026. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.dsheirer.module.decode.p25.phase1.message.lc.l3harris;

import io.github.dsheirer.bits.CorrectedBinaryMessage;
import io.github.dsheirer.bits.IntField;
import io.github.dsheirer.channel.IChannelDescriptor;
import io.github.dsheirer.identifier.Identifier;
import io.github.dsheirer.module.decode.p25.identifier.channel.APCO25Channel;
import io.github.dsheirer.module.decode.p25.identifier.talkgroup.APCO25Talkgroup;
import io.github.dsheirer.module.decode.p25.phase1.message.IFrequencyBandReceiver;
import io.github.dsheirer.module.decode.p25.phase1.message.lc.LinkControlWord;
import java.util.List;

/** Harris explicit LC 02 has one group/channel, unlike the standard LC 02 layout. Passive information only. */
public class LCHarrisGroupVoiceChannelUpdate extends LinkControlWord implements IFrequencyBandReceiver
{
    private final Identifier mGroup;
    private final APCO25Channel mChannel;

    public LCHarrisGroupVoiceChannelUpdate(CorrectedBinaryMessage message)
    {
        super(message);
        mGroup = APCO25Talkgroup.create(getInt(IntField.length16(16)));
        mChannel = APCO25Channel.create(getInt(IntField.length4(32)), getInt(IntField.length12(36)));
    }

    public Identifier getGroupAddress() { return mGroup; }
    public APCO25Channel getChannel() { return mChannel; }
    public String getOpaqueTail() { return getMessage().getHex(IntField.length24(48)); }
    @Override public List<Identifier> getIdentifiers() { return List.of(mGroup); }
    @Override public List<IChannelDescriptor> getChannels() { return List.of(mChannel); }
    @Override public String toString()
    {
        return getMessageStub() + " GROUP:" + mGroup + " CHAN:" + mChannel + " OPAQUE:" + getOpaqueTail();
    }
}
