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
package io.github.dsheirer.module.decode.p25.phase1.message.pdu;

import io.github.dsheirer.bits.CorrectedBinaryMessage;
import io.github.dsheirer.bits.IntField;
import io.github.dsheirer.module.decode.p25.phase1.P25P1Interleave;
import io.github.dsheirer.module.decode.p25.phase1.message.P25P1Message;
import io.github.dsheirer.module.decode.p25.phase1.message.SymbolMessage;
import io.github.dsheirer.module.decode.p25.phase1.message.pdu.ambtc.AMBTCHeader;
import io.github.dsheirer.module.decode.p25.phase1.message.pdu.ambtc.isp.AMBTCAuthenticationQuery;
import io.github.dsheirer.module.decode.p25.phase1.message.pdu.ambtc.isp.AMBTCAuthenticationResponse;
import io.github.dsheirer.module.decode.p25.phase1.message.pdu.ambtc.isp.AMBTCCallAlertRequest;
import io.github.dsheirer.module.decode.p25.phase1.message.pdu.ambtc.isp.AMBTCGroupAffiliationRequest;
import io.github.dsheirer.module.decode.p25.phase1.message.pdu.ambtc.isp.AMBTCIndividualDataServiceRequest;
import io.github.dsheirer.module.decode.p25.phase1.message.pdu.ambtc.isp.AMBTCLocationRegistrationRequest;
import io.github.dsheirer.module.decode.p25.phase1.message.pdu.ambtc.isp.AMBTCMessageUpdateRequest;
import io.github.dsheirer.module.decode.p25.phase1.message.pdu.ambtc.isp.AMBTCRoamingAddressRequest;
import io.github.dsheirer.module.decode.p25.phase1.message.pdu.ambtc.isp.AMBTCStatusQueryRequest;
import io.github.dsheirer.module.decode.p25.phase1.message.pdu.ambtc.isp.AMBTCStatusQueryResponse;
import io.github.dsheirer.module.decode.p25.phase1.message.pdu.ambtc.isp.AMBTCStatusUpdateRequest;
import io.github.dsheirer.module.decode.p25.phase1.message.pdu.ambtc.isp.AMBTCUnitAcknowledgeResponse;
import io.github.dsheirer.module.decode.p25.phase1.message.pdu.ambtc.isp.AMBTCUnitToUnitAnswerResponse;
import io.github.dsheirer.module.decode.p25.phase1.message.pdu.ambtc.isp.AMBTCUnitToUnitVoiceServiceRequest;
import io.github.dsheirer.module.decode.p25.phase1.message.pdu.ambtc.osp.AMBTCAdjacentStatusBroadcast;
import io.github.dsheirer.module.decode.p25.phase1.message.pdu.ambtc.osp.AMBTCAdjacentStatusBroadcastUncoordinated;
import io.github.dsheirer.module.decode.p25.phase1.message.pdu.ambtc.osp.AMBTCCallAlert;
import io.github.dsheirer.module.decode.p25.phase1.message.pdu.ambtc.osp.AMBTCFrequencyBandUpdateTDMA;
import io.github.dsheirer.module.decode.p25.phase1.message.pdu.ambtc.osp.AMBTCGroupAffiliationQuery;
import io.github.dsheirer.module.decode.p25.phase1.message.pdu.ambtc.osp.AMBTCGroupAffiliationResponse;
import io.github.dsheirer.module.decode.p25.phase1.message.pdu.ambtc.osp.AMBTCGroupDataChannelGrant;
import io.github.dsheirer.module.decode.p25.phase1.message.pdu.ambtc.osp.AMBTCGroupVoiceChannelGrant;
import io.github.dsheirer.module.decode.p25.phase1.message.pdu.ambtc.osp.AMBTCIndividualDataChannelGrant;
import io.github.dsheirer.module.decode.p25.phase1.message.pdu.ambtc.osp.AMBTCMessageUpdate;
import io.github.dsheirer.module.decode.p25.phase1.message.pdu.ambtc.osp.AMBTCMotorolaGroupRegroupChannelGrant;
import io.github.dsheirer.module.decode.p25.phase1.message.pdu.ambtc.osp.AMBTCNetworkStatusBroadcast;
import io.github.dsheirer.module.decode.p25.phase1.message.pdu.ambtc.osp.AMBTCProtectionParameterBroadcast;
import io.github.dsheirer.module.decode.p25.phase1.message.pdu.ambtc.osp.AMBTCRFSSStatusBroadcast;
import io.github.dsheirer.module.decode.p25.phase1.message.pdu.ambtc.osp.AMBTCRoamingAddressResponse;
import io.github.dsheirer.module.decode.p25.phase1.message.pdu.ambtc.osp.AMBTCRoamingAddressUpdate;
import io.github.dsheirer.module.decode.p25.phase1.message.pdu.ambtc.osp.AMBTCStatusQuery;
import io.github.dsheirer.module.decode.p25.phase1.message.pdu.ambtc.osp.AMBTCStatusUpdate;
import io.github.dsheirer.module.decode.p25.phase1.message.pdu.ambtc.osp.AMBTCTelephoneInterconnectChannelGrant;
import io.github.dsheirer.module.decode.p25.phase1.message.pdu.ambtc.osp.AMBTCTelephoneInterconnectChannelGrantUpdate;
import io.github.dsheirer.module.decode.p25.phase1.message.pdu.ambtc.osp.AMBTCUnitRegistrationResponse;
import io.github.dsheirer.module.decode.p25.phase1.message.pdu.ambtc.osp.AMBTCUnitToUnitAnswerRequest;
import io.github.dsheirer.module.decode.p25.phase1.message.pdu.ambtc.osp.AMBTCUnitToUnitVoiceServiceChannelGrant;
import io.github.dsheirer.module.decode.p25.phase1.message.pdu.ambtc.osp.AMBTCUnitToUnitVoiceServiceChannelGrantUpdate;
import io.github.dsheirer.module.decode.p25.phase1.message.pdu.block.ConfirmedDataBlock;
import io.github.dsheirer.module.decode.p25.phase1.message.pdu.block.DataBlock;
import io.github.dsheirer.module.decode.p25.phase1.message.pdu.block.UnconfirmedDataBlock;
import io.github.dsheirer.module.decode.p25.phase1.message.pdu.packet.PacketHeader;
import io.github.dsheirer.module.decode.p25.phase1.message.pdu.packet.PacketMessage;
import io.github.dsheirer.module.decode.p25.phase1.message.pdu.packet.sndcp.SNDCPPacketMessage;
import io.github.dsheirer.module.decode.p25.phase1.message.pdu.response.ResponseMessage;
import io.github.dsheirer.module.decode.p25.phase1.message.pdu.umbtc.isp.UMBTCTelephoneInterconnectRequestExplicitDialing;
import io.github.dsheirer.module.decode.p25.phase1.message.pdu.umbtc.MotorolaConventionalLocation;
import io.github.dsheirer.module.decode.p25.phase1.message.tsbk.Opcode;
import io.github.dsheirer.module.decode.p25.phase1.message.tsbk.TSBKMessageFactory;

