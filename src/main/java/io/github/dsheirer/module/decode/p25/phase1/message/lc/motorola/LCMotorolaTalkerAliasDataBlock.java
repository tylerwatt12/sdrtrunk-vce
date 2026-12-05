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

package io.github.dsheirer.module.decode.p25.phase1.message.lc.motorola;

import io.github.dsheirer.bits.BinaryMessage;
import io.github.dsheirer.bits.CorrectedBinaryMessage;
import io.github.dsheirer.bits.IntField;
import io.github.dsheirer.identifier.Identifier;
import io.github.dsheirer.module.decode.p25.phase1.message.lc.LinkControlWord;
import java.util.Collections;
import java.util.List;

/**
 * Motorola content continuation: 0x16 for kind zero, 0x17 for kind one, following the 0x15 header.
 * APX public reference 1.0 section 5.5.
 */
public class LCMotorolaTalkerAliasDataBlock extends LinkControlWord
{
    private static final IntField BLOCK_NUMBER = IntField.length8(OCTET_2_BIT_16);
    private static final IntField SEQUENCE = IntField.length4(OCTET_3_BIT_24);
    private static final int FRAGMENT_START = OCTET_3_BIT_24 + 4; //inclusive
    private static final int FRAGMENT_END = OCTET_9_BIT_72; //exclusive

    /**
     * Constructs a Link Control Word from the binary message sequence.
     *
     * @param message
     */
    public LCMotorolaTalkerAliasDataBlock(CorrectedBinaryMessage message)
    {
        super(message);
    }

    public String toString()
    {
        StringBuilder sb = new StringBuilder();

        if(!isValid())
        {
            sb.append("**CRC-FAILED** ");
        }

        if(isEncrypted())
        {
            sb.append(" ENCRYPTED");
        }

        sb.append("MOTOROLA TALKER ALIAS DATA BLOCK:").append(getBlockNumber());
        sb.append(" OF SEQUENCE:").append(getSequence());
        sb.append(" FRAGMENT:").append(getFragment().toHexString());
        sb.append(" MSG:").append(getMessage().toHexString());
        return sb.toString();
    }

    /**
     * Fragment of encoded alias.
     */
    public BinaryMessage getFragment()
    {
        return getMessage().getSubMessage(getOffset() + FRAGMENT_START, getOffset() + FRAGMENT_END);
    }

    public int getContinuationKind() { return getMessage().getInt(0, 7) == 0x16 ? 0 : 1; }

    /**
     * Block number
     */
    public int getBlockNumber()
    {
        return getInt(BLOCK_NUMBER);
    }

    /**
     * Sequence number that identifies the header and data blocks as all part of the same sequence.
     */
    public int getSequence()
    {
        return getInt(SEQUENCE);
    }


    @Override
    public List<Identifier> getIdentifiers()
    {
        return Collections.emptyList();
    }
}
