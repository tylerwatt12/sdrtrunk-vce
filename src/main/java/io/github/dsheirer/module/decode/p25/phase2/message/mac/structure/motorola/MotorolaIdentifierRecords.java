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
import io.github.dsheirer.identifier.radio.RadioIdentifier;
import io.github.dsheirer.module.decode.p25.identifier.radio.APCO25RadioIdentifier;
import io.github.dsheirer.module.decode.p25.phase2.message.mac.structure.MacStructureVendor;
import java.util.ArrayList;
import java.util.List;

/** APX public reference 1.0 §4.8: identifiers and side values; affiliation and membership meaning unconfirmed. */
public abstract class MotorolaIdentifierRecords extends MacStructureVendor
{
    public record Entry(int radio, int sideValue, int rawDescriptor) {}

    protected MotorolaIdentifierRecords(CorrectedBinaryMessage message, int offset)
    {
        super(message, offset);
    }

    public List<Entry> getEntries()
    {
        boolean extended = getOpcodeNumber() == 0x8F;
        int length = getLength();
        int[] lengths = extended ? new int[]{8, 11, 15, 18} : new int[]{7, 10, 14, 17};
        int count = 0;
        for(int i = 0; i < lengths.length; i++) if(length == lengths[i]) count = i + 1;
        if(getOffset() + length * 8 > getMessage().size()) return List.of();
        List<Entry> entries = new ArrayList<>();
        int shift = extended ? 1 : 0;
        for(int i = 0; i < count; i++)
        {
            int descriptorOctet = (i < 2 ? 3 : 10) + shift;
            int identifierOctet = new int[]{4, 7, 11, 14}[i] + shift;
            int descriptor = octets(descriptorOctet, 1);
            entries.add(new Entry(octets(identifierOctet, 3), (descriptor >> ((i % 2) * 3)) & 7, descriptor));
        }
        return List.copyOf(entries);
    }

    private int octets(int start, int count)
    {
        return getMessage().getInt(getOffset() + start * 8, getOffset() + (start + count) * 8 - 1);
    }

    public String getStatusCode()
    {
        return getOpcodeNumber() == 0x8F && getLength() >= 4 ? Integer.toHexString(octets(3, 1)).toUpperCase() : "";
    }

    private RadioIdentifier radio(int index)
    {
        List<Entry> entries = getEntries();
        return entries.size() > index ? APCO25RadioIdentifier.createAny(entries.get(index).radio()) : null;
    }
    public RadioIdentifier getRadio1() { return radio(0); }
    public RadioIdentifier getRadio2() { return radio(1); }
    public RadioIdentifier getRadio3() { return radio(2); }
    public RadioIdentifier getRadio4() { return radio(3); }
    public boolean hasRadio1() { return getEntries().size() >= 1; }
    public boolean hasRadio2() { return getEntries().size() >= 2; }
    public boolean hasRadio3() { return getEntries().size() >= 3; }
    public boolean hasRadio4() { return getEntries().size() >= 4; }

    @Override
    public List<Identifier> getIdentifiers() { return List.of(); }

    @Override
    public String toString()
    {
        return getOpcode() + " ENTRIES:" + getEntries() +
            (getOpcodeNumber() == 0x8F ? " AUX:" + getStatusCode() : "") + " MSG:" + getSubMessage().toHexString();
    }
}
