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

/** APX public reference 1.0 §4.9 candidate explicit 9E variant. The receive variant is unqualified; no plan reuse or tuning. */
public class MotorolaForeignChannel extends MacStructureVendor
{
    public MotorolaForeignChannel(CorrectedBinaryMessage message, int offset) { super(message, offset); }
    private int bits(int first, int last) { return getMessage().getInt(getOffset() + first, getOffset() + last); }
    public int getPrimary() { return bits(64, 79); }
    public int getCompanion() { return bits(80, 95); }
    public MotorolaForeignBandPlan.Key getCandidatePlanKey()
    {
        return new MotorolaForeignBandPlan.Key(bits(104, 123), bits(36, 47), getPrimary() >> 12);
    }
    public boolean isVariantQualified() { return false; }
    public boolean isPlanReuseIndicated() { return getMessage().get(getOffset() + 126); }
    @Override public List<Identifier> getIdentifiers() { return List.of(); }
    @Override public String toString()
    {
        return getOpcode() + " CANDIDATE EXPLICIT VARIANT; FOREIGN:" + getCandidatePlanKey() + " PRIMARY:" + String.format("%04X", getPrimary()) +
            " EXPLICIT COMPANION:" + String.format("%04X", getCompanion()) + " PLAN REUSE INDICATED:" + isPlanReuseIndicated() +
            " MSG:" + getSubMessage().toHexString();
    }
}