public class PDUMessageFactory
{
    private static final IntField BLOCK_0_UMBTC_OPCODE = IntField.length6(2);

    private PDUMessageFactory()
    {
    }

    public static PDUHeader createHeader(SymbolMessage symbols)
    {
        CorrectedBinaryMessage decoded = TSBKMessageFactory.deinterleaveViterbiAndCrc(
            symbols != null ? symbols.getSubMessage(0, 195) : null);

        if(decoded != null)
        {
            return PDUHeaderFactory.getPDUHeader(decoded);
        }

        return null;
    }

    /**
     * Creates a packet sequence message from the packet sequence.
     *
     * @param pduSequence
     * @return
     */
    public static P25P1Message create(PDUSequence pduSequence, int nac, long timestamp)
    {
        if(!pduSequence.isValid())
        {
            PDUSequenceMessage invalid = new PDUSequenceMessage(pduSequence, nac, timestamp);
            invalid.setValid(false);
            return invalid;
        }

        // Key-management bodies (including unsupported types) are metadata-only. Do not interpret an unconfirmed
        // key-management SAP as an UMBTC opcode or send its body through a generic raw payload formatter.
        if(pduSequence.isKeyManagement()) return new PDUSequenceMessage(pduSequence, nac, timestamp);

        switch(pduSequence.getHeader().getFormat())
        {
            case ALTERNATE_MULTI_BLOCK_TRUNKING_CONTROL:
                return createAMBTC(pduSequence, nac, timestamp);
            case PACKET_DATA:
                return createPacketData(pduSequence, nac, timestamp);
            case RESPONSE_PACKET_HEADER_FORMAT:
                return new ResponseMessage(pduSequence, nac, timestamp);
            case UNCONFIRMED_MULTI_BLOCK_TRUNKING_CONTROL:
                if(pduSequence.getHeader() instanceof PacketHeader)
                {
                    return createPacketData(pduSequence, nac, timestamp);
                }

                return createUMBTC(pduSequence, nac, timestamp);
            default:
                return new PDUSequenceMessage(pduSequence, nac, timestamp);
        }
    }

