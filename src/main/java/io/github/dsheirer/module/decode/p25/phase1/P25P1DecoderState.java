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
package io.github.dsheirer.module.decode.p25.phase1;

import io.github.dsheirer.module.decode.p25.phase1.message.lc.motorola.LCMotorolaBaseStationId;
import io.github.dsheirer.module.decode.p25.phase1.message.lc.LinkControlOpcode;

import com.google.common.eventbus.Subscribe;
import io.github.dsheirer.audio.call.AudioActivityCallEvent;
import io.github.dsheirer.channel.IChannelDescriptor;
import io.github.dsheirer.channel.metadata.activity.ChannelActivityModel;
import io.github.dsheirer.channel.state.ChangeChannelTimeoutEvent;
import io.github.dsheirer.channel.state.DecoderState;
import io.github.dsheirer.channel.state.DecoderStateEvent;
import io.github.dsheirer.channel.state.DecoderStateEvent.Event;
import io.github.dsheirer.channel.state.State;
import io.github.dsheirer.controller.channel.Channel;
import io.github.dsheirer.controller.channel.Channel.ChannelType;
import io.github.dsheirer.controller.channel.ChannelEvent;
import io.github.dsheirer.controller.channel.IChannelEventListener;
import io.github.dsheirer.identifier.Form;
import io.github.dsheirer.identifier.Identifier;
import io.github.dsheirer.identifier.IdentifierClass;
import io.github.dsheirer.identifier.MutableIdentifierCollection;
import io.github.dsheirer.identifier.Role;
import io.github.dsheirer.identifier.alias.TalkerAliasManager;
import io.github.dsheirer.identifier.alias.TalkerAliasIdentifier;
import io.github.dsheirer.identifier.alias.TalkerAliasManagerProvider;
import io.github.dsheirer.identifier.configuration.FrequencyConfigurationIdentifier;
import io.github.dsheirer.identifier.decoder.DecoderLogicalChannelNameIdentifier;
import io.github.dsheirer.identifier.patch.PatchGroupIdentifier;
import io.github.dsheirer.identifier.patch.PatchGroupManager;
import io.github.dsheirer.identifier.patch.PatchGroupPreLoadDataContent;
import io.github.dsheirer.identifier.radio.FullyQualifiedRadioIdentifier;
import io.github.dsheirer.identifier.radio.RadioIdentifier;
import io.github.dsheirer.message.IMessage;
import io.github.dsheirer.message.TimeslotMessage;
import io.github.dsheirer.module.decode.DecoderType;
import io.github.dsheirer.module.decode.event.DecodeEvent;
import io.github.dsheirer.module.decode.event.DecodeEventType;
import io.github.dsheirer.module.decode.event.PlottableDecodeEvent;
import io.github.dsheirer.module.decode.dmr.identifier.P25Location;
import io.github.dsheirer.module.decode.ip.IPacket;
import io.github.dsheirer.module.decode.ip.UnknownPacket;
import io.github.dsheirer.module.decode.ip.cellocator.MCGPPacket;
import io.github.dsheirer.module.decode.ip.icmp.ICMPPacket;
import io.github.dsheirer.module.decode.ip.ipv4.IPV4Packet;
import io.github.dsheirer.module.decode.ip.mototrbo.ars.ARSPacket;
import io.github.dsheirer.module.decode.ip.mototrbo.tms.TMSPacket;
import io.github.dsheirer.module.decode.ip.tier2.Tier2LocationPacket;
import io.github.dsheirer.module.decode.p25.phase1.message.pdu.umbtc.MotorolaConventionalLocation;
import io.github.dsheirer.module.decode.ip.mototrbo.lrrp.LRRPPacket;
import io.github.dsheirer.module.decode.ip.udp.UDPPacket;
import io.github.dsheirer.module.decode.p25.IServiceOptionsProvider;
import io.github.dsheirer.module.decode.p25.P25AffiliationEvent;
import io.github.dsheirer.module.decode.p25.P25DecodeEvent;
import io.github.dsheirer.module.decode.p25.P25DenialEvent;
import io.github.dsheirer.module.decode.p25.P25FrequencyBandValidator;
import io.github.dsheirer.module.decode.p25.P25SignalingEvent;
import io.github.dsheirer.module.decode.p25.P25SignalingSemantics;
import io.github.dsheirer.module.decode.p25.P25RadioPresence;
import io.github.dsheirer.module.decode.p25.P25TrafficChannelManager;
import io.github.dsheirer.module.decode.p25.P25IdentityResolver;
import io.github.dsheirer.module.decode.p25.identifier.channel.APCO25Channel;
import io.github.dsheirer.module.decode.p25.telemetry.P25NetworkConfigurationSnapshot;
import io.github.dsheirer.module.decode.p25.telemetry.P25NetworkConfigurationSnapshotProvider;
import io.github.dsheirer.module.decode.p25.telemetry.P25NetworkConfigurationStabilizer;
import io.github.dsheirer.module.decode.p25.telemetry.P25SiteMetadataPublisher;
import io.github.dsheirer.module.decode.p25.phase1.message.IFrequencyBand;
import io.github.dsheirer.module.decode.p25.phase1.message.P25P1Message;
import io.github.dsheirer.module.decode.p25.phase1.message.hdu.HDUMessage;
import io.github.dsheirer.module.decode.p25.phase1.message.hdu.HeaderData;
import io.github.dsheirer.module.decode.p25.phase1.message.lc.LinkControlWord;
import io.github.dsheirer.module.decode.p25.phase1.message.lc.l3harris.LCHarrisReturnToControlChannel;
import io.github.dsheirer.module.decode.p25.phase1.message.lc.l3harris.LCHarrisGroupVoiceChannelUpdate;
import io.github.dsheirer.module.decode.p25.phase1.message.tsbk.harris.L3HarrisRepeaterMessage;
import io.github.dsheirer.module.decode.p25.phase1.message.tsbk.harris.osp.L3HarrisEmergencyCancellation;
import io.github.dsheirer.module.decode.p25.phase1.message.lc.l3harris.LCHarrisTalkerAliasBase;
import io.github.dsheirer.module.decode.p25.phase1.message.lc.l3harris.LCHarrisTalkerAliasBlock1;
import io.github.dsheirer.module.decode.p25.phase1.message.lc.l3harris.LCHarrisTalkerAliasBlock3;
import io.github.dsheirer.module.decode.p25.phase1.message.lc.l3harris.LCHarrisTalkerAliasComplete;
import io.github.dsheirer.module.decode.p25.phase1.message.lc.l3harris.LCHarrisTalkerGPSComplete;
import io.github.dsheirer.module.decode.p25.phase1.message.lc.tait.LCTaitTalkerAlias;
import io.github.dsheirer.module.decode.p25.phase1.message.lc.motorola.LCMotorolaEmergencyAlarmActivation;
import io.github.dsheirer.module.decode.p25.phase1.message.lc.motorola.LCMotorolaTalkComplete;
import io.github.dsheirer.module.decode.p25.phase1.message.lc.motorola.LCMotorolaUnitGPS;
import io.github.dsheirer.module.decode.p25.phase1.message.lc.motorola.MotorolaTalkerAliasComplete;
import io.github.dsheirer.module.decode.p25.phase1.message.lc.standard.LCCallTermination;
import io.github.dsheirer.module.decode.p25.phase1.message.lc.standard.LCExtendedFunctionCommand;
import io.github.dsheirer.module.decode.p25.phase1.message.lc.standard.LCExtendedFunctionCommandExtended;
import io.github.dsheirer.module.decode.p25.phase1.message.lc.standard.LCMessageUpdate;
import io.github.dsheirer.module.decode.p25.phase1.message.lc.standard.LCMessageUpdateExtended;
import io.github.dsheirer.module.decode.p25.phase1.message.lc.standard.LCNetworkStatusBroadcast;
import io.github.dsheirer.module.decode.p25.phase1.message.lc.standard.LCNetworkStatusBroadcastExplicit;
import io.github.dsheirer.module.decode.p25.phase1.message.lc.standard.LCRFSSStatusBroadcast;
import io.github.dsheirer.module.decode.p25.phase1.message.lc.standard.LCRFSSStatusBroadcastExplicit;
import io.github.dsheirer.module.decode.p25.phase1.message.lc.standard.LCStatusUpdate;
import io.github.dsheirer.module.decode.p25.phase1.message.lc.standard.LCStatusUpdateExtended;
import io.github.dsheirer.module.decode.p25.phase1.message.lc.standard.LCTelephoneInterconnectAnswerRequest;
import io.github.dsheirer.module.decode.p25.phase1.message.ldu.EncryptionSyncParameters;
import io.github.dsheirer.module.decode.p25.phase1.message.ldu.LDU1Message;
import io.github.dsheirer.module.decode.p25.phase1.message.ldu.LDU2Message;
import io.github.dsheirer.module.decode.p25.phase1.message.pdu.PDUMessage;
import io.github.dsheirer.module.decode.p25.phase1.message.pdu.PDUSequenceMessage;
import io.github.dsheirer.module.decode.p25.phase1.message.pdu.ambtc.AMBTCMessage;
import io.github.dsheirer.module.decode.p25.phase1.message.pdu.ambtc.isp.AMBTCAuthenticationResponse;
import io.github.dsheirer.module.decode.p25.phase1.message.pdu.ambtc.isp.AMBTCGroupAffiliationRequest;
import io.github.dsheirer.module.decode.p25.phase1.message.pdu.ambtc.isp.AMBTCIndividualDataServiceRequest;
import io.github.dsheirer.module.decode.p25.phase1.message.pdu.ambtc.isp.AMBTCLocationRegistrationRequest;
import io.github.dsheirer.module.decode.p25.phase1.message.pdu.ambtc.isp.AMBTCMessageUpdateRequest;
import io.github.dsheirer.module.decode.p25.phase1.message.pdu.ambtc.isp.AMBTCUnitAcknowledgeResponse;
import io.github.dsheirer.module.decode.p25.phase1.message.pdu.ambtc.isp.AMBTCUnitToUnitAnswerResponse;
import io.github.dsheirer.module.decode.p25.phase1.message.pdu.ambtc.isp.AMBTCUnitToUnitVoiceServiceRequest;
import io.github.dsheirer.module.decode.p25.phase1.message.pdu.ambtc.osp.AMBTCGroupAffiliationResponse;
import io.github.dsheirer.module.decode.p25.phase1.message.pdu.ambtc.osp.AMBTCGroupDataChannelGrant;
import io.github.dsheirer.module.decode.p25.phase1.message.pdu.ambtc.osp.AMBTCGroupVoiceChannelGrant;
import io.github.dsheirer.module.decode.p25.phase1.message.pdu.ambtc.osp.AMBTCIndividualDataChannelGrant;
import io.github.dsheirer.module.decode.p25.phase1.message.pdu.ambtc.osp.AMBTCMessageUpdate;
import io.github.dsheirer.module.decode.p25.phase1.message.pdu.ambtc.osp.AMBTCMotorolaGroupRegroupChannelGrant;
import io.github.dsheirer.module.decode.p25.phase1.message.pdu.ambtc.osp.AMBTCNetworkStatusBroadcast;
import io.github.dsheirer.module.decode.p25.phase1.message.pdu.ambtc.osp.AMBTCRFSSStatusBroadcast;
import io.github.dsheirer.module.decode.p25.phase1.message.pdu.ambtc.osp.AMBTCStatusUpdate;
import io.github.dsheirer.module.decode.p25.phase1.message.pdu.ambtc.osp.AMBTCTelephoneInterconnectChannelGrant;
import io.github.dsheirer.module.decode.p25.phase1.message.pdu.ambtc.osp.AMBTCTelephoneInterconnectChannelGrantUpdate;
import io.github.dsheirer.module.decode.p25.phase1.message.pdu.ambtc.osp.AMBTCUnitRegistrationResponse;
import io.github.dsheirer.module.decode.p25.phase1.message.pdu.ambtc.osp.AMBTCUnitToUnitVoiceServiceChannelGrant;
import io.github.dsheirer.module.decode.p25.phase1.message.pdu.ambtc.osp.AMBTCUnitToUnitVoiceServiceChannelGrantUpdate;
import io.github.dsheirer.module.decode.p25.phase1.message.pdu.packet.PacketMessage;
import io.github.dsheirer.module.decode.p25.phase1.message.pdu.packet.sndcp.SNDCPPacketMessage;
import io.github.dsheirer.module.decode.p25.phase1.message.pdu.response.ResponseMessage;
import io.github.dsheirer.module.decode.p25.phase1.message.pdu.umbtc.isp.UMBTCTelephoneInterconnectRequestExplicitDialing;
import io.github.dsheirer.module.decode.p25.phase1.message.tdu.TDULCMessage;
import io.github.dsheirer.module.decode.p25.phase1.message.tsbk.Opcode;
import io.github.dsheirer.module.decode.p25.phase1.message.tsbk.TSBKMessage;
import io.github.dsheirer.module.decode.p25.phase1.message.tsbk.harris.osp.L3HarrisGroupRegroupExplicitEncryptionCommand;
import io.github.dsheirer.module.decode.p25.phase1.message.tsbk.motorola.osp.MotorolaAcknowledgeResponse;
import io.github.dsheirer.module.decode.p25.phase1.message.tsbk.motorola.osp.MotorolaDenyResponse;
import io.github.dsheirer.module.decode.p25.phase1.message.tsbk.motorola.osp.MotorolaExplicitTDMADataChannelAnnouncement;
import io.github.dsheirer.module.decode.p25.phase1.message.tsbk.motorola.osp.MotorolaExtendedFunctionCommand;
import io.github.dsheirer.module.decode.p25.phase1.message.tsbk.motorola.osp.MotorolaGroupRegroupChannelGrant;
import io.github.dsheirer.module.decode.p25.phase1.message.tsbk.motorola.osp.MotorolaGroupRegroupChannelUpdate;
import io.github.dsheirer.module.decode.p25.phase1.message.tsbk.motorola.osp.MotorolaQueuedResponse;
import io.github.dsheirer.module.decode.p25.phase1.message.tsbk.standard.isp.CancelServiceRequest;
import io.github.dsheirer.module.decode.p25.phase1.message.tsbk.standard.isp.ExtendedFunctionResponse;
import io.github.dsheirer.module.decode.p25.phase1.message.tsbk.standard.isp.GroupAffiliationQueryResponse;
import io.github.dsheirer.module.decode.p25.phase1.message.tsbk.standard.isp.GroupAffiliationRequest;
import io.github.dsheirer.module.decode.p25.phase1.message.tsbk.standard.isp.GroupDataServiceRequest;
import io.github.dsheirer.module.decode.p25.phase1.message.tsbk.standard.isp.GroupVoiceServiceRequest;
import io.github.dsheirer.module.decode.p25.phase1.message.tsbk.standard.isp.IndividualDataServiceRequest;
import io.github.dsheirer.module.decode.p25.phase1.message.tsbk.standard.isp.LocationRegistrationRequest;
import io.github.dsheirer.module.decode.p25.phase1.message.tsbk.standard.isp.MessageUpdateRequest;
import io.github.dsheirer.module.decode.p25.phase1.message.tsbk.standard.isp.SNDCPDataChannelRequest;
import io.github.dsheirer.module.decode.p25.phase1.message.tsbk.standard.isp.SNDCPDataPageResponse;
import io.github.dsheirer.module.decode.p25.phase1.message.tsbk.standard.isp.SNDCPReconnectRequest;
import io.github.dsheirer.module.decode.p25.phase1.message.tsbk.standard.isp.StatusQueryRequest;
import io.github.dsheirer.module.decode.p25.phase1.message.tsbk.standard.isp.StatusQueryResponse;
import io.github.dsheirer.module.decode.p25.phase1.message.tsbk.standard.isp.StatusUpdateRequest;
import io.github.dsheirer.module.decode.p25.phase1.message.tsbk.standard.isp.TelephoneInterconnectAnswerResponse;
import io.github.dsheirer.module.decode.p25.phase1.message.tsbk.standard.isp.UnitAcknowledgeResponse;
import io.github.dsheirer.module.decode.p25.phase1.message.tsbk.standard.isp.UnitDeRegistrationRequest;
import io.github.dsheirer.module.decode.p25.phase1.message.tsbk.standard.isp.UnitRegistrationRequest;
import io.github.dsheirer.module.decode.p25.phase1.message.tsbk.standard.isp.UnitToUnitVoiceServiceAnswerResponse;
import io.github.dsheirer.module.decode.p25.phase1.message.tsbk.standard.isp.UnitToUnitVoiceServiceRequest;
import io.github.dsheirer.module.decode.p25.phase1.message.tsbk.standard.osp.AcknowledgeResponse;
import io.github.dsheirer.module.decode.p25.phase1.message.tsbk.standard.osp.DenyResponse;
import io.github.dsheirer.module.decode.p25.phase1.message.tsbk.standard.osp.ExtendedFunctionCommand;
import io.github.dsheirer.module.decode.p25.phase1.message.tsbk.standard.osp.GroupAffiliationResponse;
import io.github.dsheirer.module.decode.p25.phase1.message.tsbk.standard.osp.GroupDataChannelGrant;
import io.github.dsheirer.module.decode.p25.phase1.message.tsbk.standard.osp.GroupVoiceChannelGrant;
import io.github.dsheirer.module.decode.p25.phase1.message.tsbk.standard.osp.GroupVoiceChannelGrantUpdate;
import io.github.dsheirer.module.decode.p25.phase1.message.tsbk.standard.osp.GroupVoiceChannelGrantUpdateExplicit;
import io.github.dsheirer.module.decode.p25.phase1.message.tsbk.standard.osp.LocationRegistrationResponse;
import io.github.dsheirer.module.decode.p25.phase1.message.tsbk.standard.osp.MessageUpdate;
import io.github.dsheirer.module.decode.p25.phase1.message.tsbk.standard.osp.NetworkStatusBroadcast;
import io.github.dsheirer.module.decode.p25.phase1.message.tsbk.standard.osp.QueuedResponse;
import io.github.dsheirer.module.decode.p25.phase1.message.tsbk.standard.osp.RFSSStatusBroadcast;
import io.github.dsheirer.module.decode.p25.phase1.message.tsbk.standard.osp.RoamingAddressCommand;
import io.github.dsheirer.module.decode.p25.phase1.message.tsbk.standard.osp.SNDCPDataChannelGrant;
import io.github.dsheirer.module.decode.p25.phase1.message.tsbk.standard.osp.StatusQuery;
import io.github.dsheirer.module.decode.p25.phase1.message.tsbk.standard.osp.StatusUpdate;
import io.github.dsheirer.module.decode.p25.phase1.message.tsbk.standard.osp.TelephoneInterconnectAnswerRequest;
import io.github.dsheirer.module.decode.p25.phase1.message.tsbk.standard.osp.TelephoneInterconnectVoiceChannelGrant;
import io.github.dsheirer.module.decode.p25.phase1.message.tsbk.standard.osp.TelephoneInterconnectVoiceChannelGrantUpdate;
import io.github.dsheirer.module.decode.p25.phase1.message.tsbk.standard.osp.UnitDeRegistrationAcknowledge;
import io.github.dsheirer.module.decode.p25.phase1.message.tsbk.standard.osp.UnitRegistrationResponse;
import io.github.dsheirer.module.decode.p25.phase1.message.tsbk.standard.osp.UnitToUnitVoiceChannelGrant;
import io.github.dsheirer.module.decode.p25.phase1.message.tsbk.standard.osp.UnitToUnitVoiceChannelGrantUpdate;
import io.github.dsheirer.module.decode.p25.reference.Direction;
import io.github.dsheirer.module.decode.p25.reference.ServiceOptions;
import io.github.dsheirer.module.decode.p25.reference.Response;
import io.github.dsheirer.module.decode.p25.reference.VoiceServiceOptions;
import io.github.dsheirer.preference.encryption.VoiceEncryptionDisplay;
import io.github.dsheirer.protocol.Protocol;
import io.github.dsheirer.sample.Listener;
import io.github.dsheirer.util.PacketUtil;
import java.util.Collections;
import java.util.List;
import org.jdesktop.swingx.mapviewer.GeoPosition;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Decoder state for an APCO25 channel.  Maintains the call/data/idle state of the channel and produces events by
 * monitoring the decoded message stream.
 */
