/*
 * *****************************************************************************
 * Copyright (C) 2014-2023 Dennis Sheirer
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

package io.github.dsheirer.module.decode.ip.mototrbo.ars;

import io.github.dsheirer.bits.BinaryMessage;
import io.github.dsheirer.identifier.Identifier;
import io.github.dsheirer.module.decode.ip.Header;
import java.util.List;

/** Length-bounded Motorola ARS application header. Length excludes its own two octets. */
public abstract class ARSHeader extends Header
{
    protected ARSHeader(BinaryMessage message, int offset)
    {
        super(message, offset);
        setValid(isEnvelopeValid(message, offset));
    }

    static boolean isEnvelopeValid(BinaryMessage message, int offset)
    {
        if(message == null || offset < 0 || offset > message.size() - 24 || (message.size() - offset) % 8 != 0)
            return false;
        int length = message.getInt(offset, offset + 15);
        return length >= 1 && (length + 2) * 8 == message.size() - offset &&
            (!message.get(offset + 16) || length >= 2);
    }

    protected boolean hasBytes(int relativeByte, int count)
    {
        return relativeByte >= 0 && count >= 0 && getMessage() != null && getOffset() >= 0 &&
            (long)getOffset() + ((long)relativeByte + count) * 8 <= getMessage().size();
    }

    protected int octet(int relativeByte)
    {
        return hasBytes(relativeByte, 1) ? getMessage().getInt(getOffset() + relativeByte * 8,
            getOffset() + relativeByte * 8 + 7) : 0;
    }

    public ARSPDUType getPDUType() { return getPDUType(getMessage(), getOffset()); }
    public static ARSPDUType getPDUType(BinaryMessage message, int offset)
    {
        return message != null && offset >= 0 && offset <= message.size() - 24 ?
            ARSPDUType.fromValue(message.getInt(offset + 20, offset + 23)) : ARSPDUType.UNKNOWN;
    }
    public boolean hasHeaderExtension() { return (octet(2) & 0x80) != 0; }
    public boolean isAcknowledge() { return (octet(2) & 0x40) != 0; }
    public boolean isPriority() { return (octet(2) & 0x20) != 0; }
    public boolean isControl() { return (octet(2) & 0x10) != 0; }
    public int getPayloadLength() { return hasBytes(0, 2) ? (octet(0) << 8) | octet(1) : 0; }
    @Override public int getLength() { return hasHeaderExtension() ? 32 : 24; }
    public abstract List<Identifier> getIdentifiers();
}
