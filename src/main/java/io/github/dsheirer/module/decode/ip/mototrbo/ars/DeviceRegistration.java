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

/** Motorola ARS registration. F0/20 initial and F0/40 refresh are independently observed/profiled forms. */
public class DeviceRegistration extends RegistrationHeader
{
    public DeviceRegistration(BinaryMessage message, int offset) { super(message, offset); }
    public boolean isInitialEvent() { return isValid() && hasHeaderExtension() && ((octet(3) >> 5) & 3) == 1; }
    public boolean isRefreshEvent() { return isValid() && hasHeaderExtension() && ((octet(3) >> 5) & 3) == 2; }
    @Override public String toString()
    {
        String kind = "DEVICE REGISTRATION";
        if(isInitialEvent()) kind += "-INITIAL";
        else if(isRefreshEvent()) kind += "-REFRESH";
        else if(isValid() && hasHeaderExtension()) kind += " EVENT:" + ((octet(3) >> 5) & 3);
        return describe(kind);
    }
}
