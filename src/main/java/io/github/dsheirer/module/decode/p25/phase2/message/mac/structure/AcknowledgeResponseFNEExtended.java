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
import io.github.dsheirer.bits.BinaryMessage;
import io.github.dsheirer.edac.CRC16;
import io.github.dsheirer.bits.IntField;
import io.github.dsheirer.identifier.Identifier;
import io.github.dsheirer.module.decode.p25.identifier.radio.APCO25FullyQualifiedRadioIdentifier;
import java.util.ArrayList;
import java.util.List;

/**
 * Acknowledge response FNE extended
 */
public class AcknowledgeResponseFNEExtended extends MacStructureMultiFragment
{
    private static final IntField SERVICE_TYPE = IntField.range(26, 31);
    private static final IntField SOURCE_SUID_WACN = IntField.length20(OCTET_5_BIT_32);
    private static final IntField SOURCE_SUID_SYSTEM = IntField.range(52, 63);
    private static final IntField SOURCE_SUID_ID = IntField.length24(OCTET_9_BIT_64);
    private static final IntField TARGET_SUID_WACN = IntField.length20(OCTET_12_BIT_88);
    private static final IntField TARGET_SUID_SYSTEM = IntField.range(108, 119);
    private static final IntField TARGET_SUID_ID = IntField.length24(OCTET_16_BIT_120);
    private static final IntField FRAGMENT_0_SOURCE_ADDRESS = IntField.length24(OCTET_3_BIT_16);
    private static final IntField FRAGMENT_0_TARGET_ADDRESS = IntField.length24(OCTET_6_BIT_40);

    private Identifier mSourceAddress;
    private Identifier mTargetAddress;

    /**
     * Constructs the message
     *
     * @param message containing the message bits
     * @param offset into the message for this structure
     */
    public AcknowledgeResponseFNEExtended(CorrectedBinaryMessage message, int offset)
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

    /** Original six-bit MCO, interpreted in the same inbound service namespace as the abbreviated form. */
    public int getServiceTypeValue()
    {
        return getInt(SERVICE_TYPE);
    }

    public String getServiceType()
    {
        return AcknowledgeResponseFNEAbbreviated.describeService(getServiceTypeValue());
    }

    /** Service-field classification only; a received observation additionally requires hasValidCombinedCrc(). */
    public boolean isEmergencyAlarmAcknowledgment()
    {
        return getServiceTypeValue() == 0x27;
    }

    /** TIA-102.BBAD-A §3.14, Figures 48–49: one 18-octet base and one 10-octet continuation, Data Length 24. */
    @Override
    public boolean isComplete()
    {
        if(getOffset() < 0 || getMessage().size() - getOffset() < 144 || getOpcodeNumber() != 0xE0 ||
            getLength() != 18 || getDataLength() != 24 || !hasFragment(0) || hasFragment(1)) return false;
        MultiFragmentContinuationMessage continuation = getFragment(0);
        int offset = continuation.getOffset();
        return offset >= 0 && continuation.getMessage().size() - offset >= 80 &&
            continuation.getOpcodeNumber() == 0x10 && continuation.getLength() == 10;
    }

    /**
     * §4.7: concatenate base octets 3–18 and continuation octets 3–10, including its final CRC-16.
     * Exclude both opcode/length envelopes, PDU headers/trailers and any following packed structure.
     */
    public boolean hasValidCombinedCrc()
    {
        if(!isComplete()) return false;
        BinaryMessage combined = new BinaryMessage(192);
        combined.load(0, getMessage().getSubMessage(getOffset() + 16, getOffset() + 144));
        MultiFragmentContinuationMessage continuation = getFragment(0);
        combined.load(128, continuation.getMessage().getSubMessage(continuation.getOffset() + 16,
            continuation.getOffset() + 80));
        return CRC16.check(combined);
    }

    /**
     * To Talkgroup
     */
    public Identifier getTargetAddress()
    {
        if(!hasValidCombinedCrc()) return null;
        if(mTargetAddress == null)
        {
            int address = getFragment(0).getInt(FRAGMENT_0_TARGET_ADDRESS);
            int wacn = getInt(TARGET_SUID_WACN);
            int system = getInt(TARGET_SUID_SYSTEM);
            int id = getInt(TARGET_SUID_ID);
            mTargetAddress = APCO25FullyQualifiedRadioIdentifier.createToWithWorkingAddress(address, wacn, system,
                id);
        }

        return mTargetAddress;
    }

    /**
     * From Radio Unit
     */
    public Identifier getSourceAddress()
    {
        if(!hasValidCombinedCrc()) return null;
        if(mSourceAddress == null)
        {
            int address = getFragment(0).getInt(FRAGMENT_0_SOURCE_ADDRESS);
            int wacn = getInt(SOURCE_SUID_WACN);
            int system = getInt(SOURCE_SUID_SYSTEM);
            int id = getInt(SOURCE_SUID_ID);
            mSourceAddress = APCO25FullyQualifiedRadioIdentifier.createFromWithWorkingAddress(address, wacn, system,
                id);
        }

        return mSourceAddress;
    }

    @Override
    public List<Identifier> getIdentifiers()
    {
        //Note: this has to be dynamically constructed each time to account for late-add continuation fragments.
        List<Identifier> identifiers = new ArrayList<>();

        if(getSourceAddress() != null)
        {
            identifiers.add(getSourceAddress());
        }

        if(getTargetAddress() != null)
        {
            identifiers.add(getTargetAddress());
        }

        return identifiers;
    }
}