    /**
     * Creates a confirmed data block for a packet sequence using unquantized Viterbi decoding.
     */
    public static DataBlock createConfirmedDataBlock(SymbolMessage symbols)
    {
        return new ConfirmedDataBlock(P25P1Interleave.deinterleaveDataSymbols(symbols));
    }

    /**
     * Creates an unconfirmed data block for a packet sequence using unquantized Viterbi decoding.
     */
    public static DataBlock createUnconfirmedDataBlock(SymbolMessage symbols)
    {
        return new UnconfirmedDataBlock(P25P1Interleave.deinterleaveDataSymbols(symbols));
    }

    /**
     * Creates a packet data message
     *
     * @param pduSequence containing a packet data header and zero or more data blocks
     * @param nac network access code
     * @param timestamp of the packet sequence
     * @return packet data message parser
     */
    public static P25P1Message createPacketData(PDUSequence pduSequence, int nac, long timestamp)
    {
        if(pduSequence.isKeyManagement()) return new PDUSequenceMessage(pduSequence, nac, timestamp);
        PacketHeader packetHeader = (PacketHeader)pduSequence.getHeader();

        switch(packetHeader.getServiceAccessPoint())
        {
            case UNENCRYPTED_USER_DATA:
                return new PacketMessage(pduSequence, nac, timestamp);
            case SNDCP_PACKET_DATA_CONTROL:
                return new SNDCPPacketMessage(pduSequence, nac, timestamp);
            case PACKET_DATA:
                return new PacketMessage(pduSequence, nac, timestamp);
            case ADDRESS_RESOLUTION_PROTOCOL:
            case CHANNEL_REASSIGNMENT:
            case CIRCUIT_DATA:
            case CIRCUIT_DATA_CONTROL:
            case ENCRYPTED_KEY_MANAGEMENT_MESSAGE:
            case ENCRYPTED_TRUNKING_CONTROL:
            case ENCRYPTED_USER_DATA:
            case EXTENDED_ADDRESS:
            case MOBILE_RADIO_CONFIGURATION:
            case MOBILE_RADIO_LOOPBACK:
            case MOBILE_RADIO_PAGING:
            case MOBILE_RADIO_STATISTICS:
            case MOBILE_RADIO_OUT_OF_SERVICE:
            case REGISTRATION_AND_AUTHORIZATION:
            case SYSTEM_CONFIGURATION:
            case UNENCRYPTED_KEY_MANAGEMENT_MESSAGE:
            case UNENCRYPTED_TRUNKING_CONTROL:
            case UNKNOWN:
            default:
        }

        return new PDUSequenceMessage(pduSequence, nac, timestamp);
    }


