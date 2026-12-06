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

package io.github.dsheirer.module.decode.p25.phase2.message.mac.structure;

import io.github.dsheirer.bits.CorrectedBinaryMessage;
import io.github.dsheirer.bits.IntField;
import io.github.dsheirer.identifier.Identifier;
import io.github.dsheirer.module.decode.p25.identifier.radio.APCO25FullyQualifiedRadioIdentifier;
import io.github.dsheirer.module.decode.p25.identifier.radio.APCO25RadioIdentifier;
import java.util.ArrayList;
import java.util.List;

/**
 * Acknowledge response FNE abbreviated
 */
public class AcknowledgeResponseFNEAbbreviated extends MacStructure
{
    private static final int ADDITIONAL_INFORMATION_INDICATOR = 8;
    private static final int EXTENDED_ADDRESS = 9;
    private static final IntField SERVICE_TYPE = IntField.range(10, 15);
    private static final IntField TARGET_WACN = IntField.range(16, 35);
    private static final IntField TARGET_SYSTEM = IntField.length12(36);
    private static final IntField TARGET_ADDRESS = IntField.length24(OCTET_7_BIT_48);
    private static final IntField SOURCE_ADDRESS = IntField.length24(OCTET_4_BIT_24);
    
    private List<Identifier> mIdentifiers;
    private Identifier mTargetAddress;
    private Identifier mSourceAddress;

    /**
     * Constructs the message
     *
     * @param message containing the message bits
     * @param offset into the message for this structure
     */
    public AcknowledgeResponseFNEAbbreviated(CorrectedBinaryMessage message, int offset)
    {
        super(message, offset);
    }

    /**
     * Textual representation of this message
     */
    public String toString()
    {
        StringBuilder sb = new StringBuilder();
        sb.append(getOpcode());

        if(getTargetAddress() != null)
        {
            sb.append(" TO:").append(getTargetAddress());
        }

        if(getSourceAddress() != null)
        {
            sb.append(" FM:").append(getSourceAddress());
        }

        sb.append(" ACKNOWLEDGING:").append(getServiceType()).append(" OPCODE:").append(getInt(SERVICE_TYPE));
        return sb.toString();
    }

    /**
     * Indicates if this message contains additional information fields.
     */
    public boolean hasAdditionalInformation()
    {
        return getMessage().get(ADDITIONAL_INFORMATION_INDICATOR + getOffset());
    }

    /**
     * Indicates if this message has extended addressing
     */
    public boolean hasExtendedAddressing()
    {
        return getMessage().get(EXTENDED_ADDRESS + getOffset());
    }

    /** Original six-bit MCO. BBAD-A (November 2019), 4.16 uses the standard inbound service partition. */
    public int getServiceTypeValue()
    {
        return getInt(SERVICE_TYPE);
    }

    /** Standard inbound Emergency Alarm Request MCO, BBAD-A 3.65/Figure 137. */
    public boolean isEmergencyAlarmAcknowledgment()
    {
        return getServiceTypeValue() == 0x27;
    }

    public String getServiceType()
    {
        return describeService(getServiceTypeValue());
    }

    /**
     * BBAD-A 3.5, 3.25 and 3.55-3.84 define these inbound MCOs. They are not FDMA ISP indexes or
     * generic MAC opcode names: several values also identify different outbound messages.
     * Table 4 and Figure 127 disagree on Telephone Interconnect Answer Response (0A versus 05);
     * Figure 121 also assigns 05 to Unit to Unit Answer Response. Leave both values unnamed here.
     */
    static String describeService(int value)
    {
        return switch(value)
        {
            case 0x01 -> "GROUP VOICE SERVICE REQUEST";
            case 0x04 -> "UNIT-TO-UNIT VOICE SERVICE REQUEST";
            case 0x08 -> "TELEPHONE INTERCONNECT REQUEST - EXPLICIT DIALING";
            case 0x09 -> "TELEPHONE INTERCONNECT REQUEST - IMPLICIT DIALING";
            case 0x12 -> "SNDCP DATA CHANNEL REQUEST";
            case 0x13 -> "SNDCP DATA PAGE RESPONSE";
            case 0x14 -> "SNDCP RECONNECT REQUEST";
            case 0x18 -> "STATUS UPDATE REQUEST";
            case 0x19 -> "STATUS QUERY RESPONSE";
            case 0x1A -> "STATUS QUERY REQUEST";
            case 0x1C -> "MESSAGE UPDATE REQUEST";
            case 0x1D -> "RADIO UNIT MONITOR REQUEST";
            case 0x1E -> "RADIO UNIT MONITOR ENHANCED REQUEST";
            case 0x1F -> "CALL ALERT REQUEST";
            case 0x20 -> "ACKNOWLEDGE RESPONSE UNIT";
            case 0x23 -> "CANCEL SERVICE REQUEST";
            case 0x24 -> "EXTENDED FUNCTION RESPONSE";
            case 0x27 -> "EMERGENCY ALARM REQUEST";
            case 0x28 -> "GROUP AFFILIATION REQUEST";
            case 0x2A -> "GROUP AFFILIATION QUERY RESPONSE";
            case 0x2C -> "UNIT REGISTRATION REQUEST";
            case 0x2D -> "LOCATION REGISTRATION REQUEST";
            case 0x2F -> "UNIT DEREGISTRATION REQUEST";
            case 0x32 -> "IDENTIFIER UPDATE REQUEST";
            case 0x36 -> "ROAMING ADDRESS REQUEST";
            case 0x37 -> "ROAMING ADDRESS RESPONSE";
            case 0x38 -> "AUTHENTICATION RESPONSE";
            case 0x39 -> "AUTHENTICATION RESPONSE MUTUAL";
            case 0x3A -> "AUTHENTICATION FNE RESULT";
            case 0x3B -> "AUTHENTICATION SU DEMAND";
            default -> String.format(java.util.Locale.ROOT, "UNKNOWN INBOUND SERVICE 0x%02X", value);
        };
    }

    /**
     * To Talkgroup
     */
    public Identifier getTargetAddress()
    {
        if(mTargetAddress == null)
        {
            int address = getInt(TARGET_ADDRESS);

            if(hasAdditionalInformation() && hasExtendedAddressing())
            {
                int wacn = getInt(TARGET_WACN);
                int system = getInt(TARGET_SYSTEM);
                mTargetAddress = APCO25FullyQualifiedRadioIdentifier.createTo(address, wacn, system, address);
            }
            else
            {
                mTargetAddress = APCO25RadioIdentifier.createTo(address);
            }
        }

        return mTargetAddress;
    }

    /**
     * From Radio Unit
     */
    public Identifier getSourceAddress()
    {
        if(hasAdditionalInformation() && !hasExtendedAddressing() && mSourceAddress == null)
        {
            mSourceAddress = APCO25RadioIdentifier.createFrom(getInt(SOURCE_ADDRESS));
        }

        return mSourceAddress;
    }

    @Override
    public List<Identifier> getIdentifiers()
    {
        if(mIdentifiers == null)
        {
            mIdentifiers = new ArrayList<>();
            if(getTargetAddress() != null)
            {
                mIdentifiers.add(getTargetAddress());
            }
            if(getSourceAddress() != null)
            {
                mIdentifiers.add(getSourceAddress());
            }
        }

        return mIdentifiers;
    }
}
