/* Copyright (C) 2026 Dennis Sheirer. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.dsheirer.module.decode.ip.mototrbo.tms;

import io.github.dsheirer.bits.BinaryMessage;
import io.github.dsheirer.identifier.Identifier;
import io.github.dsheirer.module.decode.ip.Header;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.List;

/**
 * Motorola binary-length TMS application profile. Wire provenance: Open25 Go main
 * 25ec16b5ada6aefcf17ff34f19960bb3c06ba084, independent firmware-derived TMS vectors
 * (R28.31.00 with R40.05.00 comparison). This does not establish handset display qualification.
 * Offsets are bits; the supplied message ends at the enclosing UDP payload boundary.
 */
public class TMSHeader extends Header
{
    // Maximum IPv4 UDP payload: 65535 bytes minus the minimum IP and UDP headers.
    private static final int MAXIMUM_APPLICATION_BYTES = 65_507;
    private TMSPacket.Type mType = TMSPacket.Type.UNKNOWN;
    private Integer mSequence;
    private String mAddress = "";
    private String mText = "";
    private int mLength;
    private int mControlByte = -1;
    private Integer mFirstExtension;
    private Integer mSecondExtension;

    public TMSHeader(BinaryMessage message, int offset)
    {
        super(message, offset);
        setValid(false);
        parse();
    }

    private int octet(int index)
    {
        return Byte.toUnsignedInt(getMessage().getByte(getOffset() + index * 8));
    }

    private String utf16(int start, int end) throws CharacterCodingException
    {
        if((end - start) % 2 != 0) throw new CharacterCodingException();
        byte[] bytes = new byte[end - start];
        for(int i = start; i < end; i++) bytes[i - start] = (byte)octet(i);
        return StandardCharsets.UTF_16LE.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString();
    }

    private void parse()
    {
        if(getOffset() < 0 || getOffset() > getMessage().size()) return;
        int bits = getMessage().size() - getOffset();
        if(bits % 8 != 0) return;
        int bytes = bits / 8;
        if(bytes < 4 || bytes > MAXIMUM_APPLICATION_BYTES || (octet(0) << 8 | octet(1)) != bytes - 2) return;
        int control = octet(2);
        mControlByte = control;
        int at = 4 + octet(3);
        if(at > bytes) return;
        try
        {
            String address = utf16(4, at);
            TMSPacket.Type type;
            Integer sequence = null;
            String text = "";
            if((control & 0xDF) == 0xC0)
            {
                if(at < bytes) mFirstExtension = octet(at);
                if(at + 1 < bytes) mSecondExtension = octet(at + 1);
                // APX Public 1.0 sections 6.3-6.4: extension-1 bit6 requests a read receipt.
                // The extension-2 high bit is ignored; only encoding4 is interpreted.
                if(at + 2 > bytes || (octet(at) & 0x80) == 0 || (octet(at + 1) & 0x1F) != 4) return;
                sequence = (octet(at) & 31) | (octet(at + 1) & 0x60);
                at += 2;
                text = utf16(at, bytes);
                type = TMSPacket.Type.TEXT;
            }
            else if((control & 0x1F) == 0x1F || control == 0xF1)
            {
                type = control == 0xF1 ? TMSPacket.Type.READ_RECEIPT :
                    (control & 0x40) == 0 ? TMSPacket.Type.ACKNOWLEDGEMENT : TMSPacket.Type.NEGATIVE_ACKNOWLEDGEMENT;
                if((control & 0x80) != 0)
                {
                    if(at >= bytes || (octet(at) & 0x60) != 0) return;
                    int extension = octet(at++);
                    mFirstExtension = extension;
                    sequence = extension & 31;
                    if((extension & 0x80) != 0)
                    {
                        if(at >= bytes || (octet(at) & 0x9F) != 0) return;
                        mSecondExtension = octet(at);
                        sequence |= octet(at++);
                    }
                }
                if(at != bytes) return;
            }
            else if(control == 0x10 && at == bytes)
            {
                type = TMSPacket.Type.SERVICE_ADVERTISEMENT;
            }
            else return;
            mAddress = address;
            mSequence = sequence;
            mText = text;
            mType = type;
            mLength = at * 8;
            setValid(true);
        }
        catch(CharacterCodingException ignored)
        {
            // Keep malformed or unsupported application bytes in the enclosing unknown-packet diagnostics.
        }
    }

    /** Raw wire flags are kept without assigning unresolved bit meanings. */
    public int getControlByte() { return mControlByte; }
    public Integer getFirstExtensionByte() { return mFirstExtension; }
    public Integer getSecondExtensionByte() { return mSecondExtension; }
    public boolean isReadReceiptRequested() { return mType == TMSPacket.Type.TEXT && mFirstExtension != null && (mFirstExtension & 0x40) != 0; }
    public TMSPacket.Type getType() { return mType; }
    public Integer getSequence() { return mSequence; }
    public String getAddress() { return mAddress; }
    public String getText() { return mText; }
    /** UTF16 code-unit count of decoded text, not the binary application length. */
    public int getCharacterCount() { return mText.length(); }
    @Override public int getLength() { return mLength; }
    public List<Identifier> getIdentifiers() { return List.of(); }
}