        /**
         * Creates an alternate multi-block trunking control message
         *
         * @param pduSequence containing an AMBTC (PDU) header
         * @param nac network access code
         * @param timestamp of the packet sequence
         * @return AMBTC message parser for the specific opcode
         */
    public static P25P1Message createAMBTC(PDUSequence pduSequence, int nac, long timestamp)
    {
        AMBTCHeader ambtcHeader = (AMBTCHeader)pduSequence.getHeader();

        switch(ambtcHeader.getOpcode())
        {
            case ISP_AUTHENTICATION_QUERY_OBSOLETE:
                return new AMBTCAuthenticationQuery(pduSequence, nac, timestamp);
            case ISP_AUTHENTICATION_RESPONSE:
                return new AMBTCAuthenticationResponse(pduSequence, nac, timestamp);
            case ISP_CALL_ALERT_REQUEST:
                return new AMBTCCallAlertRequest(pduSequence, nac, timestamp);
            case ISP_GROUP_AFFILIATION_REQUEST:
                return new AMBTCGroupAffiliationRequest(pduSequence, nac, timestamp);
            case ISP_INDIVIDUAL_DATA_SERVICE_REQUEST:
                return new AMBTCIndividualDataServiceRequest(pduSequence, nac, timestamp);
            case ISP_LOCATION_REGISTRATION_REQUEST:
                return new AMBTCLocationRegistrationRequest(pduSequence, nac, timestamp);
            case ISP_MESSAGE_UPDATE_REQUEST:
                return new AMBTCMessageUpdateRequest(pduSequence, nac, timestamp);
            case ISP_ROAMING_ADDRESS_REQUEST:
                return new AMBTCRoamingAddressRequest(pduSequence, nac, timestamp);
            case ISP_STATUS_QUERY_REQUEST:
                return new AMBTCStatusQueryRequest(pduSequence, nac, timestamp);
            case ISP_STATUS_QUERY_RESPONSE:
                return new AMBTCStatusQueryResponse(pduSequence, nac, timestamp);
            case ISP_STATUS_UPDATE_REQUEST:
                return new AMBTCStatusUpdateRequest(pduSequence, nac, timestamp);
            case ISP_UNIT_ACKNOWLEDGE_RESPONSE:
                return new AMBTCUnitAcknowledgeResponse(pduSequence, nac, timestamp);
            case ISP_UNIT_TO_UNIT_VOICE_SERVICE_REQUEST:
                return new AMBTCUnitToUnitVoiceServiceRequest(pduSequence, nac, timestamp);
            case ISP_UNIT_TO_UNIT_ANSWER_RESPONSE:
                return new AMBTCUnitToUnitAnswerResponse(pduSequence, nac, timestamp);

            case OSP_ADJACENT_STATUS_BROADCAST:
                return new AMBTCAdjacentStatusBroadcast(pduSequence, nac, timestamp);
            case OSP_CALL_ALERT:
                return new AMBTCCallAlert(pduSequence, nac, timestamp);
            case OSP_GROUP_DATA_CHANNEL_GRANT:
                return new AMBTCGroupDataChannelGrant(pduSequence, nac, timestamp);
            case OSP_GROUP_AFFILIATION_QUERY:
                return new AMBTCGroupAffiliationQuery(pduSequence, nac, timestamp);
            case OSP_GROUP_AFFILIATION_RESPONSE:
                return new AMBTCGroupAffiliationResponse(pduSequence, nac, timestamp);
            case OSP_GROUP_VOICE_CHANNEL_GRANT:
                return new AMBTCGroupVoiceChannelGrant(pduSequence, nac, timestamp);
            case OSP_IDENTIFIER_UPDATE_TDMA:
                return new AMBTCFrequencyBandUpdateTDMA(pduSequence, nac, timestamp);
            case OSP_INDIVIDUAL_DATA_CHANNEL_GRANT:
                return new AMBTCIndividualDataChannelGrant(pduSequence, nac, timestamp);
            case OSP_MESSAGE_UPDATE:
                return new AMBTCMessageUpdate(pduSequence, nac, timestamp);
            case OSP_NETWORK_STATUS_BROADCAST:
                return new AMBTCNetworkStatusBroadcast(pduSequence, nac, timestamp);
            case OSP_ADJACENT_STATUS_BROADCAST_UNCOORDINATED_BAND_PLAN:
                return new AMBTCAdjacentStatusBroadcastUncoordinated(pduSequence, nac, timestamp);
            case OSP_RFSS_STATUS_BROADCAST:
                return new AMBTCRFSSStatusBroadcast(pduSequence, nac, timestamp);
            case OSP_ROAMING_ADDRESS_UPDATE:
                return new AMBTCRoamingAddressUpdate(pduSequence, nac, timestamp);
            case OSP_ROAMING_ADDRESS_COMMAND:
                return new AMBTCRoamingAddressResponse(pduSequence, nac, timestamp);
            case OSP_STATUS_QUERY:
                return new AMBTCStatusQuery(pduSequence, nac, timestamp);
            case OSP_STATUS_UPDATE:
                return new AMBTCStatusUpdate(pduSequence, nac, timestamp);
            case OSP_TELEPHONE_INTERCONNECT_VOICE_CHANNEL_GRANT:
                return new AMBTCTelephoneInterconnectChannelGrant(pduSequence, nac, timestamp);
            case OSP_TELEPHONE_INTERCONNECT_VOICE_CHANNEL_GRANT_UPDATE:
                return new AMBTCTelephoneInterconnectChannelGrantUpdate(pduSequence, nac, timestamp);
            case OSP_UNIT_REGISTRATION_RESPONSE:
                return new AMBTCUnitRegistrationResponse(pduSequence, nac, timestamp);
            case OSP_UNIT_TO_UNIT_ANSWER_REQUEST:
                return new AMBTCUnitToUnitAnswerRequest(pduSequence, nac, timestamp);
            case OSP_UNIT_TO_UNIT_VOICE_CHANNEL_GRANT:
                return new AMBTCUnitToUnitVoiceServiceChannelGrant(pduSequence, nac, timestamp);
            case OSP_UNIT_TO_UNIT_VOICE_CHANNEL_GRANT_UPDATE:
                return new AMBTCUnitToUnitVoiceServiceChannelGrantUpdate(pduSequence, nac, timestamp);
            case MOTOROLA_OSP_GROUP_REGROUP_CHANNEL_GRANT:
                return new AMBTCMotorolaGroupRegroupChannelGrant(pduSequence, nac, timestamp);
            default:
                return new PDUSequenceMessage(pduSequence, nac, timestamp);
        }
    }

    /**
     * Creates an unconfirmed multi-block trunking control message
     *
     * @param pduSequence containing a UMBTC (PDU) header
     * @param nac network access code
     * @param timestamp of the packet sequence
     * @return UMBTC message parser for the specific opcode
     */
    public static P25P1Message createUMBTC(PDUSequence pduSequence, int nac, long timestamp)
    {
        if(MotorolaConventionalLocation.matches(pduSequence))
            return new MotorolaConventionalLocation(pduSequence, nac, timestamp);
        Opcode opcode = Opcode.OSP_UNKNOWN;

        if(pduSequence.hasDataBlock(0))
        {
            opcode = Opcode.fromValue(pduSequence.getDataBlock(0).getMessage().getInt(BLOCK_0_UMBTC_OPCODE),
                pduSequence.getHeader().getDirection(), pduSequence.getHeader().getVendor());
        }

        if(opcode == Opcode.ISP_TELEPHONE_INTERCONNECT_EXPLICIT_DIAL_REQUEST)
        {
            return new UMBTCTelephoneInterconnectRequestExplicitDialing(pduSequence, nac, timestamp);
        }

        return new PDUSequenceMessage(pduSequence, nac, timestamp);
    }
}
