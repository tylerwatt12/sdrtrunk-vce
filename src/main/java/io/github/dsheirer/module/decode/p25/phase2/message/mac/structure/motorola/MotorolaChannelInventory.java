/*
 * *****************************************************************************
 * Copyright (C) 2014-2024 Dennis Sheirer
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <http://www.gnu.org/licenses/>
 * ****************************************************************************
 */

package io.github.dsheirer.module.decode.p25.phase2.message.mac.structure.motorola;

import io.github.dsheirer.bits.CorrectedBinaryMessage;
import io.github.dsheirer.channel.IChannelDescriptor;
import io.github.dsheirer.identifier.Identifier;
import io.github.dsheirer.module.decode.p25.identifier.channel.APCO25Channel;
import io.github.dsheirer.module.decode.p25.identifier.channel.APCO25ExplicitChannel;
import io.github.dsheirer.module.decode.p25.phase1.message.IFrequencyBandReceiver;
import io.github.dsheirer.module.decode.p25.phase2.message.mac.structure.MacStructureVendor;
import java.util.ArrayList;
import java.util.List;

/** APX public reference 1.0 §4.9. Independent inventory observations, without subscriber state or tuning effects. */
public class MotorolaChannelInventory extends MacStructureVendor implements IFrequencyBandReceiver
{
    private List<IChannelDescriptor> mChannels;
    public enum Action { ADD_OR_REFRESH, REMOVE, CONTEXT }
    /** A missing primary is held receive context, not channel zero. Explicit FFFF companions stay explicit. */
    public record Entry(Integer primary, int companion, boolean explicit, int rawDescriptor, Action action)
    {
        public boolean bothSlots() { return rawDescriptor >= 0 && (rawDescriptor & 0x40) != 0; }
        public Integer selectedSlot() { return primary == null || bothSlots() ? null : primary & 1; }
        public int modeMask() { return rawDescriptor < 0 ? 0 : rawDescriptor & 0x3F; }
    }

    public MotorolaChannelInventory(CorrectedBinaryMessage message, int offset)
    {
        super(message, offset);
    }

    private int octets(int start, int count)
    {
        return getMessage().getInt(getOffset() + start * 8, getOffset() + (start + count) * 8 - 1);
    }

    public List<Entry> getEntries()
    {
        List<Entry> entries = new ArrayList<>();
        switch(getOpcodeNumber())
        {
            case 0x8B, 0x8C ->
            {
                boolean explicit = getOpcodeNumber() == 0x8C;
                int count = explicit ? 2 : 4;
                int stride = explicit ? 5 : 3;
                for(int i = 0; i < count; i++)
                {
                    int start = 3 + i * stride;
                    int descriptor = octets(start, 1);
                    int primary = octets(start + 1, 2);
                    if(primary != 0xFFFF)
                        entries.add(new Entry(primary, explicit ? octets(start + 3, 2) : 0xFFFF, explicit,
                            descriptor, (descriptor & 0x80) != 0 ? Action.ADD_OR_REFRESH : Action.REMOVE));
                }
            }
            case 0x8E ->
            {
                int primary = octets(5, 2);
                if(primary != 0xFFFF) entries.add(new Entry(primary, octets(3, 2), true, -1, Action.REMOVE));
            }
            case 0x98 ->
            {
                int primary = octets(3, 2);
                if(primary != 0xFFFF) entries.add(new Entry(primary, 0xFFFF, false, -1, Action.REMOVE));
            }
            case 0xBF -> entries.add(new Entry(null, getLength() == 5 ? octets(3, 2) : 0xFFFF,
                getLength() == 5, -1, Action.CONTEXT));
        }
        return List.copyOf(entries);
    }

    @Override
    public List<IChannelDescriptor> getChannels()
    {
        if(mChannels != null) return mChannels;
        List<IChannelDescriptor> channels = new ArrayList<>();
        for(Entry entry : getEntries())
        {
            if(entry.primary() != null)
            {
                int primary = entry.primary();
                channels.add(entry.explicit() ? APCO25ExplicitChannel.create(primary >> 12, primary & 0xFFF,
                    entry.companion() >> 12, entry.companion() & 0xFFF) : APCO25Channel.create(primary >> 12, primary & 0xFFF));
            }
        }
        mChannels = List.copyOf(channels);
        return mChannels;
    }

    @Override
    public List<Identifier> getIdentifiers() { return List.of(); }

    @Override
    public String toString() { return getOpcode() + " RECORDS:" + getEntries() + " MSG:" + getSubMessage().toHexString(); }
}
