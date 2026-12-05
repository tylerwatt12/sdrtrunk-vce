/*
 * *****************************************************************************
 * Copyright (C) 2014-2025 Dennis Sheirer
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

package io.github.dsheirer.module.decode.ip.mototrbo.tms;

import io.github.dsheirer.bits.CorrectedBinaryMessage;
import io.github.dsheirer.identifier.Identifier;
import io.github.dsheirer.module.decode.event.DecodeEventType;
import io.github.dsheirer.module.decode.ip.IPacket;
import io.github.dsheirer.module.decode.ip.Packet;
import java.util.Collections;
import java.util.List;

/**
 * Text Messaging Service (TMS) message packet.
 */
public class TMSPacket extends Packet
{
    private TMSHeader mHeader;

    /**
     * Constructs a parser for a header contained within a binary message starting at the offset.
     *
     * @param message containing the packet
     * @param offset to the packet within the message
     */
    public TMSPacket(CorrectedBinaryMessage message, int offset)
    {
        super(message, offset);
    }

    public enum Type { TEXT, ACKNOWLEDGEMENT, NEGATIVE_ACKNOWLEDGEMENT, READ_RECEIPT, SERVICE_ADVERTISEMENT, UNKNOWN }

    public int getControlByte() { return getHeader().getControlByte(); }
    public Integer getFirstExtensionByte() { return getHeader().getFirstExtensionByte(); }
    public Integer getSecondExtensionByte() { return getHeader().getSecondExtensionByte(); }
    public Type getType() { return getHeader().getType(); }
    public Integer getSequence() { return getHeader().getSequence(); }
    public boolean isSequenced() { return getSequence() != null; }
    public String getAddress() { return getHeader().getAddress(); }
    public String getSenderAddress() { return getType() == Type.TEXT ? getAddress() : ""; }

    public DecodeEventType getEventType()
    {
        return switch(getType())
        {
            case TEXT -> DecodeEventType.TEXT_MESSAGE;
            case ACKNOWLEDGEMENT, READ_RECEIPT -> DecodeEventType.ACKNOWLEDGE;
            case SERVICE_ADVERTISEMENT -> DecodeEventType.NOTIFICATION;
            case NEGATIVE_ACKNOWLEDGEMENT -> DecodeEventType.RESPONSE;
            case UNKNOWN -> DecodeEventType.UDP_PACKET;
        };
    }

    public String toString()
    {
        String description = switch(getType())
        {
            case TEXT -> "TMS TEXT";
            case READ_RECEIPT -> "TMS READ RECEIPT";
            case SERVICE_ADVERTISEMENT -> "TMS SERVICE ADVERTISEMENT";
            case ACKNOWLEDGEMENT -> "TMS APPLICATION ACKNOWLEDGEMENT";
            case NEGATIVE_ACKNOWLEDGEMENT -> "TMS APPLICATION NEGATIVE ACKNOWLEDGEMENT";
            case UNKNOWN -> "TMS UNRECOGNIZED APPLICATION DATA";
        };
        if(!getAddress().isEmpty()) description += " ADDRESS:" + getAddress();
        if(isSequenced()) description += " SEQUENCE:" + getSequence();
        if(getControlByte() >= 0) description += String.format(" CONTROL:%02X", getControlByte());
        if(getFirstExtensionByte() != null) description += String.format(" EXT1:%02X", getFirstExtensionByte());
        if(getSecondExtensionByte() != null) description += String.format(" EXT2:%02X", getSecondExtensionByte());
        if(getHeader().isReadReceiptRequested()) description += " READ RECEIPT REQUESTED";
        if(getType() == Type.TEXT) description += " TEXT:" + getTextMessage();
        return description;
    }

    /** Text is available only for a validated ordinary-text application message. */
    public String getTextMessage() { return getHeader().getText(); }


    @Override
    public TMSHeader getHeader()
    {
        if(mHeader == null)
        {
            mHeader = new TMSHeader(getMessage(), getOffset());
        }

        return mHeader;
    }

    @Override
    public IPacket getPayload()
    {
        //There is no child payload.
        return null;
    }

    @Override
    public List<Identifier> getIdentifiers()
    {
        //Massage and Header don't have any additional identifiers.
        return Collections.emptyList();
    }
}
