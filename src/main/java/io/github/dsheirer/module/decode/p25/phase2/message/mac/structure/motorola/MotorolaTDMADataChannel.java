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
import io.github.dsheirer.module.decode.p25.identifier.channel.APCO25Channel;
import java.util.List;
import java.util.ArrayList;

/** Implicit channel inventory. Historical name retained; descriptors distinguish additions and removals. */
public class MotorolaTDMADataChannel extends MotorolaChannelInventory
{
    public MotorolaTDMADataChannel(CorrectedBinaryMessage message, int offset)
    {
        super(message, offset);
    }

    /** All advertised records remain available through getEntries, including removals and repeats. */
    public List<APCO25Channel> getActiveChannels()
    {
        List<APCO25Channel> active = new ArrayList<>();
        List<Entry> entries = getEntries();
        for(int i = 0; i < entries.size(); i++)
            if(entries.get(i).action() == Action.ADD_OR_REFRESH) active.add((APCO25Channel)getChannels().get(i));
        return List.copyOf(active);
    }

    public APCO25Channel getChannel1() { return channel(0); }
    public APCO25Channel getChannel2() { return channel(1); }
    public APCO25Channel getChannel3() { return channel(2); }
    public APCO25Channel getChannel4() { return channel(3); }
    private APCO25Channel channel(int index)
    {
        return getChannels().size() > index ? (APCO25Channel)getChannels().get(index) : null;
    }
}
