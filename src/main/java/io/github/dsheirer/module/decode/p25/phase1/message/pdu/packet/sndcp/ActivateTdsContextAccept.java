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

package io.github.dsheirer.module.decode.p25.phase1.message.pdu.packet.sndcp;

import io.github.dsheirer.bits.BinaryMessage;
import io.github.dsheirer.bits.IntField;
import io.github.dsheirer.identifier.Identifier;
import io.github.dsheirer.module.decode.p25.identifier.ipv4.APCO25IpAddress;
import io.github.dsheirer.module.decode.p25.reference.MDPConfigurationOption;
import io.github.dsheirer.module.decode.p25.reference.MaximumTransmitUnit;
import io.github.dsheirer.module.decode.p25.reference.NetworkAddressType;
import io.github.dsheirer.module.decode.p25.reference.PDUPriorityMaximumType;
import io.github.dsheirer.module.decode.p25.reference.ReadyTimer;
import io.github.dsheirer.module.decode.p25.reference.StandbyTimer;
import java.util.ArrayList;
import java.util.List;

/**
 * Activate Trunking Data Service (TDS) Context Request
 */
public class ActivateTdsContextAccept extends SNDCPMessage
{
    private static final IntField NSAPI = IntField.length4(4);
    private static final IntField PDUPM = IntField.length4(8);
    private static final IntField READY_TIMER = IntField.length4(12);
    private static final IntField STANDBY_TIMER = IntField.length4(16);
    private static final IntField NAT = IntField.length4(20);
    private static final IntField IPV4_ADDRESS = IntField.length32(24);
    private static final int TCP_IP_HEADER_COMPRESSION = 56;
    private static final IntField IP_HEADER_COMPRESSION_BITMAP = IntField.length8(56);
    private static final IntField TCPSS = IntField.length4(64);
    private static final IntField UDPSS = IntField.length4(68);
    private static final IntField MTU = IntField.length4(72);
    private static final IntField UDP_IP_HEADER_COMPRESSION_BITMAP = IntField.length4(76);
    private static final IntField MDPCO = IntField.length4(84);
    private static final int[] DATA_ACCESS_CONTROL = {88, 89, 90, 91, 92, 93, 94, 95, 96, 97, 98, 99, 100, 101, 102, 103};

    private Identifier mIPAddress;
    private List<Identifier> mIdentifiers;

    /**
     * Constructs an SNDCP message parser instance.
     *
     * @param message containing the binary sequence
     * @param outbound where true is outbound (from repeater) and false is inbound (from mobile)
     */
    public ActivateTdsContextAccept(BinaryMessage message, boolean outbound)
    {
        super(message, outbound);
    }

    @Override
    public String toString()
    {
        if(!isValid()) return "TRUNCATED SNDCP MESSAGE";
        StringBuilder sb = new StringBuilder();
        sb.append(super.toString());
        sb.append(" NSAPI:").append(getNSAPI());
        if(hasIPAddress())
        {
            sb.append(" ADDRESS:").append(getIPAddress());
            sb.append(" TYPE:").append(getNetworkAddressType());
        }
        sb.append(" READY TIMER:").append(getReadyTimer().getSeconds()).append("s");
        sb.append(" STANDBY TIMER:").append(getStandbyTimer().getSeconds()).append("s");
        sb.append(" MTU:").append(getMaximumTransmitUnit().getByteCount());
        sb.append(" AUTHORIZED GROUPS:").append(getDataAccessGroups());
        sb.append(" INTERFACE:").append(getMDPConfigurationOptions().getLabel());
        sb.append(" MDPCO:").append(getRawMDPConfigurationOptions());
        sb.append(" SCAN MODE:").append(isSNDCPScanMode());
        return sb.toString();
    }

    /**
     * Network Service Access Point Identifier
     */
    public int getNSAPI()
    {
        return getMessage().getInt(NSAPI);
    }