public class P25P1DecoderState extends DecoderState implements IChannelEventListener,
    P25NetworkConfigurationSnapshotProvider, TalkerAliasManagerProvider
{
    private static final Logger LOGGER = LoggerFactory.getLogger(P25P1DecoderState.class);
    private static final String CALL_ALERT_LABEL = "CALL ALERT";
    private static final String GROUP_AFFILIATION_LABEL = "GROUP AFFILIATION";
    private static final String STATUS_QUERY_LABEL = "STATUS QUERY";
    private static final String UNIT_AND_USER_STATUS_LABEL = "UNIT AND USER STATUS";
    private static final String UNIT_REGISTRATION_LABEL = "UNIT REGISTRATION";
    private static final String UNIT_LABEL = "UNIT:";
    private static final String USER_LABEL = " USER:";
    private static final String REASON_LABEL = " REASON: ";
    private static final String ARGUMENTS_LABEL = " ARGUMENTS:";
    private static final String ANNOUNCEMENT_GROUP_LABEL = " ANNOUNCEMENT GROUP:";
    private static final String ROAMING_ADDRESS_LABEL = "ROAMING ADDRESS";
    private static final String MESSAGE_LABEL = "MESSAGE:";
    private final Channel mChannel;
    private final DecoderType mDecoderType;
    private final Modulation mModulation;
    private final boolean mSiteMetadataEnabled;
    private final PatchGroupManager mPatchGroupManager = new PatchGroupManager();
    private final P25P1NetworkConfigurationMonitor mNetworkConfigurationMonitor;
    private final P25NetworkConfigurationStabilizer mNetworkConfigurationStabilizer;
    private final P25SiteMetadataPublisher mSiteMetadataPublisher;
    private final Listener<ChannelEvent> mChannelEventListener;
    private final P25TrafficChannelManager mTrafficChannelManager;
    private long mControlNACFrequency;
    private volatile long mSourceFrequency;
    private ServiceOptions mCurrentServiceOptions;
    //HDU/LDU2 algorithm IDs take precedence over a contradictory encrypted LC service flag.
    private Boolean mCallEncryptedByAlgorithm;
    //Keep raw LC participants separate from patch-resolved presentation identifiers.
    private Identifier<?> mAlgorithmSource;
    private Identifier<?> mAlgorithmTarget;
    private final RadioIdentifier[] mHarrisTalkerAliasRadios = new RadioIdentifier[2];
    private final boolean[] mHarrisTalkerAliasSourceInvalid = new boolean[2];
    private long mTalkerAliasReceptionGeneration;
    private RadioIdentifier mContextTalkerAliasSource;
    private int mContextTalkerAliasSourceNac = -1;
    private int mTalkerAliasNac = -1;

    /**
     * Constructs an APCO-25 decoder state with an optional traffic channel manager.
     * @param channel with configuration details
     * @param trafficChannelManager for handling traffic channel grants.
     */
    public P25P1DecoderState(Channel channel, P25TrafficChannelManager trafficChannelManager)
    {
        this(channel, trafficChannelManager, new P25NetworkConfigurationStabilizer("P25_PHASE_1"));
    }

    /** Package-private constructor for sharing a pre-observed network identity in focused decoder tests. */
    P25P1DecoderState(Channel channel, P25TrafficChannelManager trafficChannelManager,
                      P25NetworkConfigurationStabilizer networkConfigurationStabilizer)
    {
        mChannel = channel;
        mNetworkConfigurationStabilizer = networkConfigurationStabilizer != null ? networkConfigurationStabilizer :
            new P25NetworkConfigurationStabilizer("P25_PHASE_1");
        mDecoderType = channel.getDecodeConfiguration().getDecoderType();
        mSiteMetadataEnabled = channel.isStandardChannel() && channel.getDecodeConfiguration() instanceof DecodeConfigP25;

        if(channel.getDecodeConfiguration() instanceof DecodeConfigP25Phase1 p25)
        {
            mModulation = p25.getModulation();
        }
        else if(channel.getDecodeConfiguration() instanceof DecodeConfigP25Conventional conventional)
        {
            mModulation = conventional.getModulation();
        }
        else
        {
            throw new IllegalArgumentException("Unrecognized P25 Phase 1 decoder configuration [" +
                channel.getDecodeConfiguration() + "]");
        }

        mNetworkConfigurationMonitor = new P25P1NetworkConfigurationMonitor(mModulation,
            mNetworkConfigurationStabilizer);

        if(trafficChannelManager != null)
        {
            mTrafficChannelManager = trafficChannelManager;
            mChannelEventListener = trafficChannelManager.getChannelEventListener();
        }
        else
        {
            mTrafficChannelManager = new P25TrafficChannelManager(channel);

            if(mDecoderType == DecoderType.P25_CONVENTIONAL)
            {
                //Conventional P25 owns this manager privately, so forward its call lifecycle events through this
                //decoder state. Otherwise audio and state changes are visible while activity listeners see no calls.
                mTrafficChannelManager.addDecodeEventListener(this::broadcast);
            }

            //Do nothing with channel events if we're not configured to process traffic channels
            mChannelEventListener = channelEvent -> {};
        }
        if(mSiteMetadataEnabled)
        {
            mTrafficChannelManager.setControlSnapshotSupplier(mNetworkConfigurationStabilizer::getSnapshot);
        }
        mSiteMetadataPublisher = new P25SiteMetadataPublisher(mChannel, mTrafficChannelManager::getSiteSnapshot,
            this::hasInterModuleEventBus,
            event -> getInterModuleEventBus().post(event), () -> mSourceFrequency);
    }

    /**
     * Constructs an APCO-25 decoder state for a traffic channel.
     * @param channel with configuration details
     */
    public P25P1DecoderState(Channel channel)
    {
        this(channel, null);
    }

    /** Connects the privately owned conventional tracker to the shared bounded Live activity ingress. */
    public void setChannelActivityModel(ChannelActivityModel model)
    {
        mTrafficChannelManager.setChannelActivityModel(model);
    }

    /**
     * Modulation type for the decoder
     */
    public Modulation getModulation()
    {
        return mModulation;
    }

    /**
     * Identifies the decoder type
     */
    @Override
    public DecoderType getDecoderType()
    {
        return mDecoderType;
    }

    /**
     * Implements the IChannelEventListener interface to receive traffic channel teardown notifications so that the
     * traffic channel manager can manage traffic channel allocations.
     */
    @Override
    public Listener<ChannelEvent> getChannelEventListener()
    {
        return mChannelEventListener;
    }

    /**
     * Processes an identifier collection to harvest Patch Groups to preload when this channel is first starting up.
     * @param preLoadDataContent containing an identifier collection with optional patch group identifier(s).
     */
    @Subscribe
    public void process(PatchGroupPreLoadDataContent preLoadDataContent)
    {
        for(Identifier identifier: preLoadDataContent.getData().getIdentifiers(Role.TO))
        {
            if(identifier instanceof PatchGroupIdentifier patchGroupIdentifier)
            {
                mPatchGroupManager.addPatchGroup(patchGroupIdentifier, preLoadDataContent.getTimestamp());
                observeManagedPatchGroup(patchGroupIdentifier,
                    preLoadDataContent.getTimestamp());
            }
        }
    }

    /**
     * Primary message processing method.
     */
    @Override
    public synchronized void receive(IMessage iMessage)
    {
        if(iMessage instanceof P25P1Message message)
        {
            if(mChannel.isTrafficChannel() && P25P1ControlNACAuthority.isControlFamily(message))
            {
                return;
            }

            //The standard control-channel message processor is the sole NAC authority. Any message reaching this
            //state has already passed that gate; traffic and conventional decoders retain their normal NAC behavior.
            if(message.isValid() && message.getNAC().getValue() instanceof Integer nac)
            {
                if(mTalkerAliasNac >= 0 && mTalkerAliasNac != nac) resetHarrisTalkerAliasSource();
                mTalkerAliasNac = nac;
            }
            getIdentifierCollection().update(message.getNAC());
            if(isTrunkedControlChannel() && message.isValid())
            {
                mTrafficChannelManager.observeControlSource(message.getTimestamp());
            }

            switch(message.getDUID())
            {
                case ALTERNATE_MULTI_BLOCK_TRUNKING_CONTROL:
                    processAMBTC(message);
                    break;
                case HEADER_DATA_UNIT:
                    processHDU(message);
                    break;
                case IP_PACKET_DATA:
                    processPacketData(message);
                    break;
                case LOGICAL_LINK_DATA_UNIT_1, LOGICAL_LINK_DATA_UNIT_2:
                    processLDU(message);
                    break;
                case PACKET_DATA_UNIT_BLOCK_1:
                    processPDU(message);
                    break;
                case SUBNETWORK_DEPENDENT_CONVERGENCE_PROTOCOL:
                    processSNDCP(message);
                    break;
                case TERMINATOR_DATA_UNIT:
                    processTDU(message);
                    break;
                case TERMINATOR_DATA_UNIT_LINK_CONTROL:
                    processTDULC(message);
                    break;
                case TRUNKING_SIGNALING_BLOCK_1, TRUNKING_SIGNALING_BLOCK_2, TRUNKING_SIGNALING_BLOCK_3:
                    processTSBK(message);
                    break;
                case UNCONFIRMED_MULTI_BLOCK_TRUNKING_CONTROL:
                    processUMBTC(message);
                    break;
                case UNKNOWN:
                    break;
                default:
                    break;
            }
        }
        else if(isTrunkedControlChannel())
        {
            //Derived voice/link-control messages do not carry their source NID. They are traffic-channel artifacts and
            //must not bypass the control-channel NAC authority gate.
            return;
        }
        else if(iMessage instanceof LCHarrisTalkerAliasComplete talkerAlias)
        {
            processTalkerAlias(talkerAlias);
        }
        else if(iMessage instanceof MotorolaTalkerAliasComplete talkerAlias && talkerAlias.isValid())
        {
            if(talkerAlias.getFormatValue() == 0)
            {
                var identifiers = new MutableIdentifierCollection(getIdentifierCollection().getIdentifiers());
                identifiers.remove(IdentifierClass.USER);
                broadcast(P25DecodeEvent.builder(DecodeEventType.TEXT_MESSAGE, talkerAlias.getTimestamp())
                    .channel(getCurrentChannel()).identifiers(identifiers)
                    .details("Motorola structured text: " + talkerAlias.getStructuredText()).build());
            }
            else
            {
                mTrafficChannelManager.processP1MotorolaTalkerAlias(getCurrentFrequency(), talkerAlias.getRadio(),
                    talkerAlias.getTalkgroup(), talkerAlias.getAlias(), getIdentifierCollection(),
                    talkerAlias.getTimestamp());
            }
        }
        else if(iMessage instanceof LinkControlWord lcw)
        {
            processLC(lcw, iMessage.getTimestamp(), false);
        }

        publishSiteMetadata(iMessage.getTimestamp());
    }

    private boolean isTrunkedControlChannel()
    {
        return mChannel.isStandardChannel() && mDecoderType == DecoderType.P25_PHASE1;
    }

    private void clearControlNAC()
    {
        if(isTrunkedControlChannel())
        {
            getIdentifierCollection().remove(IdentifierClass.NETWORK, Form.NETWORK_ACCESS_CODE, Role.BROADCAST);
        }
    }

    private boolean isResolvedChannel(IChannelDescriptor channel)
    {
        if(isTrunkedControlChannel() && channel instanceof APCO25Channel apco25Channel)
        {
            return mTrafficChannelManager.resolveControlChannel(apco25Channel);
        }

        return P25FrequencyBandValidator.isResolvedChannel(channel);
    }

    private void updateControlNACFrequency(long frequency)
    {
        if(isTrunkedControlChannel() && frequency > 0)
        {
            if(mControlNACFrequency > 0 && mControlNACFrequency != frequency)
            {
                clearControlNAC();
            }

            mControlNACFrequency = frequency;
        }
    }

    private void observeNetworkConfiguration(P25NetworkConfigurationSnapshot observation, long timestamp)
    {
        mNetworkConfigurationStabilizer.observe(observation, timestamp, mSourceFrequency);

        if(isTrunkedControlChannel() && observation != null)
        {
            mTrafficChannelManager.processNetworkConfigurationIdentity(
                mNetworkConfigurationStabilizer.getStableSiteIdentity(),
                observation.siteStatus() != null ? observation.siteStatus().wuidLeaseMinutes() : null, timestamp);
        }

        publishSiteMetadata(timestamp);
    }

    private void processVoiceBaseStationId(
        LCMotorolaBaseStationId bsi, long timestamp)
    {
        if(hasInterModuleEventBus())
        {
            var request = mTrafficChannelManager.voiceBsiRequest(mChannel, bsi, getCurrentFrequency(), timestamp);
            if(request != null) getInterModuleEventBus().post(request);
        }
    }

    private void publishSiteMetadata(long timestamp)
    {
        if(mSiteMetadataEnabled)
        {
            mSiteMetadataPublisher.publish(timestamp);
        }
    }

    /**
     * Process a fully reassembled L3Harris talker alias on the current traffic channel.
     * @param talkerAlias reassembled.
     */
    private void processTalkerAlias(LCHarrisTalkerAliasComplete talkerAlias)
    {
        int pair = talkerAlias.getConveyanceIndex();
        Identifier identifier = getIdentifierCollection().getFromIdentifier();
        RadioIdentifier currentRadio = identifier instanceof RadioIdentifier radioIdentifier ? radioIdentifier : null;

        if(talkerAlias.isValid() && !mHarrisTalkerAliasSourceInvalid[pair] && mHarrisTalkerAliasRadios[pair] != null &&
            mHarrisTalkerAliasRadios[pair].equals(currentRadio))
        {
            mTrafficChannelManager.processP1HarrisTalkerAlias(getCurrentFrequency(), mHarrisTalkerAliasRadios[pair],
                talkerAlias.getTalkerAlias(), getIdentifierCollection(), talkerAlias.getTimestamp());
        }

        mHarrisTalkerAliasRadios[pair] = null;
        mHarrisTalkerAliasSourceInvalid[pair] = false;
    }

    private void observeHarrisTalkerAliasFragment(LCHarrisTalkerAliasBase fragment)
    {
        int pair = fragment.getConveyanceIndex();
        Identifier identifier = getIdentifierCollection().getFromIdentifier();
        RadioIdentifier currentRadio = identifier instanceof RadioIdentifier radioIdentifier ? radioIdentifier : null;

        if(fragment instanceof LCHarrisTalkerAliasBlock1 || fragment instanceof LCHarrisTalkerAliasBlock3)
        {
            mHarrisTalkerAliasRadios[pair] = currentRadio;
            mHarrisTalkerAliasSourceInvalid[pair] = currentRadio == null;
        }
        else if(!mHarrisTalkerAliasSourceInvalid[pair])
        {
            if(mHarrisTalkerAliasRadios[pair] == null || !mHarrisTalkerAliasRadios[pair].equals(currentRadio))
            {
                mHarrisTalkerAliasRadios[pair] = null;
                mHarrisTalkerAliasSourceInvalid[pair] = true;
            }
        }
    }

    private void resetHarrisTalkerAliasSource()
    {
        mTalkerAliasReceptionGeneration++;
        mHarrisTalkerAliasRadios[0] = null;
        mHarrisTalkerAliasRadios[1] = null;
        mHarrisTalkerAliasSourceInvalid[0] = false;
        mHarrisTalkerAliasSourceInvalid[1] = false;
        mContextTalkerAliasSource = null;
        mContextTalkerAliasSourceNac = -1;
    }

    /** Tait's text-only LC can enrich only the already accepted current source. */
    private void processTaitTalkerAlias(LCTaitTalkerAlias message, long timestamp)
    {
        long generation = mTalkerAliasReceptionGeneration;
        Identifier<?> from = getIdentifierCollection().getFromIdentifier();
        RadioIdentifier radio = from instanceof RadioIdentifier value ? value : null;
        TalkerAliasIdentifier decoded = message.getTalkerAlias();
        TalkerAliasIdentifier owned = decoded != null ? decoded.bindTo(getIdentifierCollection()) : null;
        if(owned != null && mContextTalkerAliasSource != null && mContextTalkerAliasSourceNac == mTalkerAliasNac &&
            owned.matchesSource(mContextTalkerAliasSource) &&
            mTrafficChannelManager.processP1TaitTalkerAlias(getCurrentFrequency(), radio,
            owned, getIdentifierCollection(), timestamp) && generation == mTalkerAliasReceptionGeneration &&
            owned.matchesContext(getIdentifierCollection()))
        {
            getIdentifierCollection().update(owned);
        }
    }

    @Override
    public TalkerAliasManager getTalkerAliasManager()
    {
        return mTrafficChannelManager.getTalkerAliasManager();
    }

    /**
     * Processes a control channel directed traffic channel grant.
     * @param channel to allocate
     * @param serviceOptions for the channel
     * @param identifiers to add to the current identifier collection
     * @param opcode that identifies the type of channel grant
     * @param timestamp when the channel grant occurred.
     */
    private void processControlTrafficGrant(APCO25Channel channel, ServiceOptions serviceOptions,
                                            List<Identifier> identifiers, Opcode opcode, long timestamp)
    {
        if(isTrunkedControlChannel() && isResolvedChannel(channel))
        {
            MutableIdentifierCollection mic = getMutableIdentifierCollection(identifiers, timestamp);
            mTrafficChannelManager.enrichMutableIdentifiers(mic, timestamp);
            mTrafficChannelManager.processP1ControlDirectedChannelGrant(channel, serviceOptions, mic, opcode, timestamp);
        }
    }

    /**
     * Processes a control channel announced update to a traffic channel
     * @param channel where the call activity is happening.
     * @param serviceOptions for the call, optional null.
     * @param identifiers involved in the call
     * @param opcode for the update
     * @param timestamp of the message
     */
    private void processControlAnnouncedTrafficUpdate(APCO25Channel channel, ServiceOptions serviceOptions,
                                                      List<Identifier> identifiers, Opcode opcode, long timestamp)
    {
        if(!isTrunkedControlChannel() || !isResolvedChannel(channel))
        {
            return;
        }

        MutableIdentifierCollection mic = getMutableIdentifierCollection(identifiers, timestamp);
        mTrafficChannelManager.enrichMutableIdentifiers(mic, timestamp);
        mTrafficChannelManager.processP1ControlAnnouncedTrafficUpdate(channel, serviceOptions, mic, opcode, timestamp);
    }

    /**
     * Creates a decode event type from the link control word
     */
    private DecodeEventType getLCDecodeEventType(LinkControlWord lcw, boolean encrypted)
    {
        switch(lcw.getOpcode())
        {
            case GROUP_VOICE_CHANNEL_USER, HARRIS_GROUP_VOICE_CHANNEL_USER:
                return encrypted ? DecodeEventType.CALL_GROUP_ENCRYPTED : DecodeEventType.CALL_GROUP;
            case MOTOROLA_GROUP_REGROUP_VOICE_CHANNEL_USER:
                return encrypted ? DecodeEventType.CALL_PATCH_GROUP_ENCRYPTED : DecodeEventType.CALL_PATCH_GROUP;
            case TELEPHONE_INTERCONNECT_VOICE_CHANNEL_USER:
                return encrypted ? DecodeEventType.CALL_INTERCONNECT_ENCRYPTED : DecodeEventType.CALL_INTERCONNECT;
            case UNIT_TO_UNIT_VOICE_CHANNEL_USER, UNIT_TO_UNIT_VOICE_CHANNEL_USER_EXTENDED:
                return encrypted ? DecodeEventType.CALL_UNIT_TO_UNIT_ENCRYPTED : DecodeEventType.CALL_UNIT_TO_UNIT;
            default:
                return encrypted ? DecodeEventType.CALL_ENCRYPTED : DecodeEventType.CALL;
        }
    }

    /**
     * Link Control (LC) Channel user (ie current user on this channel).
     */
    private void processLCChannelUser(LinkControlWord lcw, long timestamp)
    {
        if(lcw.isValid() && !lcw.isEncrypted())
        {
            //An explicit unknown source must not leave a previous radio as the owner of later source-less text.
            //Keep generic call-continuity handling below independent of this stricter alias admission anchor.
            mContextTalkerAliasSource = null;
            mContextTalkerAliasSourceNac = -1;
            for(Identifier<?> identifier: lcw.getIdentifiers())
            {
                if(identifier instanceof RadioIdentifier radio && radio.getRole() == Role.FROM && radio.isValid())
                {
                    mContextTalkerAliasSource = radio;
                    mContextTalkerAliasSourceNac = mTalkerAliasNac;
                    break;
                }
            }
            if(mContextTalkerAliasSource == null) resetHarrisTalkerAliasSource();
        }
        for(Identifier<?> participant: lcw.getIdentifiers())
        {
            if(!participant.isValid() || (participant.getRole() != Role.FROM && participant.getRole() != Role.TO))
            {
                continue;
            }

            Identifier<?> previous = participant.getRole() == Role.FROM ? mAlgorithmSource : mAlgorithmTarget;

            if(previous != null && !java.util.Objects.equals(previous.getValue(), participant.getValue()))
            {
                mCallEncryptedByAlgorithm = null;
            }

            if(participant.getRole() == Role.FROM)
            {
                mAlgorithmSource = participant;
            }
            else
            {
                mAlgorithmTarget = participant;
            }
        }

        ServiceOptions serviceOptions;

        if(lcw instanceof IServiceOptionsProvider sop)
        {
            serviceOptions = sop.getServiceOptions();

            if(serviceOptions != null && serviceOptions.isEncrypted() && Boolean.FALSE.equals(mCallEncryptedByAlgorithm))
            {
                serviceOptions = VoiceServiceOptions.createUnencrypted(serviceOptions);
            }
        }
        else if(lcw.isEncrypted())
        {
            serviceOptions = VoiceServiceOptions.createEncrypted();
        }
        else
        {
            serviceOptions = VoiceServiceOptions.createUnencrypted();
        }

        DecodeEventType decodeEventType = getLCDecodeEventType(lcw, serviceOptions.isEncrypted());
        MutableIdentifierCollection mic = getMutableIdentifierCollection(lcw.getIdentifiers(), timestamp);
        mTrafficChannelManager.enrichMutableIdentifiers(mic, timestamp);
        getIdentifierCollection().update(mic.getIdentifiers());
        publishCallAttribution(mTrafficChannelManager.processP1TrafficCurrentUser(getCurrentFrequency(), getCurrentChannel(), decodeEventType,
                serviceOptions, mic, timestamp, null));

        if(serviceOptions.isEncrypted())
        {
            broadcast(new DecoderStateEvent(this, Event.CONTINUATION, State.ENCRYPTED));
        }
        else
        {
            broadcast(new DecoderStateEvent(this, Event.CONTINUATION, State.CALL));
        }
    }

    /**
     * Broadcasts an event from the AMBTC message
     * @param ambtcMessage with identifiers
     * @param decodeEventType for the event
     * @param details to add to the event
     */
    private void broadcastEvent(AMBTCMessage ambtcMessage, DecodeEventType decodeEventType, String details)
    {
        broadcastEvent(ambtcMessage.getIdentifiers(), ambtcMessage.getTimestamp(), decodeEventType, details);
    }

    /**
     * Broadcasts an event from the TSBK message
     * @param tsbkMessage with identifiers
     * @param decodeEventType for the event
     * @param details to add to the event
     */
    private void broadcastEvent(TSBKMessage tsbkMessage, DecodeEventType decodeEventType, String details)
    {
        broadcastEvent(tsbkMessage.getIdentifiers(), tsbkMessage.getTimestamp(), decodeEventType, details);
    }

    /**
     * Broadcasts the arguments as a new decode event
     * @param identifiers involved in the event
     * @param timestamp of the message/event
     * @param decodeEventType of the event
     * @param details for the event
     */
    private void broadcastEvent(List<Identifier> identifiers, long timestamp, DecodeEventType decodeEventType, String details)
    {
        MutableIdentifierCollection mic = getMutableIdentifierCollection(identifiers, timestamp);

        mTrafficChannelManager.enrichMutableIdentifiers(mic, timestamp);

        broadcast(P25DecodeEvent.builder(decodeEventType, timestamp)
                .channel(getCurrentChannel())
                .details(details)
                .identifiers(mic)
                .build());
    }

    private void broadcastDenial(TSBKMessage message, int reasonCode, boolean vendorSpecificReason, String details)
    {
        MutableIdentifierCollection identifiers = getMutableIdentifierCollection(message.getIdentifiers(),
            message.getTimestamp());
        mTrafficChannelManager.enrichMutableIdentifiers(identifiers, message.getTimestamp());
        P25DenialEvent event = new P25DenialEvent(message.getTimestamp(), reasonCode, vendorSpecificReason);
        event.setChannelDescriptor(getCurrentChannel());
        event.setDetails(details);
        event.setIdentifierCollection(identifiers);
        broadcast(event);
    }

    private void broadcastBusyEvent(TSBKMessage message, String details)
    {
        MutableIdentifierCollection identifiers = getMutableIdentifierCollection(message.getIdentifiers(),
            message.getTimestamp());
        mTrafficChannelManager.enrichMutableIdentifiers(identifiers, message.getTimestamp());
        P25SignalingEvent event = new P25SignalingEvent(DecodeEventType.RESPONSE, message.getTimestamp(),
            P25SignalingSemantics.Action.BUSY);
        event.setChannelDescriptor(getCurrentChannel());
        event.setDetails(details);
        event.setIdentifierCollection(identifiers);
        broadcast(event);
    }

    private void broadcastAffiliation(List<Identifier> identifiers, long timestamp, DecodeEventType eventType,
                                      String details, P25AffiliationEvent.Outcome outcome, Identifier<?> radio,
                                      Integer explicitWorkingId, Identifier<?> talkgroup)
    {
        mTrafficChannelManager.processP25GroupPresence(outcome, talkgroup, timestamp);
        P25RadioPresence presence = P25RadioPresence.from(radio, explicitWorkingId);
        P25IdentityResolver.AssignmentObservation assignmentObservation =
            mTrafficChannelManager.processP25RadioPresence(outcome, eventType, presence, timestamp);
        MutableIdentifierCollection mic = getMutableIdentifierCollection(identifiers, timestamp);
        mTrafficChannelManager.enrichMutableIdentifiers(mic, timestamp);
        P25AffiliationEvent event = new P25AffiliationEvent(eventType, timestamp, outcome, presence,
            assignmentObservation, radio, talkgroup);
        event.setChannelDescriptor(getCurrentChannel());
        event.setDetails(details);
        event.setIdentifierCollection(mic);
        broadcast(event);
    }

    private static Integer explicitWorkingId(Identifier<?> radio)
    {
        if(radio instanceof FullyQualifiedRadioIdentifier fullyQualified)
        {
            return fullyQualified.getWorkingAddress();
        }

        return radio != null && radio.getValue() instanceof Number number ? number.intValue() : null;
    }

    /**
     * Creates a copy of the current identifier collection, removes any USER identifiers and adds the argument identifiers
     * passing each identifier through the patch group manager to replace with a patch group if it exists
     * @param identifiers to add to the collection copy
     * @param timestamp to check for freshness of patch group info.
     * @return collection
     */
    private MutableIdentifierCollection getMutableIdentifierCollection(List<Identifier> identifiers, long timestamp)
    {
        MutableIdentifierCollection requestCollection = new MutableIdentifierCollection(getIdentifierCollection().getIdentifiers());
        requestCollection.remove(IdentifierClass.USER);

        for(Identifier identifier: identifiers)
        {
            requestCollection.update(mPatchGroupManager.update(identifier, timestamp));
        }

        return requestCollection;
    }

    /**
     * Alternate Multi-Block Trunking Control (AMBTC)
     *
     * @param message
     */
    private void processAMBTC(P25P1Message message)
    {
        if(message.isValid() && message instanceof AMBTCMessage ambtc)
        {
            switch(ambtc.getHeader().getOpcode())
            {
                case ISP_AUTHENTICATION_RESPONSE:
                    if(ambtc instanceof AMBTCAuthenticationResponse ar)
                    {
                        broadcastEvent(ambtc, DecodeEventType.RESPONSE, "AUTHENTICATION:" +
                                ar.getAuthenticationValue());
                    }
                    break;
                case ISP_CALL_ALERT_REQUEST:
                    broadcastEvent(ambtc.getIdentifiers(), ambtc.getTimestamp(), DecodeEventType.PAGE,
                            CALL_ALERT_LABEL);
                    break;
                case ISP_GROUP_AFFILIATION_REQUEST:
                    if(ambtc instanceof AMBTCGroupAffiliationRequest request)
                    {
                        broadcastAffiliation(ambtc.getIdentifiers(), ambtc.getTimestamp(), DecodeEventType.REQUEST,
                            GROUP_AFFILIATION_LABEL, P25AffiliationEvent.Outcome.REQUESTED,
                            request.getSourceAddress(), explicitWorkingId(request.getSourceAddress()),
                            request.getGroupId());
                    }
                    break;
                case ISP_INDIVIDUAL_DATA_SERVICE_REQUEST:
                    if(ambtc instanceof AMBTCIndividualDataServiceRequest idsr)
                    {
                        broadcastEvent(ambtc.getIdentifiers(), ambtc.getTimestamp(), DecodeEventType.REQUEST,
                                "INDIVIDUAL DATA SERVICE " + idsr.getDataServiceOptions());
                    }
                    break;
                case ISP_LOCATION_REGISTRATION_REQUEST:
                    if(ambtc instanceof AMBTCLocationRegistrationRequest lrr)
                    {
                        broadcastEvent(ambtc.getIdentifiers(), ambtc.getTimestamp(), DecodeEventType.REQUEST,
                                "LOCATION REGISTRATION - UNIQUE ID:" + lrr.getSourceId());
                    }
                    break;
                case ISP_MESSAGE_UPDATE_REQUEST:
                    if(ambtc instanceof AMBTCMessageUpdateRequest mur)
                    {
                        broadcastEvent(ambtc.getIdentifiers(), ambtc.getTimestamp(), DecodeEventType.SDM,
                                MESSAGE_LABEL + mur.getShortDataMessage());
                    }
                    break;
                case ISP_ROAMING_ADDRESS_REQUEST:
                    broadcastEvent(ambtc.getIdentifiers(), ambtc.getTimestamp(), DecodeEventType.REQUEST,
                            ROAMING_ADDRESS_LABEL);
                    break;
                case ISP_STATUS_QUERY_REQUEST, ISP_STATUS_QUERY_RESPONSE, ISP_STATUS_UPDATE_REQUEST:
                    processAMBTCStatus(ambtc);
                    break;
                case ISP_UNIT_ACKNOWLEDGE_RESPONSE:
                    if(ambtc instanceof AMBTCUnitAcknowledgeResponse uar)
                    {
                        broadcastEvent(ambtc.getIdentifiers(), ambtc.getTimestamp(), DecodeEventType.RESPONSE,
                                "ACKNOWLEDGE:" + uar.getAcknowledgedService());
                    }
                    break;
                case ISP_UNIT_TO_UNIT_VOICE_SERVICE_REQUEST:
                    if(ambtc instanceof AMBTCUnitToUnitVoiceServiceRequest uuvsr)
                    {
                        broadcastEvent(ambtc.getIdentifiers(), ambtc.getTimestamp(), DecodeEventType.REQUEST,
                                "UNIT-2-UNIT VOICE SERVICE " + uuvsr.getVoiceServiceOptions());
                    }
                    break;
                case ISP_UNIT_TO_UNIT_ANSWER_RESPONSE:
                    if(ambtc instanceof AMBTCUnitToUnitAnswerResponse uuar)
                    {
                        broadcastEvent(ambtc.getIdentifiers(), ambtc.getTimestamp(), DecodeEventType.REQUEST,
                                "UNIT-2-UNIT ANSWER RESPONSE " + uuar.getAnswerResponse());
                    }
                    break;

                //Network configuration messages
                case OSP_ADJACENT_STATUS_BROADCAST:
                case OSP_ADJACENT_STATUS_BROADCAST_UNCOORDINATED_BAND_PLAN:
                    observeNetworkConfiguration(mNetworkConfigurationMonitor.process(ambtc), ambtc.getTimestamp());
                    break;
                case OSP_NETWORK_STATUS_BROADCAST:
                    if((getCurrentChannel() == null || isResolvedChannel(getCurrentChannel())) &&
                            mChannel.isStandardChannel() && ambtc instanceof AMBTCNetworkStatusBroadcast nsb &&
                            isResolvedChannel(nsb.getChannel()))
                    {
                        setCurrentChannel(nsb.getChannel());
                        DecoderLogicalChannelNameIdentifier channelID =
                                DecoderLogicalChannelNameIdentifier.create(nsb.getChannel().toString(), Protocol.APCO25);
                        getIdentifierCollection().update(channelID);
                        setCurrentFrequency(nsb.getChannel().getDownlinkFrequency());
                        FrequencyConfigurationIdentifier frequencyID = FrequencyConfigurationIdentifier
                                .create(nsb.getChannel().getDownlinkFrequency());
                        getIdentifierCollection().update(frequencyID);

                    }
                    observeNetworkConfiguration(mNetworkConfigurationMonitor.process(ambtc), ambtc.getTimestamp());
                    break;
                case OSP_RFSS_STATUS_BROADCAST:
                    if((getCurrentChannel() == null || isResolvedChannel(getCurrentChannel())) &&
                            mChannel.isStandardChannel() && ambtc instanceof AMBTCRFSSStatusBroadcast rsb &&
                            isResolvedChannel(rsb.getChannel()))
                    {
                        setCurrentChannel(rsb.getChannel());
                        DecoderLogicalChannelNameIdentifier channelID =
                                DecoderLogicalChannelNameIdentifier.create(rsb.getChannel().toString(), Protocol.APCO25);
                        getIdentifierCollection().update(channelID);
                        setCurrentFrequency(rsb.getChannel().getDownlinkFrequency());
                        FrequencyConfigurationIdentifier frequencyID = FrequencyConfigurationIdentifier
                                .create(rsb.getChannel().getDownlinkFrequency());
                        getIdentifierCollection().update(frequencyID);

                    }
                    observeNetworkConfiguration(mNetworkConfigurationMonitor.process(ambtc), ambtc.getTimestamp());
                    break;

                //Channel grants
                case OSP_GROUP_DATA_CHANNEL_GRANT, OSP_GROUP_VOICE_CHANNEL_GRANT,
                    OSP_INDIVIDUAL_DATA_CHANNEL_GRANT, OSP_TELEPHONE_INTERCONNECT_VOICE_CHANNEL_GRANT,
                    OSP_UNIT_TO_UNIT_VOICE_CHANNEL_GRANT, MOTOROLA_OSP_GROUP_REGROUP_CHANNEL_GRANT:
                    processAMBTCChannelGrant(ambtc);
                    break;

                //Channel grant updates
                case OSP_TELEPHONE_INTERCONNECT_VOICE_CHANNEL_GRANT_UPDATE, OSP_UNIT_TO_UNIT_VOICE_CHANNEL_GRANT_UPDATE:
                    processAMBTCChannelGrantUpdate(ambtc);
                    break;

                case OSP_UNIT_TO_UNIT_ANSWER_REQUEST:
                    broadcastEvent(ambtc.getIdentifiers(), ambtc.getTimestamp(), DecodeEventType.PAGE,
                            "ANSWER REQUEST");
                    break;
                case OSP_CALL_ALERT:
                    broadcastEvent(ambtc.getIdentifiers(), ambtc.getTimestamp(), DecodeEventType.PAGE,
                            CALL_ALERT_LABEL);
                    break;
                case OSP_GROUP_AFFILIATION_QUERY:
                    broadcastEvent(ambtc.getIdentifiers(), ambtc.getTimestamp(), DecodeEventType.QUERY,
                            GROUP_AFFILIATION_LABEL);
                    break;
                case OSP_GROUP_AFFILIATION_RESPONSE:
                    if(ambtc instanceof AMBTCGroupAffiliationResponse gar)
                    {
                        Response response = gar.getAffiliationResponse();
                        StringBuilder details = new StringBuilder(response + " AFFILIATION");

                        if(gar.getGroupAddress() != null)
                        {
                            details.append(" GROUP:").append(gar.getGroupAddress());
                        }

                        if(gar.getAnnouncementGroup() != null)
                        {
                            details.append(ANNOUNCEMENT_GROUP_LABEL).append(gar.getAnnouncementGroup());
                        }

                        if(gar.getGroupAddress() == null && gar.getAnnouncementGroup() == null)
                        {
                            details.append(" - NO GROUP ASSIGNED");
                        }

                        broadcastAffiliation(ambtc.getIdentifiers(), ambtc.getTimestamp(), DecodeEventType.RESPONSE,
                            details.toString(), P25AffiliationEvent.Outcome.from(response),
                            gar.getTargetAddress(), explicitWorkingId(gar.getTargetAddress()), gar.getGroupAddress());
                    }
                    break;
                case OSP_MESSAGE_UPDATE:
                    if(ambtc instanceof AMBTCMessageUpdate mu)
                    {
                        broadcastEvent(ambtc.getIdentifiers(), ambtc.getTimestamp(), DecodeEventType.SDM, MESSAGE_LABEL +
                                mu.getShortDataMessage());
                    }
                    break;
                case OSP_ROAMING_ADDRESS_UPDATE:
                    broadcastEvent(ambtc.getIdentifiers(), ambtc.getTimestamp(), DecodeEventType.RESPONSE,
                            "ROAMING ADDRESS UPDATE");
                    break;
                case OSP_ROAMING_ADDRESS_COMMAND:
                    broadcastEvent(ambtc.getIdentifiers(), ambtc.getTimestamp(), DecodeEventType.COMMAND,
                            ROAMING_ADDRESS_LABEL);
                    break;
                case OSP_STATUS_QUERY, OSP_STATUS_UPDATE:
                    processAMBTCStatus(ambtc);
                    break;
                case OSP_UNIT_REGISTRATION_RESPONSE:
                    if(ambtc instanceof AMBTCUnitRegistrationResponse urr)
                    {
                        broadcastAffiliation(ambtc.getIdentifiers(), ambtc.getTimestamp(), DecodeEventType.REGISTER,
                            urr.getResponse() + " UNIT REGISTRATION",
                            P25AffiliationEvent.Outcome.from(urr.getResponse()), urr.getRegistrationAddress(),
                            explicitWorkingId(urr.getRegistrationAddress()), null);
                    }
                    break;
                case OSP_IDENTIFIER_UPDATE_TDMA:
                    //Keep foreign-system bands isolated from the home system frequency-band map.
                    observeNetworkConfiguration(mNetworkConfigurationMonitor.process(ambtc), ambtc.getTimestamp());
                    break;
                default:
                    break;
            }
        }

        broadcastControlState(message);
    }

    /**
     * Process AMBTC status message
     */
    private void processAMBTCStatus(AMBTCMessage ambtc)
    {
        switch(ambtc.getHeader().getOpcode())
        {
            case ISP_STATUS_QUERY_REQUEST, OSP_STATUS_QUERY:
                broadcastEvent(ambtc.getIdentifiers(), ambtc.getTimestamp(), DecodeEventType.REQUEST,
                        STATUS_QUERY_LABEL);
                break;
            case ISP_STATUS_QUERY_RESPONSE:
                broadcastEvent(ambtc.getIdentifiers(), ambtc.getTimestamp(), DecodeEventType.RESPONSE,
                        STATUS_QUERY_LABEL);
                break;
            case ISP_STATUS_UPDATE_REQUEST:
                broadcastEvent(ambtc.getIdentifiers(), ambtc.getTimestamp(), DecodeEventType.REQUEST,
                        "STATUS UPDATE");
                break;
            case OSP_STATUS_UPDATE:
                if(ambtc instanceof AMBTCStatusUpdate su)
                {
                    broadcastEvent(ambtc, DecodeEventType.STATUS, UNIT_LABEL + su.getUnitStatus() + USER_LABEL +
                            su.getUserStatus());
                }
                break;
            default:
                break;
        }
    }

    /**
     * AMBTC Channel Grant Updates
     */
    private void processAMBTCChannelGrantUpdate(AMBTCMessage ambtc)
    {
        switch(ambtc.getHeader().getOpcode())
        {
            case OSP_UNIT_TO_UNIT_VOICE_CHANNEL_GRANT_UPDATE:
                if(ambtc instanceof AMBTCUnitToUnitVoiceServiceChannelGrantUpdate upd)
                {
                    processControlAnnouncedTrafficUpdate(upd.getChannel(), upd.getServiceOptions(), upd.getIdentifiers(),
                            ambtc.getHeader().getOpcode(), ambtc.getTimestamp());
                }
                break;
            case OSP_TELEPHONE_INTERCONNECT_VOICE_CHANNEL_GRANT_UPDATE:
                if(ambtc instanceof AMBTCTelephoneInterconnectChannelGrantUpdate upd)
                {
                    processControlAnnouncedTrafficUpdate(upd.getChannel(), upd.getServiceOptions(), upd.getIdentifiers(),
                            ambtc.getHeader().getOpcode(), ambtc.getTimestamp());
                }
                break;
            default:
                break;
        }
    }

    /**
     * AMBTC Channel Grants
     */
    private void processAMBTCChannelGrant(AMBTCMessage ambtc)
    {
        switch(ambtc.getHeader().getOpcode())
        {
            case OSP_GROUP_DATA_CHANNEL_GRANT:
                if(ambtc instanceof AMBTCGroupDataChannelGrant gdcg)
                {
                    processControlTrafficGrant(gdcg.getChannel(), gdcg.getServiceOptions(), gdcg.getIdentifiers(),
                            ambtc.getHeader().getOpcode(), ambtc.getTimestamp());
                }
                break;
            case OSP_GROUP_VOICE_CHANNEL_GRANT:
                if(ambtc instanceof AMBTCGroupVoiceChannelGrant gvcg)
                {
                    processControlTrafficGrant(gvcg.getChannel(), gvcg.getServiceOptions(), gvcg.getIdentifiers(),
                            ambtc.getHeader().getOpcode(), ambtc.getTimestamp());
                }
                break;
            case OSP_INDIVIDUAL_DATA_CHANNEL_GRANT:
                if(ambtc instanceof AMBTCIndividualDataChannelGrant idcg)
                {
                    processControlTrafficGrant(idcg.getChannel(), idcg.getServiceOptions(), idcg.getIdentifiers(),
                            ambtc.getHeader().getOpcode(), ambtc.getTimestamp());
                }
                break;
            case OSP_TELEPHONE_INTERCONNECT_VOICE_CHANNEL_GRANT:
                if(ambtc instanceof AMBTCTelephoneInterconnectChannelGrant ticg)
                {
                    processControlTrafficGrant(ticg.getChannel(), ticg.getServiceOptions(), ticg.getIdentifiers(),
                            ambtc.getHeader().getOpcode(), ambtc.getTimestamp());
                }
                break;
            case OSP_UNIT_TO_UNIT_VOICE_CHANNEL_GRANT:
                if(ambtc instanceof AMBTCUnitToUnitVoiceServiceChannelGrant uuvscg)
                {
                    processControlTrafficGrant(uuvscg.getChannel(), uuvscg.getServiceOptions(), uuvscg.getIdentifiers(),
                            ambtc.getHeader().getOpcode(), ambtc.getTimestamp());
                }
                break;
            case MOTOROLA_OSP_GROUP_REGROUP_CHANNEL_GRANT:
                if(ambtc instanceof AMBTCMotorolaGroupRegroupChannelGrant mgrcg)
                {
                    processControlTrafficGrant(mgrcg.getChannel(), mgrcg.getServiceOptions(), mgrcg.getIdentifiers(),
                            ambtc.getHeader().getOpcode(), ambtc.getTimestamp());
                }
                break;
            default:
                break;
        }
    }

    /**
     * Processes a Header Data Unit message
     */
    private void processHDU(IMessage message)
    {
        if(message.isValid() && message instanceof HDUMessage hdu)
        {
            resetHarrisTalkerAliasSource();
            clearAlgorithmAuthority();
            HeaderData headerData = hdu.getHeaderData();

            if(headerData.isValid())
            {
                mCallEncryptedByAlgorithm = headerData.isEncryptedAudio();
                Identifier talkgroup = headerData.getTalkgroup();

                //Run the talkgroup through the patch group manager so we don't get a plain talkgroup in addition to the patch
                //Talkgroup value of zero indicates a unit-to-unit call, so don't attempt to update it as a patch group
                if(headerData.getTalkgroup().getValue() > 0)
                {
                    talkgroup = mPatchGroupManager.update(talkgroup, message.getTimestamp());
                }

                //A new header carries no source address. Keep accepted grant attribution in its call tracker,
                //while clearing decoder working state so a zero-source LDU cannot inherit the previous caller.
                getIdentifierCollection().remove(Role.FROM);
                var attribution = mTrafficChannelManager.processP1TrafficCallStart(getCurrentFrequency(), talkgroup, null,
                    headerData.getEncryptionKey(), mCurrentServiceOptions, getCurrentChannel(), message.getTimestamp());
                publishCallAttribution(attribution != null ?
                    attribution.withPhysicalBoundary(message.getTimestamp()) : null);

                if(headerData.isEncryptedAudio())
                {
                    broadcast(new DecoderStateEvent(this, Event.START, State.ENCRYPTED));
                }
                else
                {
                    broadcast(new DecoderStateEvent(this, Event.START, State.CALL));
                }
            }
        }
    }


    /**
     * Processes an LDU voice message and forwards Link Control and/or Encryption Sync Parameters for
     * additional processing.
     *
     * @param message that is an instance of an LDU1 or LDU2 message
     */
    private void processLDU(P25P1Message message)
    {
        if(message instanceof LDU1Message ldu1)
        {
            LinkControlWord lcw = ldu1.getLinkControlWord();

            if(lcw != null && lcw.isValid())
            {
                processLC(lcw, message.getTimestamp(), false);
                publishCallAttribution(mTrafficChannelManager.processP1TrafficVoice(getCurrentFrequency(),
                    message.getTimestamp()));
            }
        }
        else if(message instanceof LDU2Message ldu2)
        {
            EncryptionSyncParameters esp = ldu2.getEncryptionSyncParameters();

            if(esp != null && esp.isValid())
            {
                mCallEncryptedByAlgorithm = esp.isEncryptedAudio();
                getIdentifierCollection().update(esp.getIdentifiers());

                if(esp.isEncryptedAudio())
                {
                    publishCallAttribution(mTrafficChannelManager.processP1TrafficCurrentUser(getCurrentFrequency(), esp.getEncryptionKey(),
                            message.getTimestamp()));
                    broadcast(new DecoderStateEvent(this, Event.CONTINUATION, State.ENCRYPTED));
                }
                else
                {
                    getIdentifierCollection().remove(Form.ENCRYPTION_KEY);
                    publishCallAttribution(mTrafficChannelManager.processP1TrafficCurrentUser(getCurrentFrequency(), null,
                            message.getTimestamp()));
                    broadcast(new DecoderStateEvent(this, Event.CONTINUATION, State.CALL));
                }
            }
        }
    }

    /** Publishes the exact selection returned under the manager's existing call-update lock. */
    private void publishCallAttribution(io.github.dsheirer.audio.call.AudioActivityCallEvent event)
    {
        if(event != null && hasInterModuleEventBus()) getInterModuleEventBus().post(event);
    }

    /** Process Terminator Data Unit (TDU). */
    private void processTDU(P25P1Message message)
    {
        clearAlgorithmAuthority();
        resetHarrisTalkerAliasSource();
        mTrafficChannelManager.processP1TrafficCallEnd(getCurrentFrequency(), message.getTimestamp());
        broadcast(new DecoderStateEvent(this, Event.DECODE, State.ACTIVE));
        getIdentifierCollection().remove(IdentifierClass.USER);
    }

    /**
     * Process Terminator Data Unit with Link Control (TDULC) message and forwards valid Link Control Word message for
     * additional processing.
     *
     * @param message that is an instance of a TDULC
     */
    private void processTDULC(P25P1Message message)
    {
        if(message instanceof TDULCMessage tdulc)
        {
            LinkControlWord lcw = tdulc.getLinkControlWord();
            if(lcw != null && lcw.getOpcode() == LinkControlOpcode.MOTOROLA_BASE_STATION_ID)
            {
                if(lcw instanceof LCMotorolaBaseStationId bsi &&
                    message.isValid() && bsi.isValid() && !bsi.isEncrypted())
                {
                    //The bounded site-metadata observer handles learning; this is not a call end.
                    processVoiceBaseStationId(bsi, message.getTimestamp());
                }
                return;
            }
            resetHarrisTalkerAliasSource();

            if(message.isValid() && lcw != null && lcw.isValid())
            {
                clearAlgorithmAuthority();
                recoverTerminatorIdentifiers(lcw, message.getTimestamp());
                mTrafficChannelManager.processP1TrafficCallEnd(getCurrentFrequency(), message.getTimestamp());
                broadcast(new DecoderStateEvent(this, Event.DECODE, State.ACTIVE));
                processLC(lcw, message.getTimestamp(), true);
                getIdentifierCollection().remove(IdentifierClass.USER);
            }
        }
    }

    /**
     * A valid TDULC channel-user word can recover source or target metadata that was missed at call start.  Only
     * identifiers compatible with the existing tracked call are applied, and they are applied before the call-end
     * event freezes audio metadata.
     *
     * Historical protocol references: ANSI/TIA-102.BAAA-A-2003 section 8.2.3 and figure 8-6; and
     * ANSI/TIA-102.AABF-A-2004 sections 7.3.1 and 7.3.3.
     */
    private void recoverTerminatorIdentifiers(LinkControlWord lcw, long timestamp)
    {
        switch(lcw.getOpcode())
        {
            case GROUP_VOICE_CHANNEL_USER, HARRIS_GROUP_VOICE_CHANNEL_USER, MOTOROLA_GROUP_REGROUP_VOICE_CHANNEL_USER,
                    TELEPHONE_INTERCONNECT_VOICE_CHANNEL_USER, UNIT_TO_UNIT_VOICE_CHANNEL_USER,
                    UNIT_TO_UNIT_VOICE_CHANNEL_USER_EXTENDED:
                List<Identifier> resolved = mPatchGroupManager.update(lcw.getIdentifiers(), timestamp);
                List<Identifier> recovered = mTrafficChannelManager.recoverP25TrafficEndFrameIdentifiers(
                    getCurrentFrequency(), TimeslotMessage.TIMESLOT_1, Protocol.APCO25,
                    resolved, timestamp);
                getIdentifierCollection().update(recovered);
                break;
            default:
                break;
        }
    }

    /**
     * Packet Data Unit
     *
     * @param message
     */
    private void processPDU(P25P1Message message)
    {
        if(message instanceof MotorolaConventionalLocation gps)
        {
            if(message.isValid() && mDecoderType == DecoderType.P25_CONVENTIONAL && gps.getSource().isValid())
            {
                var report = gps.getReport();
                if(gps.getLocation() != null)
                    mTrafficChannelManager.processP1TrafficCurrentUser(getCurrentFrequency(), gps.getLocation(),
                        message.getTimestamp(), gps.getSource(), message.getTimestamp());
                var identifiers = getMutableIdentifierCollection(gps.getIdentifiers(), message.getTimestamp());
                var builder = PlottableDecodeEvent.plottableBuilder(DecodeEventType.GPS, message.getTimestamp())
                    .protocol(Protocol.APCO25).location(gps.getGeoPosition()).channel(getCurrentChannel())
                    .identifiers(identifiers).details(report.eventDescription());
                if(report.headingDegrees() != null) builder.heading(report.headingDegrees());
                broadcast(builder.build());
            }
            return;
        }

        getIdentifierCollection().remove(IdentifierClass.USER);

        if(message.isValid() && message instanceof PDUMessage pdu)
        {
            broadcastEvent(pdu.getIdentifiers(), message.getTimestamp(), DecodeEventType.DATA_PACKET, pdu.toString());
        }
        else if(message.isValid() && message instanceof ResponseMessage response)
        {
            broadcastEvent(message.getIdentifiers(), message.getTimestamp(), DecodeEventType.RESPONSE, response.getResponseText());
        }
        else if(message.isValid() && message instanceof PDUSequenceMessage pdu && pdu.getPDUSequence().isComplete())
        {
            broadcastEvent(pdu.getIdentifiers(), message.getTimestamp(), DecodeEventType.DATA_PACKET, pdu.toString());
        }

        broadcast(new DecoderStateEvent(this, Event.DECODE, State.DATA));
    }

    /**
     * Unconfirmed Multi-Block Trunking Control (UMBTC)
     *
     * @param message
     */
    private void processUMBTC(P25P1Message message)
    {
        if(message.isValid() && message instanceof UMBTCTelephoneInterconnectRequestExplicitDialing tired)
        {
            broadcastEvent(message.getIdentifiers(), message.getTimestamp(), DecodeEventType.REQUEST,
                    "TELEPHONE INTERCONNECT:" + tired.getTelephoneNumber());
        }

        broadcastControlState(message);
    }

    /**
     * IP Packet Data
     *
     * @param message
     */
    private void processPacketData(P25P1Message message)
    {
        getIdentifierCollection().remove(IdentifierClass.USER);

        broadcast(new DecoderStateEvent(this, Event.DECODE, State.DATA));

        if(message instanceof SNDCPPacketMessage sndcp)
        {
            processSNDCP(sndcp);
        }
        else if(message instanceof PacketMessage packetMessage)
        {
            IPacket packet = packetMessage.getPacket();

            if(packet instanceof IPV4Packet ipv4)
            {
                IPacket ipPayload = ipv4.getPayload();

                if(ipPayload instanceof UDPPacket udpPacket)
                {
                    IPacket udpPayload = udpPacket.getPayload();

                    if(udpPayload == null)
                    {
                        LOGGER.info("P25 Phase 1 UDP packet freq:{} channel:{} payload:null ipv4:{}",
                            getCurrentFrequency(), getCurrentChannel(), ipv4);
                    }
                    else switch(udpPayload)
                    {
                        case ARSPacket arsPacket:
                        {
                            MutableIdentifierCollection mic = getMutableIdentifierCollection(message.getIdentifiers(), message.getTimestamp());

                            DecodeEvent packetEvent = P25DecodeEvent.builder(DecodeEventType.AUTOMATIC_REGISTRATION_SERVICE,
                                            message.getTimestamp())
                                    .channel(getCurrentChannel())
                                    .identifiers(mic)
                                    .details(arsPacket + " " + ipv4)
                                    .build();

                            broadcast(packetEvent);
                            break;
                        }
                        case MCGPPacket mcgp:
                        {
                            MutableIdentifierCollection mic = getMutableIdentifierCollection(message.getIdentifiers(), message.getTimestamp());

                            DecodeEvent cellocatorEvent = P25DecodeEvent.builder(DecodeEventType.CELLOCATOR,
                                            message.getTimestamp())
                                    .channel(getCurrentChannel())
                                    .identifiers(mic)
                                    .details(mcgp + " " + ipv4)
                                    .build();

                            broadcast(cellocatorEvent);
                            break;
                        }
                        case TMSPacket tmsPacket:
                        {
                            MutableIdentifierCollection mic = getMutableIdentifierCollection(message.getIdentifiers(),
                                message.getTimestamp());
                            broadcast(P25DecodeEvent.builder(tmsPacket.getEventType(), message.getTimestamp())
                                .channel(getCurrentChannel()).identifiers(mic)
                                .details(tmsPacket + " " + ipv4.getHeader()).build());
                            break;
                        }
                        case Tier2LocationPacket tier2:
                        {
                            if(tier2.getHeader().isValid() && tier2.getLocation() != null)
                            {
                                var identifiers = getMutableIdentifierCollection(message.getIdentifiers(), message.getTimestamp());
                                broadcast(PlottableDecodeEvent.plottableBuilder(DecodeEventType.GPS, message.getTimestamp())
                                    .channel(getCurrentChannel()).identifiers(identifiers).protocol(Protocol.APCO25)
                                    .location(tier2.getLocation()).details(tier2.toString()).build());
                            }
                            break;
                        }
                        case LRRPPacket lrrpPacket:
                        {
                            MutableIdentifierCollection mic = getMutableIdentifierCollection(message.getIdentifiers(), message.getTimestamp());

                            DecodeEvent lrrpEvent = P25DecodeEvent.builder(DecodeEventType.LRRP, message.getTimestamp())
                                    .channel(getCurrentChannel())
                                    .details(lrrpPacket + " " + ipv4)
                                    .identifiers(mic)
                                    .protocol(Protocol.LRRP)
                                    .build();

                            broadcast(lrrpEvent);

                            GeoPosition geoPosition = PacketUtil.extractGeoPosition(lrrpPacket);

                            if(geoPosition != null)
                            {
                                PlottableDecodeEvent plottableDecodeEvent = PlottableDecodeEvent
                                        .plottableBuilder(DecodeEventType.GPS, message.getTimestamp())
                                        .channel(getCurrentChannel())
                                        .identifiers(mic)
                                        .protocol(Protocol.LRRP)
                                        .location(geoPosition)
                                        .build();

                                broadcast(plottableDecodeEvent);
                            }
                            break;
                        }
                        default:
                        {
                            MutableIdentifierCollection mic = getMutableIdentifierCollection(message.getIdentifiers(), message.getTimestamp());

                            DecodeEvent packetEvent = P25DecodeEvent.builder(DecodeEventType.UDP_PACKET, message.getTimestamp())
                                    .channel(getCurrentChannel())
                                    .identifiers(mic)
                                    .details(ipv4.toString())
                                    .build();

                            broadcast(packetEvent);
                            break;
                        }
                    }
                }
                else if(ipPayload instanceof ICMPPacket)
                {
                    MutableIdentifierCollection mic = getMutableIdentifierCollection(message.getIdentifiers(), message.getTimestamp());

                    DecodeEvent packetEvent = P25DecodeEvent.builder(DecodeEventType.ICMP_PACKET, message.getTimestamp())
                            .channel(getCurrentChannel())
                            .identifiers(mic)
                            .details(ipv4.toString())
                            .build();

                    broadcast(packetEvent);
                }
                else
                {
                    MutableIdentifierCollection mic = getMutableIdentifierCollection(message.getIdentifiers(), message.getTimestamp());

                    DecodeEvent packetEvent = P25DecodeEvent.builder(DecodeEventType.IP_PACKET, message.getTimestamp())
                            .channel(getCurrentChannel())
                            .identifiers(mic)
                            .details(ipv4.toString())
                            .build();

                    broadcast(packetEvent);
                }
            }
            else if(packet instanceof UnknownPacket)
            {
                MutableIdentifierCollection mic = getMutableIdentifierCollection(message.getIdentifiers(), message.getTimestamp());

                DecodeEvent packetEvent = P25DecodeEvent.builder(DecodeEventType.UNKNOWN_PACKET, message.getTimestamp())
                        .channel(getCurrentChannel())
                        .identifiers(mic)
                        .details(packet.toString())
                        .build();

                broadcast(packetEvent);
            }
        }
    }

    /**
     * Sub-Network Dependent Convergence Protocol (SNDCP)
     *
     * @param message to process
     */
    private void processSNDCP(P25P1Message message)
    {
        getIdentifierCollection().remove(IdentifierClass.USER);
        broadcast(new DecoderStateEvent(this, Event.DECODE, State.DATA));

        if(message.isValid() && message instanceof SNDCPPacketMessage sndcpPacket)
        {
            switch(sndcpPacket.getSNDCPMessage().getPDUType())
            {
                case OUTBOUND_SNDCP_ACTIVATE_TDS_CONTEXT_ACCEPT:
                    broadcastEvent(sndcpPacket.getIdentifiers(), message.getTimestamp(),
                            DecodeEventType.RESPONSE, "SNDCP ACTIVATE TDS CONTEXT ACCEPT");
                    break;
                case OUTBOUND_SNDCP_DEACTIVATE_TDS_CONTEXT_ACCEPT:
                    broadcastEvent(sndcpPacket.getIdentifiers(), message.getTimestamp(),
                            DecodeEventType.RESPONSE, "SNDCP DEACTIVATE TDS CONTEXT ACCEPT");
                    break;
                case OUTBOUND_SNDCP_DEACTIVATE_TDS_CONTEXT_REQUEST:
                    broadcastEvent(sndcpPacket.getIdentifiers(), message.getTimestamp(),
                            DecodeEventType.REQUEST, "SNDCP DEACTIVATE TDS CONTEXT");
                    break;
                case OUTBOUND_SNDCP_ACTIVATE_TDS_CONTEXT_REJECT:
                    broadcastEvent(sndcpPacket.getIdentifiers(), message.getTimestamp(),
                            DecodeEventType.RESPONSE, "SNDCP ACTIVATE TDS CONTEXT REJECT");
                    break;
                case OUTBOUND_SNDCP_RF_UNCONFIRMED_DATA:
                    broadcastEvent(sndcpPacket.getIdentifiers(), message.getTimestamp(),
                            DecodeEventType.REQUEST, sndcpPacket.toString());
                    break;
                case OUTBOUND_SNDCP_RF_CONFIRMED_DATA:
                    broadcastEvent(sndcpPacket.getIdentifiers(), message.getTimestamp(),
                            DecodeEventType.REQUEST, sndcpPacket.toString());
                    break;
                case OUTBOUND_UNKNOWN:
                    broadcastEvent(sndcpPacket.getIdentifiers(), message.getTimestamp(),
                            DecodeEventType.REQUEST, sndcpPacket.toString());
                    break;
                case INBOUND_SNDCP_ACTIVATE_TDS_CONTEXT_REQUEST:
                    broadcastEvent(sndcpPacket.getIdentifiers(), message.getTimestamp(),
                            DecodeEventType.REQUEST, "SNDCP ACTIVATE TDS CONTEXT");
                    break;
                case INBOUND_SNDCP_DEACTIVATE_TDS_CONTEXT_ACCEPT:
                    broadcastEvent(sndcpPacket.getIdentifiers(), message.getTimestamp(),
                            DecodeEventType.RESPONSE, "SNDCP DEACTIVATE TDS CONTEXT ACCEPT");
                    break;
                case INBOUND_SNDCP_DEACTIVATE_TDS_CONTEXT_REQUEST:
                    broadcastEvent(sndcpPacket.getIdentifiers(), message.getTimestamp(),
                            DecodeEventType.REQUEST, "SNDCP DEACTIVATE TDS CONTEXT");
                    break;
                case INBOUND_SNDCP_RF_CONFIRMED_DATA:
                    broadcastEvent(sndcpPacket.getIdentifiers(), message.getTimestamp(),
                            DecodeEventType.REQUEST, sndcpPacket.toString());
                    break;
                case INBOUND_UNKNOWN:
                    broadcastEvent(sndcpPacket.getIdentifiers(), message.getTimestamp(),
                            DecodeEventType.REQUEST, sndcpPacket.toString());
                    break;
            }
        }
    }

    private void observeManagedPatchGroups(List<Identifier> identifiers, long timestamp)
    {
        for(Identifier identifier: identifiers)
        {
            if(identifier instanceof PatchGroupIdentifier patch)
            {
                observeManagedPatchGroup(patch, timestamp);
            }
        }
    }

    private void observeManagedPatchGroup(PatchGroupIdentifier patch, long timestamp)
    {
        PatchGroupIdentifier current = mPatchGroupManager.getPatchGroup(
            patch.getValue().getPatchGroup().getValue(), timestamp);
        if(current != null)
        {
            mNetworkConfigurationStabilizer.observePatchGroup(current, timestamp);
        }
        else
        {
            mNetworkConfigurationStabilizer.removePatchGroup(patch, timestamp);
        }
    }

    /**
     * Trunking Signalling Block (TSBK) messages
     */
    private void processTSBK(P25P1Message message)
    {
        broadcastControlState(message);

        if(message.isValid() && message instanceof TSBKMessage tsbk)
        {
            //The protected TSBK opcode and arguments are encrypted.  Its CRC still validates, but without decryption
            //those fields cannot be interpreted as grants, network configuration, or other semantic messages.
            if(tsbk.isEncrypted())
            {
                return;
            }

            if(mChannel.isStandardChannel() && tsbk.getDirection() == Direction.OUTBOUND)
            {
                observeNetworkConfiguration(mNetworkConfigurationMonitor.processVendor(tsbk.getVendor()),
                    tsbk.getTimestamp());
            }

            switch(tsbk.getOpcode())
            {
                //Channel Grant messages
                case OSP_GROUP_DATA_CHANNEL_GRANT, OSP_GROUP_VOICE_CHANNEL_GRANT,
                        OSP_UNIT_TO_UNIT_VOICE_CHANNEL_GRANT, OSP_TELEPHONE_INTERCONNECT_VOICE_CHANNEL_GRANT,
                        OSP_SNDCP_DATA_CHANNEL_GRANT, MOTOROLA_OSP_GROUP_REGROUP_CHANNEL_GRANT:
                    processTSBKChannelGrant(tsbk);
                    break;

                //Channel Grant Update messages
                case OSP_GROUP_VOICE_CHANNEL_GRANT_UPDATE, OSP_GROUP_VOICE_CHANNEL_GRANT_UPDATE_EXPLICIT,
                        OSP_TELEPHONE_INTERCONNECT_VOICE_CHANNEL_GRANT_UPDATE,
                        OSP_UNIT_TO_UNIT_VOICE_CHANNEL_GRANT_UPDATE, MOTOROLA_OSP_GROUP_REGROUP_CHANNEL_UPDATE:
                    processTSBKChannelGrantUpdate(tsbk);
                    break;

                    //Network Configuration Messages
                case MOTOROLA_OSP_TRAFFIC_CHANNEL_ID, MOTOROLA_OSP_SYSTEM_LOADING, MOTOROLA_OSP_BASE_STATION_ID,
                        MOTOROLA_OSP_CONTROL_CHANNEL_PLANNED_SHUTDOWN, OSP_IDENTIFIER_UPDATE_TDMA,
                        OSP_IDENTIFIER_UPDATE_VHF_UHF_BANDS, OSP_SECONDARY_CONTROL_CHANNEL_BROADCAST_EXPLICIT,
                        OSP_SNDCP_DATA_CHANNEL_ANNOUNCEMENT_EXPLICIT, OSP_TIME_DATE_ANNOUNCEMENT,
                        OSP_TDMA_SYNC_BROADCAST, OSP_SYSTEM_SERVICE_BROADCAST,
                        OSP_SECONDARY_CONTROL_CHANNEL_BROADCAST, OSP_ADJACENT_STATUS_BROADCAST,
                        OSP_IDENTIFIER_UPDATE, OSP_ADJACENT_STATUS_BROADCAST_UNCOORDINATED_BAND_PLAN,
                        OSP_RESERVED_3F:
                    observeNetworkConfiguration(mNetworkConfigurationMonitor.process(tsbk), tsbk.getTimestamp());

                    //Send the frequency bands to the traffic channel manager to use for traffic channel preload data
                    if(isTrunkedControlChannel() && tsbk instanceof IFrequencyBand frequencyBand)
                    {
                        mTrafficChannelManager.processFrequencyBand(frequencyBand);
                    }
                    break;
                case OSP_NETWORK_STATUS_BROADCAST:
                    if((getCurrentChannel() == null || isResolvedChannel(getCurrentChannel())) &&
                            mChannel.isStandardChannel() && tsbk instanceof NetworkStatusBroadcast nsb &&
                            isResolvedChannel(nsb.getChannel()))
                    {
                        setCurrentChannel(nsb.getChannel());
                        DecoderLogicalChannelNameIdentifier channelID =
                                DecoderLogicalChannelNameIdentifier.create(nsb.getChannel().toString(), Protocol.APCO25);
                        getIdentifierCollection().update(channelID);
                        setCurrentFrequency(nsb.getChannel().getDownlinkFrequency());
                        FrequencyConfigurationIdentifier frequencyID = FrequencyConfigurationIdentifier
                                .create(nsb.getChannel().getDownlinkFrequency());
                        getIdentifierCollection().update(frequencyID);

                    }
                    observeNetworkConfiguration(mNetworkConfigurationMonitor.process(tsbk), tsbk.getTimestamp());
                    break;
                case OSP_RFSS_STATUS_BROADCAST:
                    if((getCurrentChannel() == null || isResolvedChannel(getCurrentChannel())) &&
                            mChannel.isStandardChannel() && tsbk instanceof RFSSStatusBroadcast rfss &&
                            isResolvedChannel(rfss.getChannel()))
                    {
                        setCurrentChannel(rfss.getChannel());
                        DecoderLogicalChannelNameIdentifier channelID =
                                DecoderLogicalChannelNameIdentifier.create(rfss.getChannel().toString(), Protocol.APCO25);
                        getIdentifierCollection().update(channelID);
                        setCurrentFrequency(rfss.getChannel().getDownlinkFrequency());
                        FrequencyConfigurationIdentifier frequencyID = FrequencyConfigurationIdentifier
                                .create(rfss.getChannel().getDownlinkFrequency());
                        getIdentifierCollection().update(frequencyID);
                    }
                    observeNetworkConfiguration(mNetworkConfigurationMonitor.process(tsbk), tsbk.getTimestamp());
                    break;

                case OSP_UNIT_TO_UNIT_ANSWER_REQUEST:
                    broadcastEvent(tsbk.getIdentifiers(), tsbk.getTimestamp(), DecodeEventType.PAGE,
                            "UNIT-TO-UNIT ANSWER REQUEST");
                    break;
                case OSP_TELEPHONE_INTERCONNECT_ANSWER_REQUEST:
                    if(tsbk instanceof TelephoneInterconnectAnswerRequest tiar)
                    {
                        broadcastEvent(tsbk, DecodeEventType.PAGE, "TELEPHONE ANSWER REQUEST: " +
                                tiar.getTelephoneNumber());
                    }
                    break;
                case OSP_SNDCP_DATA_PAGE_REQUEST:
                    broadcastEvent(tsbk.getIdentifiers(), tsbk.getTimestamp(), DecodeEventType.PAGE,
                            "SNDCP DATA PAGE REQUEST");
                    break;
                case OSP_STATUS_UPDATE, OSP_STATUS_QUERY:
                    processTSBKStatus(tsbk);
                    break;
                case OSP_MESSAGE_UPDATE:
                    if(tsbk instanceof MessageUpdate mu)
                    {
                        broadcastEvent(tsbk.getIdentifiers(), tsbk.getTimestamp(), DecodeEventType.SDM, "MSG:" +
                                mu.getShortDataMessage());
                    }
                    break;
                case OSP_RADIO_UNIT_MONITOR_COMMAND:
                    broadcastEvent(tsbk.getIdentifiers(), tsbk.getTimestamp(), DecodeEventType.REMOTE_MONITOR,
                            "RADIO UNIT MONITOR");
                    break;
                case OSP_CALL_ALERT:
                    broadcastEvent(tsbk.getIdentifiers(), tsbk.getTimestamp(), DecodeEventType.PAGE, CALL_ALERT_LABEL);
                    break;
                case OSP_ACKNOWLEDGE_RESPONSE:
                    processTSBKAcknowledgeResponse(tsbk);
                    break;
                case OSP_QUEUED_RESPONSE:
                    processTSBKQueuedResponse(tsbk);
                    break;
                case OSP_EXTENDED_FUNCTION_COMMAND:
                    processTSBKExtendedFunctionCommand(tsbk);
                    break;
                case OSP_DENY_RESPONSE:
                    processTSBKDenyResponse(tsbk);
                    break;
                case OSP_GROUP_AFFILIATION_RESPONSE:
                    processTSBKGroupAffiliationResponse(tsbk);
                    break;
                case OSP_GROUP_AFFILIATION_QUERY:
                    broadcastEvent(tsbk.getIdentifiers(), tsbk.getTimestamp(), DecodeEventType.QUERY,
                            GROUP_AFFILIATION_LABEL);
                    break;
                case OSP_LOCATION_REGISTRATION_RESPONSE:
                    processTSBKLocationRegistrationResponse(tsbk);
                    break;
                case OSP_UNIT_REGISTRATION_RESPONSE:
                    processTSBKUnitRegistrationResponse(tsbk);
                    break;
                case OSP_UNIT_REGISTRATION_COMMAND:
                    broadcastEvent(tsbk.getIdentifiers(), tsbk.getTimestamp(), DecodeEventType.COMMAND,
                            UNIT_REGISTRATION_LABEL);
                    break;
                case OSP_AUTHENTICATION_COMMAND:
                    broadcastEvent(tsbk.getIdentifiers(), tsbk.getTimestamp(), DecodeEventType.AUTHENTICATE,
                            "AUTHENTICATE");
                    break;
                case OSP_UNIT_DEREGISTRATION_ACKNOWLEDGE:
                    if(tsbk instanceof UnitDeRegistrationAcknowledge acknowledge)
                    {
                        broadcastAffiliation(tsbk.getIdentifiers(), tsbk.getTimestamp(), DecodeEventType.DEREGISTER,
                            "ACKNOWLEDGE UNIT DE-REGISTRATION", P25AffiliationEvent.Outcome.CLEARED,
                            acknowledge.getTargetAddress(), null, null);
                    }
                    break;
                case OSP_ROAMING_ADDRESS_COMMAND:
                    if(tsbk instanceof RoamingAddressCommand rac)
                    {
                        broadcastEvent(tsbk.getIdentifiers(), tsbk.getTimestamp(), DecodeEventType.COMMAND,
                                rac.getStackOperation() + " ROAMING ADDRESS");
                    }
                    break;

                //MOTOROLA PATCH GROUP OPCODES
                case MOTOROLA_OSP_GROUP_REGROUP_ADD:
                    mPatchGroupManager.addPatchGroups(tsbk.getIdentifiers(), message.getTimestamp());
                    observeManagedPatchGroups(tsbk.getIdentifiers(),
                        message.getTimestamp());
                    break;
                case MOTOROLA_OSP_GROUP_REGROUP_DELETE:
                    mPatchGroupManager.removePatchGroups(tsbk.getIdentifiers(), tsbk.getTimestamp());
                    observeManagedPatchGroups(tsbk.getIdentifiers(),
                        tsbk.getTimestamp());
                    break;

                //L3HARRIS PATCH GROUP OPCODES
                case HARRIS_OSP_GRG_EXENC_CMD:
                    if(tsbk instanceof L3HarrisGroupRegroupExplicitEncryptionCommand regroup)
                    {
                        if(regroup.getRegroupOptions().isActivate())
                        {
                            mPatchGroupManager.addPatchGroup(regroup.getPatchGroup(), tsbk.getTimestamp());
                            observeManagedPatchGroup(regroup.getPatchGroup(), tsbk.getTimestamp());
                        }
                        else
                        {
                            if(mPatchGroupManager.deactivatePatchGroup(regroup.getPatchGroup(), tsbk.getTimestamp()))
                            {
                                mNetworkConfigurationStabilizer.removePatchGroup(regroup.getPatchGroup(),
                                    tsbk.getTimestamp());
                            }
                        }
                    }
                    break;

                //STANDARD - INBOUND OPCODES
                case ISP_GROUP_VOICE_SERVICE_REQUEST:
                    if(tsbk instanceof GroupVoiceServiceRequest gvsr)
                    {
                        broadcastEvent(tsbk.getIdentifiers(), tsbk.getTimestamp(), DecodeEventType.REQUEST,
                                "GROUP VOICE SERVICE " + gvsr.getServiceOptions());
                    }
                    break;
                case ISP_UNIT_TO_UNIT_VOICE_SERVICE_REQUEST:
                    if(tsbk instanceof UnitToUnitVoiceServiceRequest uuvsr)
                    {
                        broadcastEvent(tsbk.getIdentifiers(), tsbk.getTimestamp(), DecodeEventType.REQUEST,
                                "UNIT-2-UNIT VOICE SERVICE " + uuvsr.getServiceOptions());
                    }
                    break;
                case ISP_UNIT_TO_UNIT_ANSWER_RESPONSE:
                    processTSBKUnitToUnitAnswerResponse(tsbk);
                    break;
                case ISP_TELEPHONE_INTERCONNECT_PSTN_REQUEST:
                    broadcastEvent(tsbk.getIdentifiers(), tsbk.getTimestamp(), DecodeEventType.REQUEST,
                            "TELEPHONE INTERCONNECT");
                    break;
                case ISP_TELEPHONE_INTERCONNECT_ANSWER_RESPONSE:
                    processTSBKTelephoneInterconnectAnswerResponse(tsbk);
                    break;
                case ISP_INDIVIDUAL_DATA_SERVICE_REQUEST:
                    if(tsbk instanceof IndividualDataServiceRequest idsr)
                    {
                        broadcastEvent(tsbk.getIdentifiers(), tsbk.getTimestamp(), DecodeEventType.REQUEST,
                                "INDIVIDUAL DATA SERVICE " + idsr.getServiceOptions());
                    }
                    break;
                case ISP_GROUP_DATA_SERVICE_REQUEST:
                    if(tsbk instanceof GroupDataServiceRequest gdsr)
                    {
                        broadcastEvent(tsbk.getIdentifiers(), tsbk.getTimestamp(), DecodeEventType.REQUEST,
                                "GROUP DATA SERVICE " + gdsr.getServiceOptions());
                    }
                    break;
                case ISP_SNDCP_DATA_CHANNEL_REQUEST:
                    if(tsbk instanceof SNDCPDataChannelRequest sdcr)
                    {
                        broadcastEvent(tsbk.getIdentifiers(), tsbk.getTimestamp(), DecodeEventType.REQUEST,
                                "SNDCP DATA CHANNEL " + sdcr.getDataServiceOptions());
                    }
                    break;
                case ISP_SNDCP_DATA_PAGE_RESPONSE:
                    processTSBKSndcpDataPageResponse(tsbk);
                    break;
                case ISP_SNDCP_RECONNECT_REQUEST:
                    processTSBKSndcpReconnectRequest(tsbk);
                    break;
                case ISP_STATUS_UPDATE_REQUEST, ISP_STATUS_QUERY_RESPONSE, ISP_STATUS_QUERY_REQUEST:
                    processTSBKStatus(tsbk);
                    break;
                case ISP_MESSAGE_UPDATE_REQUEST:
                    if(tsbk instanceof MessageUpdateRequest mur)
                    {
                        broadcastEvent(tsbk.getIdentifiers(), tsbk.getTimestamp(), DecodeEventType.SDM,
                                MESSAGE_LABEL + mur.getShortDataMessage());
                    }
                    break;
                case ISP_RADIO_UNIT_MONITOR_REQUEST:
                    broadcastEvent(tsbk.getIdentifiers(), tsbk.getTimestamp(), DecodeEventType.REMOTE_MONITOR,
                            "RADIO UNIT MONITOR");
                    break;
                case ISP_CALL_ALERT_REQUEST:
                    broadcastEvent(tsbk.getIdentifiers(), tsbk.getTimestamp(), DecodeEventType.PAGE,
                            CALL_ALERT_LABEL);
                    break;
                case ISP_UNIT_ACKNOWLEDGE_RESPONSE:
                    if(tsbk instanceof UnitAcknowledgeResponse uar)
                    {
                        broadcastEvent(tsbk.getIdentifiers(), tsbk.getTimestamp(), DecodeEventType.RESPONSE,
                                "UNIT ACKNOWLEDGE:" + uar.getAcknowledgedServiceType().getDescription());
                    }
                    break;
                case ISP_CANCEL_SERVICE_REQUEST:
                    if(tsbk instanceof CancelServiceRequest csr)
                    {
                        broadcastEvent(tsbk, DecodeEventType.CANCEL_CALL, "CANCEL SERVICE:" + csr.getServiceType() +
                            " REASON:" + csr.getCancelReason() + (csr.hasAdditionalInformation() ? " INFO:" +
                                csr.getAdditionalInformation() : ""));
                    }
                    break;
                case ISP_EXTENDED_FUNCTION_RESPONSE:
                    if(tsbk instanceof ExtendedFunctionResponse efr)
                    {
                        broadcastEvent(tsbk, P25SignalingSemantics.eventType(efr.getExtendedFunction(),
                                DecodeEventType.RESPONSE),
                                "EXTENDED FUNCTION:" +
                                efr.getExtendedFunction() + ARGUMENTS_LABEL + efr.getArguments());
                    }
                    break;
                case ISP_EMERGENCY_ALARM_REQUEST:
                    broadcastEvent(tsbk.getIdentifiers(), tsbk.getTimestamp(), DecodeEventType.EMERGENCY,
                            "EMERGENCY ALARM");
                    break;
                case ISP_GROUP_AFFILIATION_REQUEST:
                    if(tsbk instanceof GroupAffiliationRequest request)
                    {
                        broadcastAffiliation(tsbk.getIdentifiers(), tsbk.getTimestamp(), DecodeEventType.REQUEST,
                            GROUP_AFFILIATION_LABEL, P25AffiliationEvent.Outcome.REQUESTED,
                            request.getSourceAddress(), explicitWorkingId(request.getSourceAddress()),
                            request.getGroupAddress());
                    }
                    break;
                case ISP_GROUP_AFFILIATION_QUERY_RESPONSE:
                    if(tsbk instanceof GroupAffiliationQueryResponse gaqr)
                    {
                        broadcastAffiliation(tsbk.getIdentifiers(), tsbk.getTimestamp(), DecodeEventType.RESPONSE,
                            "AFFILIATION - GROUP:" + gaqr.getGroupAddress() + ANNOUNCEMENT_GROUP_LABEL +
                                gaqr.getAnnouncementGroupAddress(), P25AffiliationEvent.Outcome.CONFIRMED,
                            gaqr.getSourceAddress(), explicitWorkingId(gaqr.getSourceAddress()),
                            gaqr.getGroupAddress());
                    }
                    break;
                case ISP_UNIT_DE_REGISTRATION_REQUEST:
                    if(tsbk instanceof UnitDeRegistrationRequest request)
                    {
                        broadcastAffiliation(tsbk.getIdentifiers(), tsbk.getTimestamp(), DecodeEventType.DEREGISTER,
                            "UNIT DE-REGISTRATION REQUEST", P25AffiliationEvent.Outcome.REQUESTED,
                            request.getSourceAddress(), null, null);
                    }
                    break;
                case ISP_UNIT_REGISTRATION_REQUEST:
                    if(tsbk instanceof UnitRegistrationRequest urr)
                    {
                        broadcastEvent(tsbk, DecodeEventType.REGISTER, (urr.isEmergency() ? "EMERGENCY " : "") +
                            "UNIT REGISTRATION REQUEST - CAPABILITY:" + urr.getCapability());
                    }
                    break;
                case ISP_LOCATION_REGISTRATION_REQUEST:
                    if(tsbk instanceof LocationRegistrationRequest lrr)
                    {
                        broadcastEvent(tsbk, DecodeEventType.REGISTER, (lrr.isEmergency() ? "EMERGENCY " : "") +
                            "LOCATION REGISTRATION REQUEST - CAPABILITY:" + lrr.getCapability());
                    }
                    break;
                case ISP_PROTECTION_PARAMETER_REQUEST:
                    broadcastEvent(tsbk.getIdentifiers(), tsbk.getTimestamp(), DecodeEventType.REQUEST,
                            "ENCRYPTION PARAMETERS");
                    break;
                case ISP_IDENTIFIER_UPDATE_REQUEST:
                    broadcastEvent(tsbk.getIdentifiers(), tsbk.getTimestamp(), DecodeEventType.REQUEST,
                            "FREQUENCY BAND DETAILS");
                    break;
                case ISP_ROAMING_ADDRESS_REQUEST:
                    broadcastEvent(tsbk.getIdentifiers(), tsbk.getTimestamp(), DecodeEventType.REQUEST,
                            ROAMING_ADDRESS_LABEL);
                    break;
                case ISP_ROAMING_ADDRESS_RESPONSE:
                    broadcastEvent(tsbk.getIdentifiers(), tsbk.getTimestamp(), DecodeEventType.RESPONSE,
                            ROAMING_ADDRESS_LABEL);
                    break;
                case MOTOROLA_OSP_ACKNOWLEDGE_RESPONSE:
                    processTSBKAcknowledgeResponse(tsbk);
                    break;
                case MOTOROLA_OSP_DENY_RESPONSE:
                    processTSBKDenyResponse(tsbk);
                    break;
                case HARRIS_OSP_EMERGENCY_CANCELLATION:
                    if(tsbk instanceof L3HarrisEmergencyCancellation cancel && cancel.hasCancellationSentinel())
                    {
                        broadcastEvent(tsbk, DecodeEventType.STATUS, "L3Harris emergency cancellation; network FFFFFD; opaque " +
                            cancel.getOpaquePrefix());
                    }
                    break;
                case HARRIS_ISP_REPEATER_ACTIVATION_REQUEST, HARRIS_ISP_REPEATER_AVAILABILITY_REQUEST,
                        HARRIS_OSP_REPEATER_AVAILABILITY_RESPONSE:
                    if(tsbk instanceof L3HarrisRepeaterMessage repeater &&
                        (!repeater.isAvailabilityRequest() || repeater.hasRequestReservedTail()))
                    {
                        broadcastEvent(tsbk, tsbk.getDirection() == Direction.INBOUND ? DecodeEventType.REQUEST :
                            DecodeEventType.RESPONSE, repeater.toString());
                    }
                    break;
                case MOTOROLA_OSP_EMERGENCY_ALARM_ACTIVATION:
                    broadcastEvent(tsbk.getIdentifiers(), tsbk.getTimestamp(), DecodeEventType.EMERGENCY,
                            "RADIO EMERGENCY ALARM ACTIVATION");
                    break;
                case MOTOROLA_OSP_EXTENDED_FUNCTION_COMMAND:
                    processTSBKExtendedFunctionCommand(tsbk);
                    break;
                case MOTOROLA_OSP_QUEUED_RESPONSE:
                    processTSBKQueuedResponse(tsbk);
                    break;
                case MOTOROLA_OSP_TDMA_DATA_CHANNEL:
                    processTSBKActiveTDMADataChannel(tsbk);
                    break;
                default:
                    break;
            }
        }
    }

    /**
     * An invalid control-family frame must not move a conventional P25 channel out of its current state. Trunked
     * P25 retains the existing behavior because invalid control-channel frames still provide channel-rotation/hold
     * evidence. Ignoring the conventional frame, instead of broadcasting an opposite state, also avoids introducing
     * a new IDLE/CALL flicker.
     */
    private void broadcastControlState(P25P1Message message)
    {
        if(mDecoderType != DecoderType.P25_CONVENTIONAL || message.isValid())
        {
            broadcast(new DecoderStateEvent(this, Event.DECODE, State.CONTROL));
        }
    }

    /**
     * TSBK Motorola TDMA data channel is active.
     * @param tsbk with channel
     */
    private void processTSBKActiveTDMADataChannel(TSBKMessage tsbk)
    {
        if(tsbk instanceof MotorolaExplicitTDMADataChannelAnnouncement tdma && tdma.hasChannel())
        {
            if(isTrunkedControlChannel())
            {
                mTrafficChannelManager.processP2DataChannel(tdma.getChannel(), tsbk.getTimestamp());
            }

            observeNetworkConfiguration(mNetworkConfigurationMonitor.process(tsbk), tsbk.getTimestamp());
        }
    }

    /**
     * TSBK Status messaging
     */
    private void processTSBKStatus(TSBKMessage tsbk)
    {
        switch(tsbk.getOpcode())
        {
            case ISP_STATUS_UPDATE_REQUEST:
                if(tsbk instanceof StatusUpdateRequest sur)
                {
                    broadcastEvent(tsbk, DecodeEventType.STATUS, UNIT_LABEL + sur.getUnitStatus() + USER_LABEL +
                            sur.getUserStatus());
                }
                break;
            case ISP_STATUS_QUERY_RESPONSE:
                if(tsbk instanceof StatusQueryResponse sqr)
                {
                    broadcastEvent(tsbk, DecodeEventType.STATUS, UNIT_LABEL + sqr.getUnitStatus() + USER_LABEL +
                            sqr.getUserStatus());
                }
                break;
            case ISP_STATUS_QUERY_REQUEST:
                if(tsbk instanceof StatusQueryRequest)
                {
                    broadcastEvent(tsbk.getIdentifiers(), tsbk.getTimestamp(), DecodeEventType.QUERY,
                            UNIT_AND_USER_STATUS_LABEL);
                }
                break;
            case OSP_STATUS_QUERY:
                if(tsbk instanceof StatusQuery)
                {
                    broadcastEvent(tsbk.getIdentifiers(), tsbk.getTimestamp(), DecodeEventType.QUERY,
                            UNIT_AND_USER_STATUS_LABEL);
                }
                break;
            case OSP_STATUS_UPDATE:
                if(tsbk instanceof StatusUpdate su)
                {
                    broadcastEvent(tsbk, DecodeEventType.STATUS,
                            UNIT_LABEL + su.getUnitStatus() + USER_LABEL + su.getUserStatus());
                }
                break;
            default:
                break;
        }
    }

    private void processTSBKSndcpReconnectRequest(TSBKMessage tsbk)
    {
        if(tsbk instanceof SNDCPReconnectRequest srr)
        {
            broadcastEvent(tsbk, DecodeEventType.REQUEST,
 		"SNDCP RECONNECT " + (srr.hasDataToSend() ? "- DATA TO SEND " : "")
                    + srr.getDataServiceOptions())
;
        }
    }

    private void processTSBKSndcpDataPageResponse(TSBKMessage tsbk)
    {
        if(tsbk instanceof SNDCPDataPageResponse sdpr)
        {
            broadcastEvent(tsbk, DecodeEventType.RESPONSE,
 		sdpr.getAnswerResponse() + " SNDCP DATA " + sdpr.getDataServiceOptions());
        }
    }

    private void processTSBKTelephoneInterconnectAnswerResponse(TSBKMessage tsbk)
    {
        if(tsbk instanceof TelephoneInterconnectAnswerResponse tiar)
        {
            broadcastEvent(tsbk, DecodeEventType.RESPONSE,
 		tiar.getAnswerResponse() + " TELEPHONE INTERCONNECT " + tiar.getServiceOptions());
        }
    }

    private void processTSBKUnitToUnitAnswerResponse(TSBKMessage tsbk)
    {
        if(tsbk instanceof UnitToUnitVoiceServiceAnswerResponse uuvsar)
        {
            broadcastEvent(tsbk, DecodeEventType.RESPONSE,
 		uuvsar.getAnswerResponse() + " UNIT-2-UNIT VOICE SERVICE " + uuvsar.getServiceOptions());
        }
    }

    private void processTSBKUnitRegistrationResponse(TSBKMessage tsbk)
    {
        if(tsbk instanceof UnitRegistrationResponse urr)
        {
            Identifier registeredRadio = urr.getRegisteredRadio(mNetworkConfigurationStabilizer.getStableNetworkWacn());
            broadcastAffiliation(List.of(registeredRadio), tsbk.getTimestamp(), DecodeEventType.REGISTER,
                urr.getResponse() + " UNIT REGISTRATION - UNIT ID:" + registeredRadio,
                P25AffiliationEvent.Outcome.from(urr.getResponse()), registeredRadio, urr.getSourceAddress(), null);
        }
    }

    private void processTSBKLocationRegistrationResponse(TSBKMessage tsbk)
    {
        if(tsbk instanceof LocationRegistrationResponse lrr)
        {
            Response response = lrr.getResponse();
            broadcastAffiliation(tsbk.getIdentifiers(), tsbk.getTimestamp(), DecodeEventType.REGISTER,
                response + " LOCATION REGISTRATION - GROUP:" + lrr.getGroupAddress(),
                P25AffiliationEvent.Outcome.from(response), lrr.getTargetAddress(),
                explicitWorkingId(lrr.getTargetAddress()), lrr.getGroupAddress());
        }
    }

    private void processTSBKGroupAffiliationResponse(TSBKMessage tsbk)
    {
        if(tsbk instanceof GroupAffiliationResponse gar)
        {
            Response response = gar.getAffiliationResponse();
            broadcastAffiliation(tsbk.getIdentifiers(), tsbk.getTimestamp(), DecodeEventType.RESPONSE,
                response + " AFFILIATION GROUP: " + gar.getGroupAddress() +
                (gar.isGlobalAffiliation() ? " (GLOBAL)" : " (LOCAL)") + ANNOUNCEMENT_GROUP_LABEL +
                    gar.getAnnouncementGroupAddress(), P25AffiliationEvent.Outcome.from(response),
                gar.getTargetAddress(), explicitWorkingId(gar.getTargetAddress()), gar.getGroupAddress());
        }
    }

    private void processTSBKDenyResponse(TSBKMessage tsbk)
    {
        if(tsbk instanceof DenyResponse dr)
        {
            broadcastDenial(tsbk, dr.getDenyReasonCode(), dr.isVendorSpecificReason(),
                "DENY: " + dr.getDeniedServiceType().getDescription() +
                    REASON_LABEL + dr.getDenyReason() + " - INFO: " + dr.getAdditionalInfo());
        }
        else if(tsbk instanceof MotorolaDenyResponse mdr)
        {
            broadcastDenial(tsbk, mdr.getDenyReasonCode(), mdr.isVendorSpecificReason(),
                "DENY: " + mdr.getDeniedServiceType().getDescription()
                    + REASON_LABEL + mdr.getDenyReason() + " - INFO: " + mdr.getAdditionalInfo());
        }
    }

    private void processTSBKExtendedFunctionCommand(TSBKMessage tsbk)
    {
        if(tsbk instanceof ExtendedFunctionCommand efc)
        {
            broadcastEvent(tsbk, P25SignalingSemantics.eventType(efc.getExtendedFunction(), DecodeEventType.COMMAND),
                    "FUNCTION: " + efc.getExtendedFunction() +
                    ARGUMENTS_LABEL + efc.getArguments());
        }
        else if(tsbk instanceof MotorolaExtendedFunctionCommand mefc)
        {
            if(mefc.isSupergroupCreate())
            {
                mPatchGroupManager.addPatchGroup(mefc.getSuperGroup(), tsbk.getTimestamp());
                observeManagedPatchGroup(mefc.getSuperGroup(), tsbk.getTimestamp());
                broadcastEvent(tsbk, DecodeEventType.COMMAND, "CREATE SUPERGROUP:" + mefc.getSuperGroup());
            }
            else if(mefc.isSupergroupCancel())
            {
                mPatchGroupManager.removePatchGroup(mefc.getSuperGroup(), tsbk.getTimestamp());
                observeManagedPatchGroup(mefc.getSuperGroup(), tsbk.getTimestamp());
                broadcastEvent(tsbk, DecodeEventType.COMMAND, "CANCEL SUPERGROUP:" + mefc.getSuperGroup());
            }
            else
            {
                broadcastEvent(tsbk, DecodeEventType.COMMAND, "FUNCTION CLASS: " + mefc.getFunctionClass() +
                        " OPERAND:" + mefc.getFunctionOperand() + ARGUMENTS_LABEL + mefc.getFunctionArguments());
            }
        }

    }

    private void processTSBKQueuedResponse(TSBKMessage tsbk)
    {
        if(tsbk instanceof QueuedResponse qr)
        {
            String details = "QUEUED: " + qr.getQueuedResponseServiceType().getDescription() + REASON_LABEL +
                qr.getQueuedResponseReason() + " INFO: " + qr.getAdditionalInfo();

            if(P25SignalingSemantics.isBusy(qr.getQueuedResponseReason()))
            {
                broadcastBusyEvent(tsbk, details);
            }
            else
            {
                broadcastEvent(tsbk, DecodeEventType.RESPONSE, details);
            }
        }
        else if(tsbk instanceof MotorolaQueuedResponse mqr)
        {
            String details = "QUEUED: " + mqr.getQueuedServiceType().getDescription() + REASON_LABEL +
                mqr.getQueuedResponseReason() + " INFO: " + mqr.getAdditionalInfo();

            if(P25SignalingSemantics.isBusy(mqr.getQueuedResponseReason()))
            {
                broadcastBusyEvent(tsbk, details);
            }
            else
            {
                broadcastEvent(tsbk, DecodeEventType.RESPONSE, details);
            }
        }
    }

    private void processTSBKAcknowledgeResponse(TSBKMessage tsbk)
    {
        if(tsbk instanceof AcknowledgeResponse ar)
        {
            boolean emergency = ar.getAcknowledgedService() == Opcode.ISP_EMERGENCY_ALARM_REQUEST;
            broadcastEvent(tsbk, emergency ? DecodeEventType.EMERGENCY_ALARM_ACKNOWLEDGED : DecodeEventType.RESPONSE,
                emergency ? "Emergency alarm request acknowledged by network" :
                    "ACKNOWLEDGE " + ar.getAcknowledgedService().getDescription());
        }
        else if(tsbk instanceof MotorolaAcknowledgeResponse mar)
        {
            broadcastEvent(tsbk, DecodeEventType.ACKNOWLEDGE, "ACKNOWLEDGE " + mar.getAcknowledgedService().getDescription());
        }
    }

    /**
     * TSBK Channel Grant Update messages
     */
    private void processTSBKChannelGrantUpdate(TSBKMessage tsbk)
    {
        switch(tsbk.getOpcode())
        {
            case MOTOROLA_OSP_GROUP_REGROUP_CHANNEL_UPDATE:
                if(tsbk instanceof MotorolaGroupRegroupChannelUpdate pgvcgu)
                {
                    processControlAnnouncedTrafficUpdate(pgvcgu.getChannel1(), null, Collections.singletonList(pgvcgu.getPatchGroup1()),
                            tsbk.getOpcode(), pgvcgu.getTimestamp());

                    if(pgvcgu.hasPatchGroup2())
                    {
                        processControlAnnouncedTrafficUpdate(pgvcgu.getChannel2(), null, Collections.singletonList(pgvcgu.getPatchGroup2()),
                                tsbk.getOpcode(), pgvcgu.getTimestamp());
                    }
                }
                break;
            case OSP_GROUP_VOICE_CHANNEL_GRANT_UPDATE:
                if(tsbk instanceof GroupVoiceChannelGrantUpdate gvcgu)
                {
                    processControlAnnouncedTrafficUpdate(gvcgu.getChannelA(), null, Collections.singletonList(gvcgu.getGroupAddressA()),
                            tsbk.getOpcode(), gvcgu.getTimestamp());

                    if(gvcgu.hasGroupB())
                    {
                        processControlAnnouncedTrafficUpdate(gvcgu.getChannelB(), null, Collections.singletonList(gvcgu.getGroupAddressB()),
                                tsbk.getOpcode(), gvcgu.getTimestamp());
                    }
                }
                break;
            case OSP_GROUP_VOICE_CHANNEL_GRANT_UPDATE_EXPLICIT:
                if(tsbk instanceof GroupVoiceChannelGrantUpdateExplicit gvcgue)
                {
                    processControlAnnouncedTrafficUpdate(gvcgue.getChannel(), gvcgue.getServiceOptions(), gvcgue.getIdentifiers(),
                            tsbk.getOpcode(), gvcgue.getTimestamp());
                }
                break;
            case OSP_TELEPHONE_INTERCONNECT_VOICE_CHANNEL_GRANT_UPDATE:
                if(tsbk instanceof TelephoneInterconnectVoiceChannelGrantUpdate tivcgu)
                {
                    processControlAnnouncedTrafficUpdate(tivcgu.getChannel(), tivcgu.getServiceOptions(), tivcgu.getIdentifiers(),
                            tsbk.getOpcode(), tivcgu.getTimestamp());
                }
                break;
            case OSP_UNIT_TO_UNIT_VOICE_CHANNEL_GRANT_UPDATE:
                if(tsbk instanceof UnitToUnitVoiceChannelGrantUpdate uuvcgu)
                {
                    processControlAnnouncedTrafficUpdate(uuvcgu.getChannel(), null, uuvcgu.getIdentifiers(), tsbk.getOpcode(),
                            uuvcgu.getTimestamp());
                }
                break;
            default:
                break;
        }
    }

    /**
     * TSBK Channel Grant messages
     */
    private void processTSBKChannelGrant(TSBKMessage tsbk)
    {
        switch(tsbk.getOpcode())
        {
            case MOTOROLA_OSP_GROUP_REGROUP_CHANNEL_GRANT:
                if(tsbk instanceof MotorolaGroupRegroupChannelGrant mgrcg)
                {
                    processControlTrafficGrant(mgrcg.getChannel(), mgrcg.getServiceOptions(), mgrcg.getIdentifiers(), tsbk.getOpcode(),
                            mgrcg.getTimestamp());
                }
                break;
            case OSP_GROUP_DATA_CHANNEL_GRANT:
                if(tsbk instanceof GroupDataChannelGrant gdcg)
                {
                    processControlTrafficGrant(gdcg.getChannel(), gdcg.getDataServiceOptions(), gdcg.getIdentifiers(),
                            tsbk.getOpcode(), gdcg.getTimestamp());
                }
                break;
            case OSP_GROUP_VOICE_CHANNEL_GRANT:
                if(tsbk instanceof GroupVoiceChannelGrant gvcg)
                {
                    processControlTrafficGrant(gvcg.getChannel(), gvcg.getServiceOptions(), gvcg.getIdentifiers(), tsbk.getOpcode(),
                            gvcg.getTimestamp());
                }
                break;
            case OSP_SNDCP_DATA_CHANNEL_GRANT:
                if(tsbk instanceof SNDCPDataChannelGrant dcg)
                {
                    processControlTrafficGrant(dcg.getChannel(), dcg.getServiceOptions(), dcg.getIdentifiers(), tsbk.getOpcode(),
                            dcg.getTimestamp());
                }
                break;
            case OSP_UNIT_TO_UNIT_VOICE_CHANNEL_GRANT:
                if(tsbk instanceof UnitToUnitVoiceChannelGrant uuvcg)
                {
                    processControlTrafficGrant(uuvcg.getChannel(), null, uuvcg.getIdentifiers(), tsbk.getOpcode(),
                            uuvcg.getTimestamp());
                }
                break;
            case OSP_TELEPHONE_INTERCONNECT_VOICE_CHANNEL_GRANT:
                if(tsbk instanceof TelephoneInterconnectVoiceChannelGrant tivcg)
                {
                    processControlTrafficGrant(tivcg.getChannel(), tivcg.getServiceOptions(), tivcg.getIdentifiers(), tsbk.getOpcode(),
                            tivcg.getTimestamp());
                }
                break;
            default:
                break;
        }
    }

    /**
     * Processes a Link Control Word (LCW) that is carried by either an LDU1 or a TDULC message.
     *
     * Note: this method does not broadcast a DecoderStateEvent -- that is handled by the parent message processing
     * method.
     *
     * @param lcw that is non-null and valid
     */
    private void processLC(LinkControlWord lcw, long timestamp, boolean isTerminator)
    {
        switch(lcw.getOpcode())
        {
            case SOURCE_ID_EXTENSION:
                //Ignore - handled elsewhere
                break;
            //Calls getting ready to start or in-progress on this channel
            case GROUP_VOICE_CHANNEL_USER, HARRIS_GROUP_VOICE_CHANNEL_USER, MOTOROLA_GROUP_REGROUP_VOICE_CHANNEL_USER,
                    TELEPHONE_INTERCONNECT_VOICE_CHANNEL_USER, UNIT_TO_UNIT_VOICE_CHANNEL_USER,
                    UNIT_TO_UNIT_VOICE_CHANNEL_USER_EXTENDED:
                if(!isTerminator)
                {
                    processLCChannelUser(lcw, timestamp);
                }
                break;
            case MOTOROLA_TALK_COMPLETE:
                if(lcw instanceof LCMotorolaTalkComplete)
                {
                    //TCM has already closed the call event.  Remove the FROM user identifiers to prepare for the
                    //next call.
                    getIdentifierCollection().remove(IdentifierClass.USER, Role.FROM);
                }
                break;

            //Call termination
            case CALL_TERMINATION_OR_CANCELLATION:
                //Note: we only broadcast an END state if this is a network-commanded channel teardown
                if(lcw instanceof LCCallTermination lcct && lcct.isNetworkCommandedTeardown())
                {
                    broadcast(new DecoderStateEvent(this, Event.END, State.FADE));
                }
                break;

            case HARRIS_GROUP_VOICE_CHANNEL_UPDATE:
                if(lcw instanceof LCHarrisGroupVoiceChannelUpdate update && lcw.isValid() && !lcw.isEncrypted())
                {
                    broadcastEvent(update.getIdentifiers(), timestamp, DecodeEventType.STATUS,
                        "L3Harris group channel update; channel " + update.getChannel() + "; opaque " + update.getOpaqueTail());
                }
                break;

            //Voice Channel Update messages - indicates calls in-progress on another channel - ignored
            case GROUP_VOICE_CHANNEL_UPDATE, GROUP_VOICE_CHANNEL_UPDATE_EXPLICIT:
                break;

            //Network configuration messages
            case RFSS_STATUS_BROADCAST:
                if((getCurrentChannel() == null || isResolvedChannel(getCurrentChannel())) &&
                        mChannel.isStandardChannel() && lcw instanceof LCRFSSStatusBroadcast sb &&
                        isResolvedChannel(sb.getChannel()))
                {
                    setCurrentChannel(sb.getChannel());
                    DecoderLogicalChannelNameIdentifier channelID =
                            DecoderLogicalChannelNameIdentifier.create(sb.getChannel().toString(), Protocol.APCO25);
                    getIdentifierCollection().update(channelID);
                    setCurrentFrequency(sb.getChannel().getDownlinkFrequency());
                    FrequencyConfigurationIdentifier frequencyID = FrequencyConfigurationIdentifier
                            .create(sb.getChannel().getDownlinkFrequency());
                    getIdentifierCollection().update(frequencyID);
                }

                observeNetworkConfiguration(mNetworkConfigurationMonitor.process(lcw), timestamp);
                break;
            case RFSS_STATUS_BROADCAST_EXPLICIT:
                if((getCurrentChannel() == null || isResolvedChannel(getCurrentChannel())) &&
                        mChannel.isStandardChannel() && lcw instanceof LCRFSSStatusBroadcastExplicit sb &&
                        isResolvedChannel(sb.getChannel()))
                {
                    setCurrentChannel(sb.getChannel());
                    DecoderLogicalChannelNameIdentifier channelID =
                            DecoderLogicalChannelNameIdentifier.create(sb.getChannel().toString(), Protocol.APCO25);
                    getIdentifierCollection().update(channelID);
                    setCurrentFrequency(sb.getChannel().getDownlinkFrequency());
                    FrequencyConfigurationIdentifier frequencyID = FrequencyConfigurationIdentifier
                            .create(sb.getChannel().getDownlinkFrequency());
                    getIdentifierCollection().update(frequencyID);
                }

                observeNetworkConfiguration(mNetworkConfigurationMonitor.process(lcw), timestamp);
                break;

            case NETWORK_STATUS_BROADCAST:
                if((getCurrentChannel() == null || isResolvedChannel(getCurrentChannel())) &&
                        mChannel.isStandardChannel() && lcw instanceof LCNetworkStatusBroadcast sb &&
                        isResolvedChannel(sb.getChannel()))
                {
                    setCurrentChannel(sb.getChannel());
                    DecoderLogicalChannelNameIdentifier channelID =
                            DecoderLogicalChannelNameIdentifier.create(sb.getChannel().toString(), Protocol.APCO25);
                    getIdentifierCollection().update(channelID);
                    setCurrentFrequency(sb.getChannel().getDownlinkFrequency());
                    FrequencyConfigurationIdentifier frequencyID = FrequencyConfigurationIdentifier
                            .create(sb.getChannel().getDownlinkFrequency());
                    getIdentifierCollection().update(frequencyID);
                }

                observeNetworkConfiguration(mNetworkConfigurationMonitor.process(lcw), timestamp);
                break;
            case NETWORK_STATUS_BROADCAST_EXPLICIT:
                if((getCurrentChannel() == null || isResolvedChannel(getCurrentChannel())) &&
                        mChannel.isStandardChannel() && lcw instanceof LCNetworkStatusBroadcastExplicit sb &&
                        isResolvedChannel(sb.getChannel()))
                {
                    setCurrentChannel(sb.getChannel());
                    DecoderLogicalChannelNameIdentifier channelID =
                            DecoderLogicalChannelNameIdentifier.create(sb.getChannel().toString(), Protocol.APCO25);
                    getIdentifierCollection().update(channelID);
                    setCurrentFrequency(sb.getChannel().getDownlinkFrequency());
                    FrequencyConfigurationIdentifier frequencyID = FrequencyConfigurationIdentifier
                            .create(sb.getChannel().getDownlinkFrequency());
                    getIdentifierCollection().update(frequencyID);
                }

                observeNetworkConfiguration(mNetworkConfigurationMonitor.process(lcw), timestamp);
                break;

            case ADJACENT_SITE_STATUS_BROADCAST, ADJACENT_SITE_STATUS_BROADCAST_EXPLICIT,
                    CHANNEL_IDENTIFIER_UPDATE, CHANNEL_IDENTIFIER_UPDATE_VU, PROTECTION_PARAMETER_BROADCAST,
                    SECONDARY_CONTROL_CHANNEL_BROADCAST, SECONDARY_CONTROL_CHANNEL_BROADCAST_EXPLICIT,
                    SYSTEM_SERVICE_BROADCAST:
                observeNetworkConfiguration(mNetworkConfigurationMonitor.process(lcw), timestamp);
                break;

            //Patch Group management
            case MOTOROLA_GROUP_REGROUP_ADD:
                mPatchGroupManager.addPatchGroups(lcw.getIdentifiers(), timestamp);
                observeManagedPatchGroups(lcw.getIdentifiers(), timestamp);
                break;
            case MOTOROLA_GROUP_REGROUP_DELETE:
                mPatchGroupManager.removePatchGroups(lcw.getIdentifiers(), timestamp);
                observeManagedPatchGroups(lcw.getIdentifiers(), timestamp);
                break;
            case MOTOROLA_GROUP_REGROUP_VOICE_CHANNEL_UPDATE:
                //Voice Channel Update message - indicates calls in-progress on another channel - ignored
                break;
            case MOTOROLA_FAILSOFT:
                //Ignore - there's nothing we can do with failsoft
                break;
            case MOTOROLA_TALKER_ALIAS_HEADER, MOTOROLA_TALKER_ALIAS_DATA_BLOCK, MOTOROLA_TALKER_ALIAS_DATA_BLOCK_EVEN:
                //Handled by the assembler in the message processor.
                break;
            case L3HARRIS_TALKER_ALIAS_BLOCK_1, L3HARRIS_TALKER_ALIAS_BLOCK_2,
                    L3HARRIS_TALKER_ALIAS_BLOCK_3, L3HARRIS_TALKER_ALIAS_BLOCK_4:
                if(!isTerminator && lcw instanceof LCHarrisTalkerAliasBase fragment)
                {
                    observeHarrisTalkerAliasFragment(fragment);
                }
                break;
            case TAIT_TALKER_ALIAS:
                if(!isTerminator && lcw instanceof LCTaitTalkerAlias alias)
                {
                    processTaitTalkerAlias(alias, timestamp);
                }
                break;

            //Other events
            case CALL_ALERT:
                broadcastEvent(lcw.getIdentifiers(), timestamp, DecodeEventType.PAGE, "Call Alert");
                break;
            case EXTENDED_FUNCTION_COMMAND:
                if(lcw instanceof LCExtendedFunctionCommand efc)
                {
                    broadcastEvent(lcw.getIdentifiers(), timestamp,
                            P25SignalingSemantics.eventType(efc.getExtendedFunction(), DecodeEventType.COMMAND),
                            "Function: " +
                            efc.getExtendedFunction() +
                            " Arguments:" + efc.getExtendedFunctionArguments());
                }
                break;
            case EXTENDED_FUNCTION_COMMAND_EXTENDED:
                if(lcw instanceof LCExtendedFunctionCommandExtended efce)
                {
                    broadcastEvent(lcw.getIdentifiers(), timestamp,
                            P25SignalingSemantics.eventType(efce.getExtendedFunction(), DecodeEventType.COMMAND),
                            "Function: " +
                            efce.getExtendedFunction() + " Arguments:" + efce.getExtendedFunctionArguments());
                }
                break;
            case GROUP_AFFILIATION_QUERY:
                broadcastEvent(lcw.getIdentifiers(), timestamp, DecodeEventType.QUERY, "Group Affiliation");
                break;
            case MESSAGE_UPDATE:
                if(lcw instanceof LCMessageUpdate mu)
                {
                    broadcastEvent(lcw.getIdentifiers(), timestamp, DecodeEventType.SDM,
                            "MSG:" + mu.getShortDataMessage());
                }
                break;
            case MESSAGE_UPDATE_EXTENDED:
                if(lcw instanceof LCMessageUpdateExtended mue)
                {
                    broadcastEvent(lcw.getIdentifiers(), timestamp, DecodeEventType.SDM, "MSG:" +
                            mue.getShortDataMessage());
                }
                break;
            case STATUS_QUERY:
                broadcastEvent(lcw.getIdentifiers(), timestamp, DecodeEventType.QUERY, "Status");
                break;
            case STATUS_UPDATE:
                if(lcw instanceof LCStatusUpdate su)
                {
                    broadcastEvent(lcw.getIdentifiers(), timestamp, DecodeEventType.STATUS,
                            UNIT_LABEL + su.getUnitStatus() + USER_LABEL + su.getUserStatus());
                }
                break;
            case STATUS_UPDATE_EXTENDED:
                if(lcw instanceof LCStatusUpdateExtended sue)
                {
                    broadcastEvent(lcw.getIdentifiers(), timestamp, DecodeEventType.STATUS, UNIT_LABEL +
                            sue.getUnitStatus() + USER_LABEL + sue.getUserStatus());
                }
                break;
            case TELEPHONE_INTERCONNECT_ANSWER_REQUEST:
                if(lcw instanceof LCTelephoneInterconnectAnswerRequest tiar)
                {
                    broadcastEvent(lcw.getIdentifiers(), timestamp, DecodeEventType.PAGE, "Telephone Call:" +
                            tiar.getTelephoneNumber());
                }
                break;
            case UNIT_AUTHENTICATION_COMMAND:
                broadcastEvent(lcw.getIdentifiers(), timestamp, DecodeEventType.AUTHENTICATE, "Authenticate Unit");
                break;
            case UNIT_REGISTRATION_COMMAND:
                broadcastEvent(lcw.getIdentifiers(), timestamp, DecodeEventType.COMMAND, "Unit Registration");
                break;
            case UNIT_TO_UNIT_ANSWER_REQUEST:
                broadcastEvent(lcw.getIdentifiers(), timestamp, DecodeEventType.PAGE, "Unit-to-Unit Answer Request");
                break;
            case L3HARRIS_RETURN_TO_CONTROL_CHANNEL:
                if(lcw instanceof LCHarrisReturnToControlChannel control && lcw.isValid() && !lcw.isEncrypted())
                {
                    broadcastEvent(lcw.getIdentifiers(), timestamp, DecodeEventType.RESPONSE,
                        "L3Harris working-channel control: data user or conditional release (context dependent); opaque " +
                            control.getUnknown());
                }
                break;
            case MOTOROLA_EMERGENCY_ALARM_ACTIVATION:
                if(lcw instanceof LCMotorolaEmergencyAlarmActivation)
                {
                    broadcastEvent(lcw.getIdentifiers(), timestamp, DecodeEventType.EMERGENCY, "EMERGENCY ALARM ACTIVATION");
                }
                break;
            case MOTOROLA_UNIT_GPS:
                if(lcw instanceof LCMotorolaUnitGPS gps)
                {
                    broadcastTrafficGPS(gps.getLocation(), gps.getGeoPosition(), timestamp);
                }
                break;
            case L3HARRIS_TALKER_GPS_COMPLETE:
                if(lcw instanceof LCHarrisTalkerGPSComplete gps && gps.isValid())
                {
                    var binding = mTrafficChannelManager.processP1TrafficCurrentUser(getCurrentFrequency(),
                        gps.getLocation(), timestamp, gps.getSourceRadio(), gps.getFirstFragmentTimestampMs());
                    if(gps.getSourceRadio() != null && binding == null) return;
                    var identifiers = AudioActivityCallEvent.projectAcceptedSource(binding, getIdentifierCollection());
                    if(gps.getLocation() != null) identifiers.update(gps.getLocation());
                    var report = gps.getReport();
                    var builder = PlottableDecodeEvent.plottableBuilder(DecodeEventType.GPS, timestamp)
                        .location(gps.getGeoPosition()).locationDetails(gps.getLocationDetails())
                        .channel(getCurrentChannel()).details(report.eventDescription()).end(timestamp)
                        .protocol(Protocol.APCO25).identifiers(identifiers);
                    if(report.headingDegrees() != null) builder.heading(report.headingDegrees());
                    builder.speed(report.speedKnots() * 1.852);
                    broadcast(builder.build());
                }
                break;
            default:
                break;
        }
    }

    private void broadcastTrafficGPS(P25Location location, GeoPosition position, long timestamp)
    {
        var binding = mTrafficChannelManager.processP1TrafficCurrentUser(getCurrentFrequency(), location, timestamp);
        var identifiers = AudioActivityCallEvent.projectAcceptedSource(binding, getIdentifierCollection());
        identifiers.update(location);
        broadcast(PlottableDecodeEvent.plottableBuilder(DecodeEventType.GPS, timestamp)
            .location(position).channel(getCurrentChannel()).details(location.toString()).end(timestamp)
            .protocol(Protocol.APCO25).identifiers(identifiers).build());
    }

    @Override
    public P25NetworkConfigurationSnapshot getP25NetworkConfigurationSnapshot()
    {
        return mNetworkConfigurationStabilizer.getSnapshot();
    }

    @Override
    public synchronized void receiveDecoderStateEvent(DecoderStateEvent event)
    {
        switch(event.getEvent())
        {
            case REQUEST_RESET:
                resetState();
                resetHarrisTalkerAliasSource();
                mNetworkConfigurationMonitor.reset();
                break;
            case NOTIFICATION_SOURCE_FREQUENCY:
                long frequency = event.getFrequency();

                if(mSourceFrequency != frequency)
                {
                    clearAlgorithmAuthority();
                    resetHarrisTalkerAliasSource();
                    mSourceFrequency = frequency;

                    if(mSiteMetadataEnabled)
                    {
                        mNetworkConfigurationMonitor.reset();
                        mNetworkConfigurationStabilizer.reset();
                    }
                }

                setCurrentFrequency(frequency);

                //Notify the TCM that our control frequency has changed.
                if(isTrunkedControlChannel())
                {
                    updateControlNACFrequency(frequency);
                    mTrafficChannelManager.setCurrentControlFrequency(frequency, mChannel);
                }
                break;
            default:
                break;
        }
    }

    private void clearAlgorithmAuthority()
    {
        mCallEncryptedByAlgorithm = null;
        mAlgorithmSource = null;
        mAlgorithmTarget = null;
    }

    @Override
    public synchronized void reset()
    {
        clearAlgorithmAuthority();
        super.reset();
        resetHarrisTalkerAliasSource();
        clearControlNAC();

        if(isTrunkedControlChannel())
        {
            mTrafficChannelManager.resetControlSourceState();
        }
    }

    @Override
    protected void resetState()
    {
        clearAlgorithmAuthority();
        super.resetState();
        mTrafficChannelManager.processTrafficCallEnd(getCurrentFrequency(), TimeslotMessage.TIMESLOT_1,
            System.currentTimeMillis(), false);
    }

    @Override
    public void start()
    {
        super.start();

        //Change the default (45-second) traffic channel timeout to 1 second
        if(mChannel.isTrafficChannel())
        {
            broadcast(new ChangeChannelTimeoutEvent(this, ChannelType.TRAFFIC, 1000));
        }
    }

    @Override
    public void init()
    {
        //No additional initialization required for P25 phase 1 decoder state.
    }
}
