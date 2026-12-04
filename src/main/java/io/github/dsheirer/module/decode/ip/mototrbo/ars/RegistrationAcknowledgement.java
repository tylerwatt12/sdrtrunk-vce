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
import java.time.Instant;
import java.util.List;

/**
 * Device ARS acknowledgement. Literal profile fixtures: Open25 Go main
 * 25ec16b5ada6aefcf17ff34f19960bb3c06ba084, internal/motorola/ars_test.go.
 * These acknowledge ARS processing; they do not prove a handset state transition or user receipt.
 */
public class RegistrationAcknowledgement extends ARSHeader
{
    private int mValue;
    private Integer mRefreshUnits;
    private Long mUnixTime;
    private int mHeaderBytes;

    public RegistrationAcknowledgement(BinaryMessage message, int offset)
    {
        super(message, offset);
        if(!isValid()) return;
        int control = octet(2);
        if(control != 0x3F && control != 0xBF && control != 0xFF) { setValid(false); return; }
        int pointer = 3;
        if(hasHeaderExtension())
        {
            int extension = octet(pointer++);
            mValue = extension & 0x7F;
            if(isSuccessful()) mRefreshUnits = mValue;
            if((extension & 0x80) != 0)
            {
                if(isSuccessful() || !hasBytes(pointer, 1) || (octet(pointer) & 0x80) != 0)
                { setValid(false); return; }
                mRefreshUnits = octet(pointer++);
            }
        }
        mHeaderBytes = pointer;
        int remaining = getPayloadLength() + 2 - pointer;
        if(remaining != 0)
        {
            if(remaining != 5 || octet(pointer) != 4) { setValid(false); return; }
            long timestamp = 0;
            for(int index = 1; index <= 4; index++) timestamp = (timestamp << 8) | octet(pointer + index);
            mUnixTime = timestamp;
        }
    }

    public boolean isSuccessful() { return isValid() && !isAcknowledge(); }
    public int getPayloadValue() { return mValue; }
    public Integer getRefreshMinutes() { return isValid() && mRefreshUnits != null ? mRefreshUnits * 30 : null; }
    public Long getUnixTime() { return isValid() ? mUnixTime : null; }
    @Override public int getLength() { return mHeaderBytes > 0 ? mHeaderBytes * 8 : super.getLength(); }
    @Override public List<Identifier> getIdentifiers() { return List.of(); }
    @Override public String toString()
    {
        if(!isValid()) return "REGISTRATION ACKNOWLEDGE - INVALID OR UNSUPPORTED LENGTH";
        StringBuilder text = new StringBuilder("REGISTRATION ");
        if(isSuccessful()) text.append("SUCCESS");
        else text.append("FAIL").append(mValue == 0 ? " - UNAUTHORIZED DEVICE" : " REASON:" + mValue);
        if(getRefreshMinutes() != null) text.append(" REFRESH IN:").append(getRefreshMinutes()).append("mins");
        if(mUnixTime != null) text.append(" SERVER TIME:").append(Instant.ofEpochSecond(mUnixTime));
        return text.toString();
    }
}
