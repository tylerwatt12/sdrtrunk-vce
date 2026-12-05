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

/** APX public reference 1.0 §4.9. Observed flags, not a subscriber feature-state transition. */
public class MotorolaSiteMetadata extends MacStructureVendor
{
    public MotorolaSiteMetadata(CorrectedBinaryMessage message, int offset) { super(message, offset); }
    public boolean isInventoryEnabled() { return getMessage().get(getOffset() + 33); }
    public boolean isSensorAlertObserved() { return getMessage().get(getOffset() + 40); }
    public boolean isEdgeTrunkingObserved() { return getMessage().get(getOffset() + 80); }
    public int getTsubId() { return getMessage().getInt(getOffset() + 81, getOffset() + 87); }
    @Override public List<Identifier> getIdentifiers() { return List.of(); }
    @Override public String toString()
    {
        return getOpcode() + " INVENTORY:" + isInventoryEnabled() + " SENSOR ALERT OBSERVATION:" + isSensorAlertObserved() +
            " EDGE TRUNKING:" + isEdgeTrunkingObserved() + " TSUB:" + getTsubId() + " MSG:" + getSubMessage().toHexString();
    }
}
