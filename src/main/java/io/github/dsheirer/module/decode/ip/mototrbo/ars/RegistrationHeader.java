/* Copyright (C) 2026. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.dsheirer.module.decode.ip.mototrbo.ars;

import io.github.dsheirer.bits.BinaryMessage;
import io.github.dsheirer.identifier.Identifier;
import io.github.dsheirer.module.decode.ip.mototrbo.ars.identifier.ARSDevice;
import java.nio.charset.StandardCharsets;
import java.util.List;

/** Shared registration field parsing. User/password contents never become diagnostic text or identifiers. */
abstract class RegistrationHeader extends ARSHeader
{
    private ARSDevice mDevice;
    private boolean mHasUser;
    private boolean mHasPassword;

    RegistrationHeader(BinaryMessage message, int offset)
    {
        super(message, offset);
        if(!isValid()) return;
        if(hasHeaderExtension() && (octet(3) & 0x80) != 0) { setValid(false); return; }
        int pointer = getLength() / 8;
        ARSDevice device = null;
        boolean user = false, password = false;
        for(int field = 0; field < 3; field++)
        {
            if(!hasBytes(pointer, 1)) { setValid(false); return; }
            int length = octet(pointer++);
            if(!hasBytes(pointer, length)) { setValid(false); return; }
            if(field == 0 && length > 0)
            {
                byte[] bytes = new byte[length];
                for(int index = 0; index < length; index++)
                {
                    int value = octet(pointer + index);
                    if(value < 0x20 || value > 0x7E) { setValid(false); return; }
                    bytes[index] = (byte)value;
                }
                device = ARSDevice.createFrom(new String(bytes, StandardCharsets.US_ASCII));
            }
            else if(field == 1) user = length > 0;
            else if(field == 2) password = length > 0;
            pointer += length;
        }
        if(pointer != getPayloadLength() + 2) { setValid(false); return; }
        mDevice = device;
        mHasUser = user;
        mHasPassword = password;
    }

    public ARSDevice getDevice() { return mDevice; }
    public boolean hasDevice() { return mDevice != null; }
    public boolean hasUser() { return mHasUser; }
    public boolean hasPassword() { return mHasPassword; }
    @Override public List<Identifier> getIdentifiers()
    {
        return isValid() && hasDevice() ? List.of(mDevice) : List.of();
    }

    protected String describe(String kind)
    {
        if(!isValid()) return kind + " - INVALID OR UNSUPPORTED LENGTH";
        return kind + (hasDevice() ? " DEVICE:" + mDevice : "") +
            (mHasUser || mHasPassword ? " CREDENTIALS PRESENT (REDACTED)" : "");
    }
}
