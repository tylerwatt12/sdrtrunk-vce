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

package io.github.dsheirer.module.decode.ip.mototrbo.lrrp.token;

import io.github.dsheirer.bits.CorrectedBinaryMessage;
import io.github.dsheirer.bits.IntField;

/**
 * LRRP Response Code Token
 * <p>
 * Start Token: 0x37
 * Total Length: 2 or 3 bytes
 */
public class Response extends VarIntToken
{
    public Response(CorrectedBinaryMessage message, int offset, int remaining)
    {
        super(message, offset, remaining);
    }

    @Override
    public TokenType getTokenType()
    {
        return TokenType.RESPONSE;
    }

    public int getCodeValue() { return getValue(); }

    /**
     * Response code
     */
    public ResponseCode getResponseCode()
    {
        return ResponseCode.fromValue(getCodeValue());
    }

    @Override
    public String toString()
    {
        ResponseCode responseCode = getResponseCode();

        if(responseCode == ResponseCode.UNKNOWN)
        {
            return "RESPONSE: UNKNOWN[" + getCodeValue() + "]";
        }

        return "RESPONSE:" + responseCode;
    }
}