    /**
     * Maximum priority that can be used with PDUs for this context, to support differentiated
     * quality of service.
     */
    public PDUPriorityMaximumType getPDUMaximumPriority()
    {
        return PDUPriorityMaximumType.fromValue(getMessage().getInt(PDUPM));
    }

    public ReadyTimer getReadyTimer()
    {
        return ReadyTimer.fromValue(getMessage().getInt(READY_TIMER));
    }

    public StandbyTimer getStandbyTimer()
    {
        return StandbyTimer.fromValue(getMessage().getInt(STANDBY_TIMER));
    }

    public MaximumTransmitUnit getMaximumTransmitUnit()
    {
        return MaximumTransmitUnit.fromValue(getMessage().getInt(MTU));
    }

    /**
     * Network Address Type
     */
    public NetworkAddressType getNetworkAddressType()
    {
        return NetworkAddressType.fromValue(getMessage().getInt(NAT));
    }

    public boolean hasIPAddress()
    {
        NetworkAddressType nat = getNetworkAddressType();

        return nat == NetworkAddressType.IPV4_STATIC_ADDRESS ||
            nat == NetworkAddressType.IPV4_DYNAMIC_ADDRESS;
    }

    public Identifier getIPAddress()
    {
        if(mIPAddress == null && hasIPAddress())
        {
            if(isOutbound())
            {
                mIPAddress = APCO25IpAddress.createTo(getMessage().getInt(IPV4_ADDRESS));
            }
            else
            {
                mIPAddress = APCO25IpAddress.createFrom(getMessage().getInt(IPV4_ADDRESS));
            }
        }

        return mIPAddress;
    }

    /**
     * Data Access Control Groups.  Indicates which (predefined) groups have access to the SNDCP context.
     */
    public List<Integer> getDataAccessGroups()
    {
        List<Integer> groups = new ArrayList<>();
        for(int index : DATA_ACCESS_CONTROL)
        {
            if(getMessage().get(index))
            {
                groups.add(index - 87);
            }
        }

        return groups;
    }
    /**
     * Indicates if TCP/IP header compression is either being requested or is in use
     */
    public boolean isTCPIPHeaderCompression()
    {
        return getMessage().get(TCP_IP_HEADER_COMPRESSION);
    }

    /**
     * Indicates if any form of IP header compression is being used/requested.
     */
    public boolean isIPHeaderCompression()
    {
        return getMessage().getInt(IP_HEADER_COMPRESSION_BITMAP) > 0;
    }

    /**
     * Number of concurrent TCP/IP compressed connections when TCP/IP header compression is being used.  See RFC 1144
     */
    public int getTCPIPStateSlots()
    {
        return getMessage().getInt(TCPSS);
    }

    /**
     * Number of concurrent UDP/IP compressed connections when UDP/IP header compression is being used.
     */
    public int getUDPIPStateSlots()
    {
        return getMessage().getInt(UDPSS);
    }

    /**
     * Indicates if any form of UDP/IP header compression is being used/requested.
     */
    public boolean isUDPHeaderCompression()
    {
        return getMessage().getInt(UDP_IP_HEADER_COMPRESSION_BITMAP) > 0;
    }

    /**
     * MDP Configuration Option;
     */
    public MDPConfigurationOption getMDPConfigurationOptions()
    {
        return MDPConfigurationOption.fromValue(getRawMDPConfigurationOptions() & 7);
    }

    /** Raw four-bit MDPCO, excluding its reserved high nibble. TIA-102.BAEB-C 6.2.5, Table 20. */
    public int getRawMDPConfigurationOptions()
    {
        return getMessage().getInt(MDPCO);
    }

    public boolean isSNDCPScanMode()
    {
        return (getRawMDPConfigurationOptions() & 8) != 0;
    }


    public List<Identifier> getIdentifiers()
    {
        if(mIdentifiers == null)
        {
            mIdentifiers = new ArrayList<>();

            if(hasIPAddress())
            {
                mIdentifiers.add(getIPAddress());
            }
        }

        return mIdentifiers;
    }
}
