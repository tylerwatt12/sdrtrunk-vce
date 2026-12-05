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
import io.github.dsheirer.identifier.Identifier;
import io.github.dsheirer.module.decode.p25.phase2.message.mac.structure.MacStructureVendor;
import java.util.List;

/** APX public reference 1.0 §4.10. Explicit foreign identity; deliberately NOT a local IFrequencyBand. */
public class MotorolaForeignBandPlan extends MacStructureVendor
{
    public record Key(int wacn, int system, int identifier) {}
    public MotorolaForeignBandPlan(CorrectedBinaryMessage message, int offset) { super(message, offset); }
    private int bits(int first, int last) { return getMessage().getInt(getOffset() + first, getOffset() + last); }
    public Key getKey() { return new Key(bits(32, 51), bits(52, 63), bits(24, 27)); }
    public int getRawType() { return bits(28, 31); }
    public long getBaseFrequencyHz() { return Integer.toUnsignedLong(bits(64, 95)) * 5L; }
    public int getSpacingHz() { return bits(110, 119) * 125; }
    public long getTransmitOffsetHz() { return (getMessage().get(getOffset() + 96) ? 1L : -1L) * bits(97, 109) * getSpacingHz(); }
    public boolean isResolvable()
    {
        return getKey().wacn() != 0 && getKey().system() != 0 && (getRawType() == 1 || getRawType() == 3) && getSpacingHz() > 0;
    }
    public Long getDownlinkFrequencyHz(int channel)
    {
        if(!isResolvable() || channel < 0 || channel > 0xFFFF || (channel >> 12) != getKey().identifier()) return null;
        int carrier = (channel & 0xFFF) / (getRawType() == 3 ? 2 : 1);
        return getBaseFrequencyHz() + carrier * (long)getSpacingHz();
    }
    public Long getUplinkFrequencyHz(int channel)
    {
        Long downlink = getDownlinkFrequencyHz(channel);
        return downlink == null ? null : downlink + getTransmitOffsetHz();
    }
    public Integer getSlot(int channel)
    {
        return getDownlinkFrequencyHz(channel) == null ? null : getRawType() == 3 ? channel & 1 : 0;
    }
    @Override public List<Identifier> getIdentifiers() { return List.of(); }
    @Override public String toString()
    {
        return getOpcode() + " FOREIGN:" + getKey() + " RAW TYPE:" + getRawType() + " BASE HZ:" + getBaseFrequencyHz() +
            " SPACING HZ:" + getSpacingHz() + " OFFSET HZ:" + getTransmitOffsetHz() + " MSG:" + getSubMessage().toHexString();
    }
}
