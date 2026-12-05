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
package io.github.dsheirer.module.decode.p25;

import io.github.dsheirer.module.decode.p25.phase1.message.lc.motorola.LCMotorolaBaseStationId;
import io.github.dsheirer.module.decode.p25.telemetry.P25NetworkConfigurationSnapshot;
import io.github.dsheirer.module.decode.p25.telemetry.P25VoiceBsiTracker;
import io.github.dsheirer.metadata.site.SiteMetadataSnapshotRequest;
import io.github.dsheirer.metadata.site.SiteReceiverContext;
import java.util.function.Supplier;

import io.github.dsheirer.channel.IChannelDescriptor;
import io.github.dsheirer.channel.metadata.activity.ChannelActivityModel;
import io.github.dsheirer.controller.channel.Channel;
import io.github.dsheirer.controller.channel.Channel.ChannelType;
import io.github.dsheirer.controller.channel.ChannelConfigurationKey;
import io.github.dsheirer.controller.channel.ChannelEvent;
import io.github.dsheirer.controller.channel.ChannelEvent.Event;
import io.github.dsheirer.controller.channel.ChannelProcessingManager.RemoteTrafficOpenResult;
import io.github.dsheirer.controller.channel.IChannelEventListener;
import io.github.dsheirer.controller.channel.IChannelEventProvider;
import io.github.dsheirer.controller.channel.event.ChannelStartProcessingRequest;
import io.github.dsheirer.controller.channel.event.PostChannelModuleEventRequest;
import io.github.dsheirer.eventbus.MyEventBus;
import io.github.dsheirer.audio.call.AudioActivityCallEvent;
import io.github.dsheirer.module.decode.p25.phase2.message.mac.structure.PushToTalk;
import io.github.dsheirer.identifier.Form;
import io.github.dsheirer.identifier.Identifier;
import io.github.dsheirer.identifier.IdentifierClass;
import io.github.dsheirer.health.CallOutcome;
import io.github.dsheirer.health.CallTally;
import io.github.dsheirer.health.ChannelHealth;
import io.github.dsheirer.health.HealthRegistry;
import io.github.dsheirer.health.UnresolvedGrants;
import io.github.dsheirer.identifier.IdentifierCollection;
import io.github.dsheirer.identifier.MutableIdentifierCollection;
import io.github.dsheirer.identifier.Role;
import io.github.dsheirer.identifier.alias.TalkerAliasIdentifier;
import io.github.dsheirer.identifier.alias.TalkerAliasManager;
import io.github.dsheirer.identifier.alias.TalkerAliasManagerProvider;
import io.github.dsheirer.identifier.encryption.EncryptionKeyIdentifier;
import io.github.dsheirer.identifier.patch.PatchGroupIdentifier;
import io.github.dsheirer.identifier.patch.PatchGroupPreLoadDataContent;
import io.github.dsheirer.identifier.scramble.ScrambleParameterIdentifier;
import io.github.dsheirer.identifier.radio.FullyQualifiedRadioIdentifier;
import io.github.dsheirer.identifier.radio.RadioIdentifier;
import io.github.dsheirer.identifier.radio.ResolvedRadioIdentity;
import io.github.dsheirer.identifier.talkgroup.TalkgroupIdentifier;
import io.github.dsheirer.log.LoggingSuppressor;
import io.github.dsheirer.message.IMessage;
import io.github.dsheirer.message.IMessageListener;
import io.github.dsheirer.message.TimeslotMessage;
import io.github.dsheirer.module.decode.config.DecodeConfiguration;
import io.github.dsheirer.module.decode.DecoderType;
import io.github.dsheirer.module.decode.event.DecodeEvent;
import io.github.dsheirer.module.decode.event.DecodeEventDuplicateDetector;
import io.github.dsheirer.module.decode.event.DecodeEventType;
import io.github.dsheirer.module.decode.event.IDecodeEvent;
import io.github.dsheirer.module.decode.event.IDecodeEventProvider;
import io.github.dsheirer.module.decode.p25.bandplan.P25BandplanOverrideRegistry;
import io.github.dsheirer.module.decode.p25.identifier.channel.APCO25Channel;
import io.github.dsheirer.module.decode.p25.identifier.channel.APCO25ExplicitChannel;
import io.github.dsheirer.module.decode.p25.identifier.channel.P25Channel;
import io.github.dsheirer.module.decode.p25.identifier.channel.P25ExplicitChannel;
import io.github.dsheirer.module.decode.p25.identifier.channel.P25P2Channel;
import io.github.dsheirer.module.decode.p25.identifier.channel.P25P2ExplicitChannel;
import io.github.dsheirer.module.decode.p25.identifier.channel.StandardChannel;
import io.github.dsheirer.module.decode.p25.phase1.DecodeConfigP25;
import io.github.dsheirer.module.decode.p25.phase1.DecodeConfigP25Phase1;
import io.github.dsheirer.module.decode.p25.phase1.P25P1NACPreloadDataContent;
import io.github.dsheirer.module.decode.p25.phase1.message.IFrequencyBand;
import io.github.dsheirer.module.decode.p25.phase1.message.P25P1Message;
import io.github.dsheirer.module.decode.p25.phase1.message.pdu.ambtc.osp.AMBTCNetworkStatusBroadcast;
import io.github.dsheirer.module.decode.p25.phase1.message.tsbk.Opcode;
import io.github.dsheirer.module.decode.p25.phase1.message.tsbk.standard.osp.NetworkStatusBroadcast;
import io.github.dsheirer.module.decode.p25.phase2.DecodeConfigP25Phase2;
import io.github.dsheirer.module.decode.p25.phase2.P25P2ScrambleParametersPreloadData;
import io.github.dsheirer.module.decode.p25.phase2.enumeration.ScrambleParameters;
import io.github.dsheirer.module.decode.p25.phase2.message.mac.MacOpcode;
import io.github.dsheirer.module.decode.p25.reference.DataServiceOptions;
import io.github.dsheirer.module.decode.p25.reference.ServiceOptions;
import io.github.dsheirer.module.decode.p25.reference.VoiceServiceOptions;
import io.github.dsheirer.module.decode.traffic.TrafficChannelManager;
import io.github.dsheirer.module.decode.traffic.CallSystemIdentity;
import io.github.dsheirer.module.decode.traffic.TrunkedIdentityDomain;
import io.github.dsheirer.module.decode.traffic.TrunkedIdentityEligibility;
import io.github.dsheirer.module.decode.traffic.TrunkedTalkerAliasEvent;
import io.github.dsheirer.module.decode.traffic.RadioSystemKey;
import io.github.dsheirer.preference.encryption.VoiceEncryptionDisplay;
import io.github.dsheirer.protocol.Protocol;
import io.github.dsheirer.remote.P25RemoteChannelDescriptor;
import io.github.dsheirer.remote.P25RemotePhase;
import io.github.dsheirer.remote.P25RemoteTrafficOpen;
import io.github.dsheirer.sample.Listener;
import io.github.dsheirer.source.config.SourceConfigRemote;
import io.github.dsheirer.source.config.SourceConfigTuner;
import io.github.dsheirer.source.config.SourceConfigTunerMultipleFrequency;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Queue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.LinkedTransferQueue;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BooleanSupplier;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Monitors traffic channel state for a control channel and monitors individual traffic channel updates to track all
 * call events across the system.
 *
 * Call events originate on the control channel and receive continuing updates from the control channel.  Events
 * continue on the traffic channel.  The call event trackers manage the call event until call end where the call
 * duration is updated from the control messaging and once the traffic channel is allocated the tracker only accepts
 * event timing updates from the traffic messaging and at the end of the call the tracker marks the event as complete.
 * Further updates to an ended event will cause the event to be removed and replaced with the next tracked event.
 *
 * Creates and reuses a limited set of Channel instances each with a TRAFFIC channel type.  Since each of the traffic
 * channels will be using the same decoder type and configuration options, we reuse each of the channel instances to
 * allow the ChannelProcessingManager to reuse a cached set of processing chains that are created as each channel is
 * activated.
 *
 * Each traffic channel is activated by sending a ChannelEvent via the channel model.  The channel processing manager
 * receives the activation request.  If successful, a processing chain is activated for the traffic channel.  Otherwise,
 * a channel event is broadcast indicating that the channel could not be activated.  On teardown of an activated traffic
 * channel, a channel event is broadcast to indicate the traffic channels is no longer active.
 *
 * The ReentrantLock (mLock) protects threaded access to the mTSxChannelGrantEventMaps and to the allocated and
 * available traffic channel lists and queues.
 */
public class P25TrafficChannelManager extends TrafficChannelManager implements IDecodeEventProvider, IChannelEventListener,
    IChannelEventProvider, IMessageListener, TalkerAliasManagerProvider
{
    private static final Logger mLog = LoggerFactory.getLogger(P25TrafficChannelManager.class);
    private static final LoggingSuppressor LOGGING_SUPPRESSOR = new LoggingSuppressor(mLog);
    public static final String CHANNEL_START_REJECTED = "CHANNEL START REJECTED";
    public static final String MAX_TRAFFIC_CHANNELS_EXCEEDED = "MAX TRAFFIC CHANNELS EXCEEDED";
    public static final String ENCRYPTED_CALL_IGNORED = "ENCRYPTED CALL IGNORED";
    private static final String PHASE_1_ENCRYPTED_CALL_IGNORED =
        ENCRYPTED_CALL_IGNORED + " - PHASE 1 CHANNEL GRANT";
    private static final String PHASE_2_ENCRYPTED_CALL_IGNORED =
        ENCRYPTED_CALL_IGNORED + " - PHASE 2 CHANNEL GRANT";
    private static final String PHASE_1_CALL_DETAILS = "PHASE 1 CALL ";
    private static final int MAX_REMOTE_TRAFFIC_GENERATION_TOMBSTONES = 2_048;

    private Queue<Channel> mAvailablePhase1TrafficChannelQueue = new LinkedTransferQueue<>();
    private Queue<Channel> mAvailablePhase2TrafficChannelQueue = new LinkedTransferQueue<>();
    private List<Channel> mManagedPhase1TrafficChannels;
    private List<Channel> mManagedPhase2TrafficChannels;
    private Map<Long,Channel> mAllocatedTrafficChannelMap = new HashMap<>();
    private Map<Long,P25TrafficChannelEventTracker> mTS1ChannelGrantEventMap = new HashMap<>();
    private Map<Long,P25TrafficChannelEventTracker> mTS2ChannelGrantEventMap = new HashMap<>();
    private ReentrantLock mLock = new ReentrantLock();
    private Map<Integer, IFrequencyBand> mFrequencyBandMap = new ConcurrentHashMap<>();
    private final P25FrequencyBandConfirmationTracker mFrequencyBandConfirmationTracker =
        new P25FrequencyBandConfirmationTracker();
    private final P25BandplanOverrideRegistry mBandplanOverrideRegistry;
    private final P25IdentityResolver mIdentityResolver;
    private final boolean mUseBandplanOverride;
    private volatile P25SiteIdentity mStabilizedOverrideIdentity;
    private volatile P25SiteIdentity mStabilizedRuntimeIdentity;
    private volatile Integer mWuidLeaseMinutes;
    private final String mWuidConfigurationId;
    private volatile P25SiteIdentity mWuidSourceIdentity;
    private volatile long mWuidLastHeartbeat;
    private Listener<ChannelEvent> mChannelEventListener;
    private Listener<IDecodeEvent> mDecodeEventListener;
    private TrafficChannelTeardownMonitor mTrafficChannelTeardownMonitor = new TrafficChannelTeardownMonitor();
    private volatile Supplier<P25NetworkConfigurationSnapshot> mControlSnapshotSupplier;
    private final P25VoiceBsiTracker mVoiceBsi =
        new P25VoiceBsiTracker();

    private Channel mParentChannel;
    private ScrambleParameters mPhase2ScrambleParameters;
    private Listener<IMessage> mMessageListener;
    private boolean mIgnoreDataCalls;
    private boolean mIgnoreEncryptedCalls;
    private final BooleanSupplier mVoiceDecryptionModuleLoaded;
    private ChannelActivityModel mChannelActivityModel;
    //Used only for data calls
    private DecodeEventDuplicateDetector mDuplicateDetector = new DecodeEventDuplicateDetector();
    private final TalkerAliasManager mTalkerAliasManager = new TalkerAliasManager();
    private final boolean mGrantAllocationEnabled;
    private final ChannelHealth mHealth;
    private final CallTally mCallTally;
    private UnresolvedGrants mUnresolvedGrants = new UnresolvedGrants();
    private long mUnresolvedHealthGeneration = -1;
    private final Map<String,RemoteTrafficAllocation> mRemoteTrafficAllocations = new HashMap<>();
    private final RemoteTrafficGenerationHistory mRemoteTrafficGenerations =
        new RemoteTrafficGenerationHistory(MAX_REMOTE_TRAFFIC_GENERATION_TOMBSTONES);

    private record RemoteTrafficAllocation(long generation, long frequency, P25RemotePhase phase, Channel channel)
    {
    }

    /**
     * Keeps a bounded recent replay window. Sender stream IDs are random UUIDs and TCP preserves frame order, so an
     * indefinite history provides no additional normal-session protection while leaking one entry per completed call.
     * Access is protected by the traffic manager lock.
     */
    static final class RemoteTrafficGenerationHistory
    {
        private final int mCapacity;
        private final LinkedHashMap<String,Long> mGenerations = new LinkedHashMap<>();

        RemoteTrafficGenerationHistory(int capacity)
        {
            if(capacity <= 0)
            {
                throw new IllegalArgumentException("Replay history capacity must be positive");
            }

            mCapacity = capacity;
        }

        Long get(String streamId)
        {
            return mGenerations.get(streamId);
        }

        void record(String streamId, long generation)
        {
            //Refresh an existing stream's insertion position so its newest generation stays in the replay window.
            mGenerations.remove(streamId);
            mGenerations.put(streamId, generation);

            while(mGenerations.size() > mCapacity)
            {
                mGenerations.remove(mGenerations.keySet().iterator().next());
            }
        }

        int size()
        {
            return mGenerations.size();
        }

        void clear()
        {
            mGenerations.clear();
        }
    }

    /**
     * Constructs an instance.
     * @param parentChannel (ie control channel) that owns this traffic channel manager
     */
    public P25TrafficChannelManager(Channel parentChannel)
    {
        this(parentChannel, P25BandplanOverrideRegistry.empty(), new P25IdentityResolver(), () -> false);
    }

    public P25TrafficChannelManager(Channel parentChannel, P25BandplanOverrideRegistry bandplanOverrideRegistry)
    {
        this(parentChannel, bandplanOverrideRegistry, new P25IdentityResolver(), () -> false);
    }

    public P25TrafficChannelManager(Channel parentChannel, P25BandplanOverrideRegistry bandplanOverrideRegistry,
                                    BooleanSupplier voiceDecryptionModuleLoaded)
    {
        this(parentChannel, bandplanOverrideRegistry, new P25IdentityResolver(), voiceDecryptionModuleLoaded);
    }

    public P25TrafficChannelManager(Channel parentChannel, P25BandplanOverrideRegistry bandplanOverrideRegistry,
                                    P25IdentityResolver identityResolver)
    {
        this(parentChannel, bandplanOverrideRegistry, identityResolver, () -> false);
    }

    /** Shared receiver identity state and the current, non-blocking voice-decryption availability. */
    public P25TrafficChannelManager(Channel parentChannel, P25BandplanOverrideRegistry bandplanOverrideRegistry,
                                    P25IdentityResolver identityResolver,
                                    BooleanSupplier voiceDecryptionModuleLoaded)
    {
        mParentChannel = parentChannel;
        mWuidConfigurationId = parentChannel.getConfigurationId();
        mGrantAllocationEnabled = !(parentChannel.getSourceConfiguration() instanceof SourceConfigRemote);
        //A mirrored channel is measured by its sender. It must not enter this node's reporting scope or windows.
        //Conventional P25 also owns a private manager for voice identity and lifecycle, but its sample/squelch
        //monitor supplies conventional coverage instead of trunked grant totals.
        boolean reportsTrunkedCalls = mGrantAllocationEnabled &&
            (parentChannel.getDecodeConfiguration() instanceof DecodeConfigP25Phase1 ||
                parentChannel.getDecodeConfiguration() instanceof DecodeConfigP25Phase2);
        mHealth = reportsTrunkedCalls ? HealthRegistry.getInstance().channel(parentChannel) : null;
        mCallTally = reportsTrunkedCalls ? HealthRegistry.getInstance().calls(parentChannel) : null;
        mVoiceDecryptionModuleLoaded = Objects.requireNonNull(voiceDecryptionModuleLoaded);
        mBandplanOverrideRegistry = bandplanOverrideRegistry != null ? bandplanOverrideRegistry :
            P25BandplanOverrideRegistry.empty();
        mIdentityResolver = identityResolver != null ? identityResolver :
            new P25IdentityResolver();
        mUseBandplanOverride = parentChannel.getDecodeConfiguration() instanceof DecodeConfigP25 p25 &&
            p25.getUseP25BandplanOverride();

        if(parentChannel.getDecodeConfiguration() instanceof DecodeConfigP25Phase1 phase1)
        {
            // A remote sender owns traffic allocation. These local allocation preferences must not mark its
            // control grants as ignored.
            mIgnoreDataCalls = mGrantAllocationEnabled && phase1.getIgnoreDataCalls();
            mIgnoreEncryptedCalls = mGrantAllocationEnabled && phase1.getIgnoreEncryptedCalls();
            createPhase1TrafficChannels(phase1.getTrafficChannelPoolSize(), phase1);
            DecodeConfigP25Phase2 phase2TrafficConfig = new DecodeConfigP25Phase2();
            phase2TrafficConfig.setIgnoreDataCalls(mIgnoreDataCalls);
            phase2TrafficConfig.setIgnoreEncryptedCalls(mIgnoreEncryptedCalls);
            createPhase2TrafficChannels(phase1.getTrafficChannelPoolSize(), phase2TrafficConfig);
        }
        else if(parentChannel.getDecodeConfiguration() instanceof DecodeConfigP25Phase2 phase2)
        {
            mIgnoreDataCalls = mGrantAllocationEnabled && phase2.getIgnoreDataCalls();
            mIgnoreEncryptedCalls = mGrantAllocationEnabled && phase2.getIgnoreEncryptedCalls();
            DecodeConfigP25Phase1 phase1TrafficConfig = new DecodeConfigP25Phase1();
            phase1TrafficConfig.setIgnoreDataCalls(mIgnoreDataCalls);
            phase1TrafficConfig.setIgnoreEncryptedCalls(mIgnoreEncryptedCalls);
            createPhase1TrafficChannels(phase2.getTrafficChannelPoolSize(), phase1TrafficConfig);
            createPhase2TrafficChannels(phase2.getTrafficChannelPoolSize(), phase2);
        }
    }

    public void setChannelActivityModel(ChannelActivityModel channelActivityModel)
    {
        mChannelActivityModel = channelActivityModel;
    }

    /** Current parent preference for a traffic chain whose startup may have waited in the lifecycle queue. */
    public io.github.dsheirer.audio.call.AudioPreferenceOrderEvent captureAudioPreferenceOrder()
    {
        return io.github.dsheirer.audio.call.AudioPreferenceOrderEvent.capture(mParentChannel);
    }

    /**
     * Talker alias manager
     * @return manager
     */
    public TalkerAliasManager getTalkerAliasManager()
    {
        return mTalkerAliasManager;
    }

    /**
     * Promotes current radio and group assignments before applying the independent over-the-air talker alias cache. Both
     * lookups are bounded and in-memory; callers can safely use this on decoder callbacks.
     */
    public void enrichMutableIdentifiers(MutableIdentifierCollection identifiers, long timestamp)
    {
        P25SiteIdentity servingIdentity = servingSiteIdentity();
        mIdentityResolver.enrich(servingIdentity, identifiers, timestamp);
        mTalkerAliasManager.enrichMutable(identifiers, servingIdentity != null ? servingIdentity.wacn() : -1,
            servingIdentity != null ? servingIdentity.system() : -1);
    }

    /**
     * Updates the ephemeral live WUID registry from the same accepted/confirmed/cleared structured event that is
     * handed to the statistics writer. Requests, denials and incomplete identities never create assignments.
     */
    public P25IdentityResolver.AssignmentObservation processP25RadioPresence(
        P25AffiliationEvent.Outcome outcome, DecodeEventType eventType, P25RadioPresence presence, long timestamp)
    {
        observeControlSource(timestamp);
        if(outcome == P25AffiliationEvent.Outcome.ACCEPTED ||
            outcome == P25AffiliationEvent.Outcome.CONFIRMED)
        {
            return eventType == DecodeEventType.REGISTER ?
                mIdentityResolver.register(servingSiteIdentity(), presence, timestamp, mWuidLeaseMinutes, mWuidConfigurationId) :
                mIdentityResolver.refresh(servingSiteIdentity(), presence, timestamp, mWuidLeaseMinutes, mWuidConfigurationId);
        }
        else if(outcome == P25AffiliationEvent.Outcome.CLEARED)
        {
            mIdentityResolver.clear(servingSiteIdentity(), presence, timestamp, mWuidLeaseMinutes);
        }
        return null;
    }

    /** Accepted explicit group associations share the same receiver-scoped resolver and continuity context. */
    public boolean processP25GroupPresence(P25AffiliationEvent.Outcome outcome, Identifier<?> group, long timestamp)
    {
        observeControlSource(timestamp);
        return mIdentityResolver.observeGroup(servingSiteIdentity(), group,
            outcome == P25AffiliationEvent.Outcome.ACCEPTED || outcome == P25AffiliationEvent.Outcome.CONFIRMED,
            timestamp, mWuidConfigurationId);
    }

    /** Valid control messages keep observation continuity separate from a subscriber's WUID lease. */
    public void observeControlSource(long timestamp)
    {
        if(!mParentChannel.isStandardChannel())
        {
            return;
        }
        P25SiteIdentity identity = servingSiteIdentity();
        if(identity == null)
        {
            if(mWuidSourceIdentity != null)
            {
                mIdentityResolver.observationGap(mWuidSourceIdentity, mWuidConfigurationId, timestamp);
                mWuidSourceIdentity = null;
                mWuidLastHeartbeat = 0;
            }
            return;
        }
        P25SiteIdentity previous = mWuidSourceIdentity;
        boolean same = previous != null && previous.wacn() == identity.wacn() &&
            previous.system() == identity.system();
        if(same && timestamp >= mWuidLastHeartbeat && timestamp - mWuidLastHeartbeat < 1_000L)
        {
            return;
        }
        if(previous != null && !same)
        {
            mIdentityResolver.observationGap(previous, mWuidConfigurationId, timestamp);
        }
        mWuidSourceIdentity = identity;
        mWuidLastHeartbeat = timestamp;
        mIdentityResolver.observeSource(identity, mWuidConfigurationId, timestamp);
    }

    private P25SiteIdentity servingSiteIdentity()
    {
        P25SiteIdentity configured = mParentChannel != null ? mParentChannel.getP25SiteIdentity() : null;
        P25SiteIdentity observed = mStabilizedRuntimeIdentity;
        //A positively conflicting broadcast cannot establish assignments in the channel's captured system.
        //Absent runtime evidence does not invalidate an otherwise captured serving identity.
        if(configured != null && observed != null &&
            (configured.wacn() != observed.wacn() || configured.system() != observed.system())) return null;
        return configured != null ? configured : observed;
    }

    /**
     * Records a completed Phase 1 talker alias independently of the current call tracker, then applies it to the
     * tracker when the call is still active.
     */
    public void processP1MotorolaTalkerAlias(long frequency, RadioIdentifier radio, Identifier talkgroup,
                                             TalkerAliasIdentifier alias, IdentifierCollection identifiers,
                                             long timestamp)
    {
        if(isUsableTalkerAlias(alias))
        {
            observeTalkerAlias(radio, alias, identifiers, timestamp,
                activeTalkerAliasCallIdentity(frequency, TimeslotMessage.TIMESLOT_1, radio, talkgroup,
                    timestamp));
            applyAuthoritativeTalkerAlias(frequency, TimeslotMessage.TIMESLOT_1, radio, talkgroup, alias, timestamp);
        }
    }

    /**
     * Records a completed Phase 1 Harris talker alias.  Harris traffic-channel signalling can use a console/proxy RID,
     * so a matching control-channel grant source is preferred when it is available.
     */
    public void processP1HarrisTalkerAlias(long frequency, RadioIdentifier radio, TalkerAliasIdentifier alias,
                                           IdentifierCollection identifiers, long timestamp)
    {
        processContextTalkerAlias(frequency, TimeslotMessage.TIMESLOT_1, radio, alias, identifiers, timestamp);
    }

    /** Tait format 0 contains only text; accept it only against the same active, source-bearing call. */
    public boolean processP1TaitTalkerAlias(long frequency, RadioIdentifier radio, TalkerAliasIdentifier alias,
                                           IdentifierCollection identifiers, long timestamp)
    {
        return processContextTalkerAlias(frequency, TimeslotMessage.TIMESLOT_1, radio, alias, identifiers, timestamp);
    }

    /**
     * Records a completed Phase 2 talker alias independently of the current call tracker, then applies it to the
     * tracker when the call is still active.
     */
    public void processP2MotorolaTalkerAlias(long frequency, int timeslot, RadioIdentifier radio,
                                             Identifier talkgroup, TalkerAliasIdentifier alias,
                                             IdentifierCollection identifiers, long timestamp)
    {
        if(!isUsableTalkerAlias(alias))
        {
            return;
        }

        observeTalkerAlias(radio, alias, identifiers, timestamp,
            activeTalkerAliasCallIdentity(frequency, timeslot, radio, talkgroup, timestamp));
        applyAuthoritativeTalkerAlias(frequency, timeslot, radio, talkgroup, alias, timestamp);
    }

    /**
     * Records a Phase 2 Harris alias against the traffic-channel source that accompanied it.  Unlike Motorola's
     * complete alias message, the Harris message does not carry an independently verifiable radio and talkgroup.
     */
    public boolean processP2HarrisTalkerAlias(long frequency, int timeslot, RadioIdentifier radio,
                                           TalkerAliasIdentifier alias, IdentifierCollection identifiers,
                                           long timestamp)
    {
        return processContextTalkerAlias(frequency, timeslot, radio, alias, identifiers, timestamp);
    }

    /**
     * Context-only alias messages contain text but no embedded radio identity. Reject a conflicting traffic/grant source
     * instead of guessing which radio owns the alias.
     */
    private boolean processContextTalkerAlias(long frequency, int timeslot, RadioIdentifier radio,
                                          TalkerAliasIdentifier alias, IdentifierCollection identifiers,
                                          long timestamp)
    {
        if(!isUsableTalkerAlias(alias) || radio == null || radio.getRole() != Role.FROM || !radio.isValid())
        {
            return false;
        }
        alias = alias.bindTo(radio);
        if(alias == null) return false;

        //Names are optional observations. A contended call update must never hold up the decoder callback.
        if(!mLock.tryLock()) return false;

        try
        {
            P25TrafficChannelEventTracker tracker = getTracker(frequency, timeslot);
            if(tracker == null || tracker.isComplete() || identifiers == null ||
                timestamp < tracker.getEvent().getTimeStart() ||
                !tracker.isSameCallCheckingToOnly(identifiers, timestamp)) return false;

            Identifier trackedSource = tracker.getEvent().getIdentifierCollection().getFromIdentifier();
            if(!(trackedSource instanceof RadioIdentifier trackedRadio) ||
                !TrunkedIdentityEligibility.isEligibleDecodedIdentifier(Protocol.APCO25,
                    TrunkedIdentityDomain.STANDARD, trackedRadio) ||
                !radioMatches(radio, trackedRadio, tracker.getRadioSystemKey())) return false;

            TalkerAliasIdentifier owned = alias.bindTo(radio, tracker.getRadioSystemKey(),
                ChannelConfigurationKey.configured(mParentChannel));
            if(owned == null) return false;

            observeTalkerAlias(radio, owned, identifiers, timestamp,
                new CallSystemIdentity(tracker.getEvent().getTimeStart(), tracker.getRadioSystemKey()));
            tracker.addIdentifierIfMissing(owned);
            tracker.updateDurationTraffic(timestamp);
            broadcast(tracker, timestamp);
            return true;
        }
        finally
        {
            mLock.unlock();
        }
    }

    /**
     * Applies an authoritative Motorola alias to the live call only when that call still has the radio and talkgroup
     * encoded in the alias message.  The independently decoded radio/alias observation is retained even when a late
     * alias arrives after the traffic channel has moved to another talker.
     */
    private void applyAuthoritativeTalkerAlias(long frequency, int timeslot, RadioIdentifier radio,
                                               Identifier talkgroup, TalkerAliasIdentifier alias, long timestamp)
    {
        if(!mLock.tryLock()) return;

        try
        {
            P25TrafficChannelEventTracker tracker = getTracker(frequency, timeslot);

            if(tracker == null || tracker.isComplete() || tracker.isStale(timestamp) ||
                timestamp < tracker.getEvent().getTimeStart())
            {
                return;
            }

            IdentifierCollection tracked = tracker.getEvent().getIdentifierCollection();

            if(radioMatches(radio, tracked.getFromIdentifier(), tracker.getRadioSystemKey()) &&
                talkgroupMatches(talkgroup, tracked.getToIdentifier()))
            {
                //Carry accepted canonical identity into subsequent call snapshots. An abbreviated update must not
                //erase it, and a canonical-only home observation never invents a separate Working-ID assignment.
                if(radio instanceof FullyQualifiedRadioIdentifier)
                {
                    tracker.addIdentifierIfMissing(radio);
                }
                TalkerAliasIdentifier owned = alias.bindTo(radio, tracker.getRadioSystemKey());
                if(owned == null) return;
                tracker.addIdentifierIfMissing(owned);
                tracker.updateDurationTraffic(timestamp);
                broadcast(tracker, timestamp);
            }
        }
        finally
        {
            mLock.unlock();
        }
    }

    private static boolean radioMatches(RadioIdentifier authoritative, Identifier tracked, String servingSystemKey)
    {
        ResolvedRadioIdentity identity = ResolvedRadioIdentity.from(authoritative);
        return identity != null && identity.matchesWithinScope(ResolvedRadioIdentity.from(tracked), servingSystemKey);
    }

    private static boolean talkgroupMatches(Identifier authoritative, Identifier tracked)
    {
        if(authoritative == null || tracked == null)
        {
            return false;
        }

        if(authoritative.equals(tracked))
        {
            return true;
        }

        return tracked instanceof PatchGroupIdentifier patchGroup &&
            authoritative.equals(patchGroup.getValue().getPatchGroup());
    }

    private void observeTalkerAlias(RadioIdentifier radio, TalkerAliasIdentifier alias,
                                    IdentifierCollection identifiers, long timestamp,
                                    CallSystemIdentity callIdentity)
    {
        if(radio == null || radio.getRole() != Role.FROM)
        {
            return;
        }

        alias = alias.bindTo(radio, callIdentity != null ? callIdentity.radioSystemKey() : null,
            ChannelConfigurationKey.configured(mParentChannel));
        if(alias == null) return;
        mTalkerAliasManager.update(radio, alias, callIdentity != null ? callIdentity.radioSystemKey() : null);
        IdentifierCollection context = identifiers != null ?
            new IdentifierCollection(identifiers.getIdentifiers()) : new IdentifierCollection();
        context.setTimeslot(identifiers != null ? identifiers.getTimeslot() : 0);
        if(callIdentity != null && callIdentity.radioSystemKey() != null)
        {
            MyEventBus.getGlobalEventBus().post(new TrunkedTalkerAliasEvent(mParentChannel, Protocol.APCO25, radio,
                alias, context, TrunkedIdentityDomain.STANDARD,
                timestamp > 0 ? timestamp : System.currentTimeMillis(), callIdentity));
        }
    }

    /** Returns the serving system and start time captured by the matching active physical call. */
    private CallSystemIdentity activeTalkerAliasCallIdentity(long frequency, int timeslot, RadioIdentifier radio,
                                                             Identifier talkgroup, long timestamp)
    {
        if(!mLock.tryLock()) return null;

        try
        {
            P25TrafficChannelEventTracker tracker = getTracker(frequency, timeslot);
            if(tracker == null || tracker.isComplete() || tracker.isStale(timestamp) ||
                timestamp < tracker.getEvent().getTimeStart())
            {
                return null;
            }

            IdentifierCollection tracked = tracker.getEvent().getIdentifierCollection();
            Identifier trackedSource = tracked != null ? tracked.getFromIdentifier() : null;
            Identifier trackedTarget = tracked != null ? tracked.getToIdentifier() : null;
            boolean sourceConflict = trackedSource instanceof RadioIdentifier trackedRadio &&
                !radioMatches(radio, trackedRadio, tracker.getRadioSystemKey());
            boolean targetConflict = talkgroup != null && !talkgroupMatches(talkgroup, trackedTarget);
            if(sourceConflict || targetConflict)
            {
                return null;
            }

            return new CallSystemIdentity(tracker.getEvent().getTimeStart(), tracker.getRadioSystemKey());
        }
        finally
        {
            mLock.unlock();
        }
    }

    private static boolean isUsableTalkerAlias(TalkerAliasIdentifier alias)
    {
        return alias != null && alias.getValue() != null && !alias.getValue().toString().isBlank();
    }

    /**
     * Stores the frequency band (aka Identifier Update) to use for preload data in starting a new traffic channel.
     * Rejects corrupt or misframed messages before they can poison channel resolution.
     * @param frequencyBand to store
     */
    public void processFrequencyBand(IFrequencyBand frequencyBand)
    {
        P25FrequencyBandConfirmationTracker.ObservationResult observation =
            mFrequencyBandConfirmationTracker.observe(mFrequencyBandMap, frequencyBand, false);

        if(observation.pending())
        {
            return;
        }

        P25FrequencyBandValidator.RegistrationResult result = observation.registration();

        if(result.replaced())
        {
            mLog.warn("P25 frequency band replacing existing:{} with candidate:{}",
                P25FrequencyBandValidator.describe(result.existing()),
                P25FrequencyBandValidator.describe(frequencyBand));
        }
        else if(!result.accepted())
        {
            mLog.warn("P25 frequency band rejected {} correctedBits:{} - {}{}",
                P25FrequencyBandValidator.describe(frequencyBand),
                P25FrequencyBandValidator.getCorrectedBitCount(frequencyBand),
                result.rejectReason().getDescription(),
                result.existing() != null ? " existing:" + P25FrequencyBandValidator.describe(result.existing()) : "");
        }
    }

    /**
     * Resolves a control-channel grant exclusively from this manager's confirmed, NAC-gated band plan. Any band
     * attached upstream is overwritten and cannot authorize a traffic-channel frequency by itself.
     */
    public boolean resolveControlChannel(APCO25Channel channel)
    {
        if(channel == null || channel.getValue() == null)
        {
            return false;
        }

        Map<Integer,IFrequencyBand> frequencyBands = getEffectiveFrequencyBands();
        channel.clearFrequencyBands();
        IFrequencyBand frequencyBand = frequencyBands.get(channel.getValue().getDownlinkBandIdentifier());

        if(frequencyBand == null)
        {
            return false;
        }

        P25FrequencyBandValidator.applyFrequencyBands(channel, frequencyBands);
        return P25FrequencyBandValidator.isResolvedChannel(channel);
    }

    /**
     * Uses one complete matching manual plan when the channel opted in. Otherwise, uses the plan learned from the
     * current control channel. The manual plan lives outside control-source state and therefore survives rotation.
     */
    private Map<Integer,IFrequencyBand> getEffectiveFrequencyBands()
    {
        if(mUseBandplanOverride)
        {
            P25SiteIdentity identity = mParentChannel.getP25SiteIdentity() != null ?
                mParentChannel.getP25SiteIdentity() : mStabilizedOverrideIdentity;
            Map<Integer,IFrequencyBand> override = mBandplanOverrideRegistry.getFrequencyBands(identity);

            if(!override.isEmpty())
            {
                return override;
            }
        }

        return mFrequencyBandMap;
    }

    /** Bound by the standard decoder; snapshot projection and voice BSI learning run only on the site observer. */
    public void setControlSnapshotSupplier(Supplier<P25NetworkConfigurationSnapshot> supplier)
    {
        mControlSnapshotSupplier = supplier;
    }

    public P25NetworkConfigurationSnapshot getSiteSnapshot()
    {
        mVoiceBsi.generation(mParentChannel.getProcessingIncarnation(), mParentChannel.getSiteEvidenceTuningGeneration());
        var supplier = mControlSnapshotSupplier;
        return supplier != null ? mVoiceBsi.merge(supplier.get()) : null;
    }

    /** Captures only small references on the decoder thread. The existing bounded observer owns all projection. */
    public SiteMetadataSnapshotRequest voiceBsiRequest(Channel traffic,
        LCMotorolaBaseStationId bsi,
        long frequency, long timestamp)
    {
        if(!traffic.isTrafficChannel() || !mParentChannel.isStandardChannel() || frequency <= 0 ||
            bsi == null || !bsi.isValid() || bsi.isEncrypted() || mControlSnapshotSupplier == null) return null;
        var parentContext = SiteReceiverContext.capture(mParentChannel, Protocol.APCO25);
        if(traffic.getSiteEvidenceProcessingIncarnation() != parentContext.processingIncarnation() ||
            traffic.getSiteEvidenceTuningGeneration() != parentContext.siteEvidenceTuningGeneration()) return null;
        var trafficContext = SiteReceiverContext.capture(traffic, Protocol.APCO25, frequency);
        return new SiteMetadataSnapshotRequest(mParentChannel, parentContext, () -> {
            if(!trafficContext.matchesCurrentChannel(traffic) ||
                traffic.getSiteEvidenceProcessingIncarnation() != parentContext.processingIncarnation()) return null;
            mVoiceBsi.generation(parentContext.processingIncarnation(), parentContext.siteEvidenceTuningGeneration());
            mVoiceBsi.observe(frequency, bsi.getCallsign(), timestamp);
            return getSiteSnapshot();
        }, timestamp);
    }

    /**
     * Makes a complete, stabilized site identity available for override lookup before the existing site learner has
     * verified and persisted it. This does not bind or change the channel identity.
     */
    public void processNetworkConfigurationIdentity(P25SiteIdentity identity)
    {
        processNetworkConfigurationIdentity(identity, null);
    }

    /**
     * Updates the stable serving identity and latest advertised temporary-WUID lease. A missing lease retains the
     * last explicit value; when no value has ever been advertised the registry uses the conservative 270-minute
     * standards-valid minimum.
     */
    public void processNetworkConfigurationIdentity(P25SiteIdentity identity, Integer wuidLeaseMinutes)
    {
        processNetworkConfigurationIdentity(identity, wuidLeaseMinutes, System.currentTimeMillis());
    }

    public void processNetworkConfigurationIdentity(P25SiteIdentity identity, Integer wuidLeaseMinutes, long timestamp)
    {
        if(identity != null)
        {
            P25SiteIdentity previous = mStabilizedRuntimeIdentity;
            if(previous != null && (previous.wacn() != identity.wacn() || previous.system() != identity.system()))
            {
                mWuidLeaseMinutes = null;
            }
            mStabilizedRuntimeIdentity = identity;

            //The site's identity, as node health reports give it: what its control channel says it is, confirmed.
            if(mHealth != null)
            {
                mHealth.identity("wacn", identity.wacn());
                mHealth.identity("sysId", identity.system());
                mHealth.identity("rfss", identity.rfss());
                mHealth.identity("site", identity.site());
            }
        }

        if(wuidLeaseMinutes != null && (wuidLeaseMinutes == P25IdentityResolver.NO_EXPIRY_LEASE_MINUTES ||
            wuidLeaseMinutes >= P25IdentityResolver.DEFAULT_LEASE_MINUTES &&
                wuidLeaseMinutes <= 7_890 && wuidLeaseMinutes % 30 == 0))
        {
            mWuidLeaseMinutes = wuidLeaseMinutes;
        }

        if(mUseBandplanOverride && mParentChannel.getP25SiteIdentity() == null)
        {
            mStabilizedOverrideIdentity = identity;
        }
        observeControlSource(timestamp);
    }

    /**
     * Notification that the control channel frequency is updated and removes any traffic channel that may be running
     * against the same frequency.
     * @param previous frequency (before this update)
     * @param current frequency
     * @param parentChannel configuration
     */
    @Override
    protected void processControlFrequencyUpdate(long previous, long current, Channel parentChannel)
    {
        if(previous == current)
        {
            return;
        }

        //Invalidate placement authority before any facts or traffic grants from the new control source can escape.
        parentChannel.advanceSiteEvidenceTuningGeneration();

        List<Channel> trafficChannelsToDisable;
        ChannelActivityModel channelActivityModel;
        mLock.lock();

        try
        {
            if(mCallTally != null && mCallTally.isEnabled()) mUnresolvedGrants.reset();
            else mUnresolvedGrants = new UnresolvedGrants();

            //Capture traffic channels under the manager lock, but disable them after releasing it.  Channel disable is
            //synchronous and can re-enter a decoder state that is simultaneously waiting for this manager lock.
            trafficChannelsToDisable = new ArrayList<>(mAllocatedTrafficChannelMap.values());

            //All learned authority is scoped to the current control source.
            resetControlSourceState();

            //Remove the control channel from the previous frequency
            mAllocatedTrafficChannelMap.remove(previous);

            //Store the current control channel in the allocated channel map so that we don't allocate a traffic channel against it
            mAllocatedTrafficChannelMap.put(current, parentChannel);
            channelActivityModel = mChannelActivityModel;
        }
        finally
        {
            mLock.unlock();
        }

        for(Channel channelToDisable : trafficChannelsToDisable)
        {
            if(!parentChannel.equals(channelToDisable))
            {
                broadcast(new ChannelEvent(channelToDisable, Event.REQUEST_DISABLE));
            }
        }

        if(channelActivityModel != null &&
            parentChannel.getSourceConfiguration() instanceof SourceConfigTunerMultipleFrequency)
        {
            channelActivityModel.p25CurrentControl(parentChannel, current);
        }
    }

    /**
     * Creates up to the maximum number of traffic channels for use in allocating traffic channels.
     * @param trafficChannelPoolSize number of traffic channels to create
     * @param decodeConfigP25Phase1 to use for each traffic channel
     */
    private void createPhase1TrafficChannels(int trafficChannelPoolSize, DecodeConfigP25Phase1 decodeConfigP25Phase1)
    {
        if(mManagedPhase1TrafficChannels == null)
        {
            List<Channel> trafficChannelList = new ArrayList<>();

            if(trafficChannelPoolSize > 0)
            {
                for(int x = 0; x < trafficChannelPoolSize; x++)
                {
                    trafficChannelList.add(createTrafficChannel(decodeConfigP25Phase1));
                }
            }

            mAvailablePhase1TrafficChannelQueue.addAll(trafficChannelList);
            mManagedPhase1TrafficChannels = Collections.unmodifiableList(trafficChannelList);
        }
    }

    /**
     * Creates up to the maximum number of traffic channels for use in allocating traffic channels.
     * @param trafficChannelPoolSize number of traffic channels to create
     * @param decodeConfiguration for the parent channel
     */
    private void createPhase2TrafficChannels(int trafficChannelPoolSize, DecodeConfiguration decodeConfiguration)
    {
        if(mManagedPhase2TrafficChannels == null)
        {
            List<Channel> trafficChannelList = new ArrayList<>();

            if(trafficChannelPoolSize > 0)
            {
                for(int x = 0; x < trafficChannelPoolSize; x++)
                {
                    trafficChannelList.add(createTrafficChannel(decodeConfiguration));
                }
            }

            mAvailablePhase2TrafficChannelQueue.addAll(trafficChannelList);
            mManagedPhase2TrafficChannels = Collections.unmodifiableList(trafficChannelList);
        }
    }

    private Channel createTrafficChannel(DecodeConfiguration decodeConfiguration)
    {
        Channel trafficChannel = new Channel("T-" + mParentChannel.getName(), ChannelType.TRAFFIC);
        trafficChannel.setDecodeConfiguration(decodeConfiguration);
        syncTrafficChannelIdentity(trafficChannel);
        return trafficChannel;
    }

    private void syncTrafficChannelIdentity(Channel trafficChannel)
    {
        trafficChannel.setAliasListName(mParentChannel.getAliasListName());
        trafficChannel.setAliasListId(mParentChannel.getAliasListId());
        trafficChannel.setSystem(mParentChannel.getSystem());
        trafficChannel.setSite(mParentChannel.getSite());
        trafficChannel.setConfigurationId(mParentChannel.getConfigurationId());
        trafficChannel.setAutoStart(mParentChannel.isAutoStart());
        trafficChannel.setAutoStartOrder(mParentChannel.getAutoStartOrder());
        trafficChannel.setUseAutoStartOrderForAudio(mParentChannel.getUseAutoStartOrderForAudio());
        trafficChannel.setRadioResolveId(mParentChannel.getRadioResolveId());
        trafficChannel.setP25SiteIdentity(mParentChannel.getP25SiteIdentity());
        trafficChannel.setSiteEvidenceProcessingIncarnation(mParentChannel.getProcessingIncarnation());
        trafficChannel.setSiteEvidenceTuningGeneration(mParentChannel.getSiteEvidenceTuningGeneration());
        trafficChannel.setEventLogConfiguration(mParentChannel.getEventLogConfiguration());
        trafficChannel.setRecordConfiguration(mParentChannel.getRecordConfiguration());
    }

    /**
     * Broadcasts an initial or update decode event to any registered listener.
     */
    public void broadcast(DecodeEvent decodeEvent)
    {
        if(mDecodeEventListener != null)
        {
            if(decodeEvent.getEventType() == DecodeEventType.DATA_CALL &&
                    mDuplicateDetector.isDuplicate(decodeEvent, System.currentTimeMillis()))
            {
                return;
            }

            mDecodeEventListener.receive(decodeEvent);
        }
    }

    /**
     * Broadcasts the decode event from the tracker.
     * @param tracker containing a decode event.
     */
    public void broadcast(P25TrafficChannelEventTracker tracker)
    {
        P25ChannelGrantEvent event = tracker.getEvent();
        broadcast(tracker, Math.max(event.getTimeStart(), event.getTimeEnd()));
    }

    private void broadcast(P25TrafficChannelEventTracker tracker, long observedAt)
    {
        tracker.publishAttribution();
        broadcast(tracker.getEvent());
        P25CallUpdateEvent update = tracker.callUpdate();
        if(update != null)
        {
            MyEventBus.getGlobalEventBus().post(update);
            if(mChannelActivityModel != null && mParentChannel.getDecodeConfiguration().getDecoderType() ==
                DecoderType.P25_CONVENTIONAL)
                mChannelActivityModel.p25ConventionalCall(mParentChannel, update.call(), update.complete());
        }
        notifyActivityCallFacts(tracker, observedAt);
    }

    /**
     * Retrieves the current event tracker for the specified channel and if the tracker is stale relative to the
     * timestamp, returns null, otherwise returns the current tracker.
     * @param channel to look up the tracker
     * @param timestamp to compare for staleness
     * @return tracker or null
     */
    private P25TrafficChannelEventTracker getTrackerRemoveIfStale(APCO25Channel channel, long timestamp)
    {
        return getTrackerRemoveIfStale(channel.getDownlinkFrequency(), channel.getTimeslot(), timestamp);
    }

    private P25TrafficChannelEventTracker getControlContinuationTracker(APCO25Channel channel, long timestamp)
    {
        return getControlContinuationTracker(channel.getDownlinkFrequency(), channel.getTimeslot(), timestamp);
    }

    private P25TrafficChannelEventTracker getControlContinuationTracker(long frequency, int timeslot, long timestamp)
    {
        P25TrafficChannelEventTracker tracker = getTracker(frequency, timeslot);

        if(tracker != null && tracker.isStaleControlContinuation(timestamp))
        {
            removeTracker(frequency, timeslot);
            tracker = null;
        }

        return tracker;
    }

    /**
     * Retrieves the current event tracker for the specified channel and if the tracker is stale relative to the
     * timestamp, returns null, otherwise returns the current tracker.
     * @param frequency to look up the tracker
     * @param timeslot to look up the tracker
     * @param timestamp to compare for staleness
     * @return tracker or null
     */
    private P25TrafficChannelEventTracker getTrackerRemoveIfStale(long frequency, int timeslot, long timestamp)
    {
        P25TrafficChannelEventTracker tracker = getTracker(frequency, timeslot);

        if(tracker != null && tracker.isStale(timestamp))
        {
            removeTracker(frequency, timeslot);
            tracker = null;
        }

        return tracker;
    }

    /**
     * Gets the tracker from the correct channel grant map.
     * @param frequency for the map lookup
     * @param timeslot to identify the correct map.
     */
    private P25TrafficChannelEventTracker getTracker(long frequency, int timeslot)
    {
        if(timeslot == TimeslotMessage.TIMESLOT_2)
        {
            return mTS2ChannelGrantEventMap.get(frequency);
        }
        else
        {
            return mTS1ChannelGrantEventMap.get(frequency);
        }
    }

    /**
     * Adds the tracker to the correct channel grant map.
     * @param tracker to add
     * @param frequency for the map lookup
     * @param timeslot to identify the correct map.
     */
    private void addTracker(P25TrafficChannelEventTracker tracker, long frequency, int timeslot)
    {
        P25TrafficChannelEventTracker previous = (timeslot == TimeslotMessage.TIMESLOT_2 ?
            mTS2ChannelGrantEventMap : mTS1ChannelGrantEventMap).put(frequency, tracker);
        if(previous != null && previous != tracker) previous.completeAttribution();
    }

    /**
     * Creates and registers a tracker.
     */
    private P25TrafficChannelEventTracker createTracker(P25ChannelGrantEvent event, long frequency, int timeslot)
    {
        String servingSystemKey = RadioSystemKey.p25(servingSiteIdentity());
        IdentifierCollection identifiers = event.getIdentifierCollection();
        if(identifiers != null)
        {
            IdentifierCollection enriched = mIdentityResolver.enrich(servingSiteIdentity(), identifiers,
                event.getTimeStart());
            event.setIdentifierCollection(mTalkerAliasManager.enrich(enriched, servingSystemKey));
        }
        P25TrafficChannelEventTracker tracker = new P25TrafficChannelEventTracker(event, servingSystemKey);
        addTracker(tracker, frequency, timeslot);

        if(event.getEventType() != null && event.getEventType().isVoiceCallEvent())
        {
            if(event.getChannelDescriptor() == null && frequency > 0)
            {
                event.setChannelDescriptor(new StandardChannel(frequency));
            }

            P25CallStartEvent start = new P25CallStartEvent(mParentChannel, event,
                tracker.getRadioSystemKey(), tracker.getActivityCallToken());
            tracker.setCallStart(start);
            MyEventBus.getGlobalEventBus().post(start);
            if(mChannelActivityModel != null && mParentChannel.getDecodeConfiguration().getDecoderType() ==
                DecoderType.P25_CONVENTIONAL)
                mChannelActivityModel.p25ConventionalCall(mParentChannel, start, false);
        }

        return tracker;
    }

    /**
     * Removes the tracker from the correct channel grant map.
     * @param frequency for the map lookup
     * @param timeslot to identify the correct map.
     */
    private void removeTracker(long frequency, int timeslot)
    {
        P25TrafficChannelEventTracker previous = (timeslot == TimeslotMessage.TIMESLOT_2 ?
            mTS2ChannelGrantEventMap : mTS1ChannelGrantEventMap).remove(frequency);
        if(previous != null) previous.completeAttribution();
    }

    private void clearTrackers()
    {
        mTS1ChannelGrantEventMap.values().forEach(P25TrafficChannelEventTracker::completeAttribution);
        mTS2ChannelGrantEventMap.values().forEach(P25TrafficChannelEventTracker::completeAttribution);
        mTS1ChannelGrantEventMap.clear();
        mTS2ChannelGrantEventMap.clear();
    }

    /**
     * Processes a P25 Phase 2 channel update for any channel.  If the initial channel grant was not detected, invokes
     * the process channel grant method to auto-create the channel.
     *
     * For the update message, we normally only get the TO talkgroup value, so we'll do a comparison of the event using
     * just the TO identifier.
     *
     * @param channel where the activity is taking place.
     * @param serviceOptions for the call
     * @param ic identifier collection
     * @param macOpcode for the update message
     * @param timestamp of the message
     */
    public void processP2ChannelUpdate(APCO25Channel channel, ServiceOptions serviceOptions,
                                       IdentifierCollection ic, MacOpcode macOpcode, long timestamp)
    {
        if(resolveControlChannel(channel))
        {
            mLock.lock();

            try
            {
                boolean processing = mAllocatedTrafficChannelMap.containsKey(channel.getDownlinkFrequency());

                if(!processing)
                {
                    processP2ChannelGrant(channel, serviceOptions, ic, macOpcode, timestamp, true);
                }
                else
                {
                    P25TrafficChannelEventTracker tracker = getControlContinuationTracker(channel, timestamp);
                    boolean sameCall = tracker != null &&
                        tracker.isSameControlContinuationCheckingToOnly(ic, timestamp);
                    notifyActivityGrant(channel, ic, getEventType(macOpcode, serviceOptions, null), serviceOptions, timestamp,
                        sameCall);

                    if(sameCall && tracker.updateDurationControl(timestamp))
                    {
                        broadcast(tracker, timestamp);
                    }
                }
            }
            finally
            {
                mLock.unlock();
            }
        }
    }

    /**
     * Closes the call event for the specified channel frequency and timeslot.
     * @param frequency for the channel
     * @param timeslot for the channel.
     * @param timestamp for the final duration update for the event
     * @return true if the current tracked call event was ended
     */
    public boolean processTrafficCallEnd(long frequency, int timeslot, long timestamp)
    {
        return processTrafficCallEnd(frequency, timeslot, timestamp, true);
    }

    /** Lifecycle resets complete the same call without crediting their wall clock as an observed RF end. */
    public boolean processTrafficCallEnd(long frequency, int timeslot, long timestamp, boolean observedEnd)
    {
        boolean completed = false;

        mLock.lock();

        try
        {
            P25TrafficChannelEventTracker tracker = getTracker(frequency, timeslot);

            //If we have a tracker that we can mark complete, broadcast the updated tracker/event.
            if(tracker != null && tracker.completeTraffic(timestamp, observedEnd))
            {
                completed = true;
                broadcast(tracker, timestamp);
                P25EncryptionConfirmationTracker.complete(tracker.getEvent(), timestamp);
            }
        }
        finally
        {
            mLock.unlock();
        }

        return completed;
    }

    /**
     * Processes a traffic channel end push to talk event.  The PTT event is handled separately from the call end
     * method because there can be a timing issue between when the control channel issues the channel grant event and
     * when the traffic channel closes out traffic on the same channel, which can cause an event to be closed
     * prematurely.  This method checks to see if the call has been started before closing it out.
     * @param frequency for the channel
     * @param timeslot for the channel.
     * @param timestamp for the final duration update for the event
     * @return true if the current tracked call event was ended
     */
    public boolean processP2TrafficEndPushToTalk(long frequency, int timeslot, long timestamp)
    {
        boolean completed = false;

        mLock.lock();

        try
        {
            P25TrafficChannelEventTracker tracker = getTracker(frequency, timeslot);

            //If we have a tracker that is started that we can mark complete, broadcast the updated tracker/event.
            if(tracker != null && tracker.isStarted() && tracker.completeTraffic(timestamp))
            {
                completed = true;
                broadcast(tracker, timestamp);
                P25EncryptionConfirmationTracker.complete(tracker.getEvent(), timestamp);
            }
        }
        finally
        {
            mLock.unlock();
        }

        return completed;
    }

    /**
     * Updates an identifier and call duration for an ongoing call event on the frequency and timeslot.
     *
     * Note: if this manager does not have an existing call event for the frequency and timeslot, the update is ignored
     * because we don't have enough detail to create a call event.
     *
     * This is used primarily to add encryption, GPS, talker alias, etc. but can be used for any identifier update
     * where the update infers that a call event is ongoing.
     *
     * @param frequency for the call event
     * @param timeslot for the call event
     * @param identifier to update within the event.
     * @param timestamp for the update
     */
    public AudioActivityCallEvent processP2TrafficCurrentUser(long frequency, int timeslot, Identifier identifier,
                                                              long timestamp)
    {
        return processP2TrafficCurrentUser(frequency, timeslot, identifier, timestamp, null, null);
    }

    /** Optional addressed location metadata must match the selected call atomically and must not block reception. */
    public AudioActivityCallEvent processP2TrafficCurrentUser(long frequency, int timeslot, Identifier identifier,
                                                             long timestamp, RadioIdentifier expectedSource,
                                                             Identifier expectedGroup)
    {
        if(expectedSource != null || expectedGroup != null)
        {
            if(!mLock.tryLock()) return null;
        }
        else mLock.lock();

        try
        {
            P25TrafficChannelEventTracker tracker = getTrackerRemoveIfStale(frequency, timeslot, timestamp);
            if(tracker != null && timestamp < tracker.getEvent().getTimeStart()) return null;

            if(tracker != null && tracker.isComplete())
            {
                removeTracker(frequency, timeslot);
                tracker = null;
            }

            if(tracker != null)
            {
                var identifiers = tracker.getEvent().getIdentifierCollection();
                if(expectedSource != null && !radioMatches(expectedSource, identifiers.getFromIdentifier(),
                    tracker.getRadioSystemKey())) return null;
                if(expectedGroup != null && !talkgroupMatches(expectedGroup, identifiers.getToIdentifier())) return null;
                if(identifier instanceof EncryptionKeyIdentifier encryptionKeyIdentifier)
                {
                    P25EncryptionConfirmationTracker.observe(tracker.getEvent(), encryptionKeyIdentifier, timestamp);
                }

                tracker.addIdentifierIfMissing(identifier);
                tracker.updateDurationTraffic(timestamp);
                broadcast(tracker, timestamp);
            }
            return tracker != null ? tracker.audioCallEvent(timeslot) : null;
        }
        finally
        {
            mLock.unlock();
        }
    }

    /**
     * Process a TDMA data channel grant.
     * @param channel for data.
     * @param timestamp of the event
     */
    public void processP2DataChannel(APCO25Channel channel, long timestamp)
    {
        if(channel == null)
        {
            return;
        }

        long frequency = channel.getDownlinkFrequency();

        if(frequency <= 0)
        {
            return;
        }

        mLock.lock();

        try
        {
            for(int timeslot = TimeslotMessage.TIMESLOT_1; timeslot <= TimeslotMessage.TIMESLOT_2; timeslot++)
            {
                P25TrafficChannelEventTracker tracker = getTrackerRemoveIfStale(frequency, timeslot, timestamp);

                if(tracker != null && tracker.exceedsMaxTDMADataDuration())
                {
                    removeTracker(frequency, timeslot);
                    tracker = null;
                }

                if(tracker == null)
                {
                    P25ChannelGrantEvent event = P25ChannelGrantEvent.builder(DecodeEventType.DATA_CALL, timestamp,
                            new DataServiceOptions(0))
                        .channelDescriptor(channel.decorateAs(timeslot))
                        .details("TDMA PHASE 2 DATA CHANNEL ACTIVE")
                        .identifiers(new IdentifierCollection())
                        .timeslot(timeslot)
                        .build();
                    tracker = createTracker(event, frequency, timeslot);
                }

                tracker.updateDurationTraffic(timestamp);

                //Both slots share one carrier. Retry its allocation once, independently of slot notifications.
                if(timeslot == TimeslotMessage.TIMESLOT_1 && mGrantAllocationEnabled &&
                    !mAllocatedTrafficChannelMap.containsKey(frequency) && !mIgnoreDataCalls &&
                    getCurrentControlFrequency() != frequency)
                {
                    Channel trafficChannel = mAvailablePhase2TrafficChannelQueue.poll();

                    if(trafficChannel != null)
                    {
                        requestTrafficChannelStart(trafficChannel, channel, new IdentifierCollection(), timestamp);
                    }
                    else
                    {
                        tracker.setDetails(MAX_TRAFFIC_CHANNELS_EXCEEDED);
                    }
                }

                broadcast(tracker, timestamp);
            }
        }
        finally
        {
            mLock.unlock();
        }
    }

    /**
     * Starts a tracked event and updates the duration for a tracked event.
     *
     * @param frequency for the call event
     * @param timeslot for the call event
     * @param timestamp for the update
     */
    public AudioActivityCallEvent processP2TrafficVoice(long frequency, int timeslot, long timestamp)
    {
        if(frequency <= 0 || (timeslot != TimeslotMessage.TIMESLOT_1 && timeslot != TimeslotMessage.TIMESLOT_2)) return null;
        MyEventBus.getGlobalEventBus().post(
            new P25TrafficChannelConfirmationEvent(mParentChannel, frequency, timeslot, timestamp));
        mLock.lock();

        try
        {
            P25TrafficChannelEventTracker tracker = getTrackerRemoveIfStale(frequency, timeslot, timestamp);
            if(tracker != null && timestamp < tracker.getEvent().getTimeStart()) return null;

            if(tracker != null && tracker.isComplete())
            {
                removeTracker(frequency, timeslot);
                tracker = null;
            }

            if(tracker != null)
            {
                tracker.observeVoice();
                tracker.updateDurationTraffic(timestamp);
                broadcast(tracker, timestamp);
            }
            return tracker != null ? tracker.audioCallEvent(timeslot) : null;
        }
        finally
        {
            mLock.unlock();
        }
    }

    /** Admits one PTT under the same lock that selects its exact audio attribution. */
    public AudioActivityCallEvent processP2TrafficPushToTalk(long frequency, int timeslot,
        IChannelDescriptor channel, IdentifierCollection identifiers, PushToTalk ptt, long timestamp)
    {
        if(frequency <= 0 || (timeslot != TimeslotMessage.TIMESLOT_1 && timeslot != TimeslotMessage.TIMESLOT_2)) return null;
        MyEventBus.getGlobalEventBus().post(
            new P25TrafficChannelConfirmationEvent(mParentChannel, frequency, timeslot, timestamp));
        var selected = processP2TrafficCurrentUser(frequency, timeslot, channel,
            ptt.isEncrypted() ? VoiceServiceOptions.createEncrypted() : VoiceServiceOptions.createUnencrypted(),
            MacOpcode.PUSH_TO_TALK, identifiers, timestamp,
            ptt.isEncrypted() ? VoiceEncryptionDisplay.format(ptt.getEncryptionKey()) : null, ptt);
        return selected != null ? selected.attribution() : null;
    }

    public record TrafficCallSelection(IChannelDescriptor channel, AudioActivityCallEvent attribution) {}

    /**
     * Processes mac messaging that indicates a call on the current channel.  This update does not update the call
     * duration for the event but will create an event if one does not exist.  Updates to the call duration can only
     * occur
     * @param frequency of the current channel
     * @param timeslot of the current channel
     * @param serviceOptions for the call
     * @param ic for the call
     * @param timestamp for the message that is being processed
     * @return the exact accepted call binding and its known descriptor, or null for obsolete traffic
     */
    public TrafficCallSelection processP2TrafficCurrentUser(long frequency, int timeslot, IChannelDescriptor channelDescriptor,
                                                          ServiceOptions serviceOptions, MacOpcode macOpcode,
                                                          IdentifierCollection ic, long timestamp, String additionalDetails)
    {
        return processP2TrafficCurrentUser(frequency, timeslot, channelDescriptor, serviceOptions, macOpcode, ic,
            timestamp, additionalDetails, null);
    }

    private TrafficCallSelection processP2TrafficCurrentUser(long frequency, int timeslot,
        IChannelDescriptor channelDescriptor, ServiceOptions serviceOptions, MacOpcode macOpcode,
        IdentifierCollection ic, long timestamp, String additionalDetails, PushToTalk pushToTalk)
    {
        mLock.lock();

        try
        {
            P25TrafficChannelEventTracker tracker = getTrackerRemoveIfStale(frequency, timeslot, timestamp);
            if(tracker != null && timestamp < tracker.getEvent().getTimeStart()) return null;

            if(tracker != null && (tracker.isComplete() || (pushToTalk != null &&
                !tracker.acceptsPushToTalk(ic, pushToTalk.getEncryptionSyncParameters(), timestamp))))
            {
                // The next PTT establishes replacement, not the previous call's missing RF end time.
                if(tracker.completeTraffic(timestamp, false))
                {
                    broadcast(tracker, timestamp);
                    P25EncryptionConfirmationTracker.complete(tracker.getEvent(), timestamp);
                }
                removeTracker(frequency, timeslot);
                tracker = null;
            }

            if(tracker != null && tracker.isSameCallCheckingToAndFrom(ic, timestamp))
            {
                for(Identifier identifier: ic.getIdentifiers())
                {
                    tracker.addIdentifierIfMissing(identifier);
                }

                tracker.addDetailsIfMissing(additionalDetails);
                tracker.addChannelDescriptorIfMissing(channelDescriptor);
            }
            else
            {
                DecodeEventType eventType = getEventType(macOpcode, serviceOptions, null);
                P25ChannelGrantEvent callEvent = P25ChannelGrantEvent.builder(eventType, timestamp, serviceOptions)
                    .channelDescriptor(channelDescriptor)
                    .details(additionalDetails != null ? additionalDetails : "PHASE 2 CALL " +
                            (serviceOptions != null ? serviceOptions : ""))
                    .identifiers(ic)
                    .timeslot(timeslot)
                    .build();

                tracker = createTracker(callEvent, frequency, timeslot);
            }

            observeP2PushToTalk(tracker, macOpcode, ic, timestamp);
            if(pushToTalk != null)
            {
                tracker.observePushToTalk(pushToTalk.getEncryptionSyncParameters());
                tracker.updateDurationTraffic(timestamp);
            }
            broadcast(tracker, timestamp);
            return new TrafficCallSelection(tracker.getEvent().getChannelDescriptor(), tracker.audioCallEvent(timeslot));
        }
        finally
        {
            mLock.unlock();
        }
    }

    /**
     * TEMPORARY encryption-repeat diagnostic hook for a raw Phase 2 push-to-talk encryption identifier.
     */
    private static void observeP2PushToTalk(P25TrafficChannelEventTracker tracker, MacOpcode macOpcode,
                                            IdentifierCollection identifiers, long timestamp)
    {
        if(tracker != null && macOpcode == MacOpcode.PUSH_TO_TALK && identifiers != null &&
            identifiers.getEncryptionIdentifier() instanceof EncryptionKeyIdentifier encryptionKeyIdentifier)
        {
            P25EncryptionConfirmationTracker.observe(tracker.getEvent(), encryptionKeyIdentifier, timestamp);
        }
    }

    /**
     * Processes phase 2 channel grants to allocate traffic channels and track overall channel usage.  Generates and
     * tracks decode events for each new channel that is allocated.
     *
     * @param apco25Channel for the traffic channel
     * @param serviceOptions for the traffic channel - optional can be null
     * @param ic associated with the channel grant
     * @param macOpcode to identify the call type for the event description
     */
    public void processP2ChannelGrant(APCO25Channel apco25Channel, ServiceOptions serviceOptions,
                                      IdentifierCollection ic, MacOpcode macOpcode, long timestamp)
    {
        processP2ChannelGrant(apco25Channel, serviceOptions, ic, macOpcode, timestamp, false);
    }

    private void processP2ChannelGrant(APCO25Channel apco25Channel, ServiceOptions serviceOptions,
                                       IdentifierCollection ic, MacOpcode macOpcode, long timestamp,
                                       boolean controlContinuation)
    {
        mLock.lock();

        try
        {
            if(!resolveControlChannel(apco25Channel))
            {
                tallyUnresolvedGrant(ic, timestamp);
                return;
            }

            tallyResolvedGrant(ic, timestamp);

            DecodeEventType decodeEventType = getEventType(macOpcode, serviceOptions, null);
            boolean isDataChannelGrant = macOpcode.isDataChannelGrant();

            if(apco25Channel.isTDMAChannel())
            {
                if(apco25Channel.getTimeslotCount() == 2)
                {
                    //Data channels may be granted as a phase 2 channel grant but are still phase 1 channels
                    if(macOpcode.isDataChannelGrant())
                    {
                        APCO25Channel phase1Channel = convertPhase2ToPhase1(apco25Channel);
                        processPhase1ControlChannelGrant(phase1Channel, serviceOptions, ic, decodeEventType,
                                isDataChannelGrant, timestamp, controlContinuation);
                    }
                    else
                    {
                        processPhase2ChannelGrant(apco25Channel, serviceOptions, ic, decodeEventType,
                                isDataChannelGrant, timestamp, controlContinuation);
                    }
                }
                else
                {
                        mLog.warn("Cannot process TDMA channel grant - unrecognized timeslot count: {}",
                            apco25Channel.getTimeslotCount());
                }
            }
            else
            {
                processPhase1ControlChannelGrant(apco25Channel, serviceOptions, ic, decodeEventType, isDataChannelGrant,
                        timestamp, controlContinuation);
            }

        }
        finally
        {
            mLock.unlock();
        }
    }

    /**
     * Processes phase 1 channel grants directed by the control channel to allocate traffic channels and track overall
     * channel usage.  Generates and tracks decode events for each new channel that is allocated.
     *
     * @param apco25Channel for the granted traffic channel
     * @param serviceOptions for the granted traffic channel - optional can be null
     * @param ic associated with the channel grant
     * @param opcode to identify the call type for the event description
     */
    public void processP1ControlDirectedChannelGrant(APCO25Channel apco25Channel, ServiceOptions serviceOptions,
                                                     IdentifierCollection ic, Opcode opcode, long timestamp)
    {
        processP1ControlDirectedChannelGrant(apco25Channel, serviceOptions, ic, opcode, timestamp, false);
    }

    private void processP1ControlDirectedChannelGrant(APCO25Channel apco25Channel, ServiceOptions serviceOptions,
                                                      IdentifierCollection ic, Opcode opcode, long timestamp,
                                                      boolean controlContinuation)
    {
        mLock.lock();

        try
        {
            if(!resolveControlChannel(apco25Channel))
            {
                tallyUnresolvedGrant(ic, timestamp);
                return;
            }

            tallyResolvedGrant(ic, timestamp);

            DecodeEventType decodeEventType = getEventType(opcode, serviceOptions, null);
            boolean isDataChannelGrant = opcode != null && opcode.isDataChannelGrant();

            if(apco25Channel.isTDMAChannel())
            {
                processPhase2ChannelGrant(apco25Channel, serviceOptions, ic, decodeEventType,
                        isDataChannelGrant, timestamp, controlContinuation);
            }
            else
            {
                processPhase1ControlChannelGrant(apco25Channel, serviceOptions, ic, decodeEventType,
                        isDataChannelGrant, timestamp, controlContinuation);
            }
        }
        finally
        {
            mLock.unlock();
        }
    }

    /**
     * Process a Phase 1 HDU indicating a call start.
     *
     * @param frequency for the call event
     * @param talkgroup to update within the event.
     * @param eki for encryption settings.
     * @param timestamp for the update
     * @return exact selected call attribution, or null when the observation cannot bind a call
     */
    public AudioActivityCallEvent processP1TrafficCallStart(long frequency, Identifier<?> talkgroup, Identifier<?> radio,
                                          EncryptionKeyIdentifier eki, ServiceOptions serviceOptions,
                                          IChannelDescriptor channelDescriptor, long timestamp)
    {
        mLock.lock();

        try
        {
            P25TrafficChannelEventTracker tracker = getTracker(frequency, TimeslotMessage.TIMESLOT_1);
            if(tracker != null && timestamp < tracker.getEvent().getTimeStart()) return null;
            if(tracker != null && !tracker.isStarted())
            {
                MutableIdentifierCollection observed = new MutableIdentifierCollection();
                observed.update(talkgroup); observed.update(radio);
                if(!tracker.isSameCallCheckingToAndFrom(observed, timestamp)) return null;
            }

            //If the tracker is already started, it was for another call.  Close it and recreate the event.
            if(tracker != null && tracker.isStarted())
            {
                P25EncryptionConfirmationTracker.complete(tracker.getEvent(), timestamp);
                removeTracker(frequency, TimeslotMessage.TIMESLOT_1);
                tracker = null;
            }

            if(tracker != null)
            {
                tracker.addIdentifierIfMissing(talkgroup);
            }
            else
            {
                DecodeEventType decodeEventType = getDecodeEventType(talkgroup, eki);
                MutableIdentifierCollection mic = new MutableIdentifierCollection();
                mic.update(talkgroup);
                mic.update(radio);
                mic.update(eki);

                //Create a new event for the current call.
                P25ChannelGrantEvent callEvent = P25ChannelGrantEvent.builder(decodeEventType, timestamp, serviceOptions)
                        .channelDescriptor(channelDescriptor)
                        .details(PHASE_1_CALL_DETAILS + (serviceOptions != null ? serviceOptions : ""))
                        .identifiers(mic)
                        .build();

                tracker = createTracker(callEvent, frequency, TimeslotMessage.TIMESLOT_1);
            }

            tracker.updateDurationTraffic(timestamp);
            P25EncryptionConfirmationTracker.observe(tracker.getEvent(), eki, timestamp);
            broadcast(tracker, timestamp);
            return tracker != null ? tracker.audioCallEvent(0) : null;
        }
        finally
        {
            mLock.unlock();
        }
    }

    /**
     * Determines the HDU message call decode event type from the talkgroup identifier and encryption key
     * @param talkgroup to inspect
     * @param eki to inspect
     * @return decode event type.
     */
    private static DecodeEventType getDecodeEventType(Identifier talkgroup, EncryptionKeyIdentifier eki)
    {
        DecodeEventType decodeEventType = null;

        if(talkgroup instanceof PatchGroupIdentifier)
        {
            decodeEventType = eki.isEncrypted() ? DecodeEventType.CALL_PATCH_GROUP_ENCRYPTED : DecodeEventType.CALL_PATCH_GROUP;
        }
        else if(talkgroup instanceof TalkgroupIdentifier ti && ti.getValue() == 0) //Unit-to-Unit private call
        {
            decodeEventType = eki.isEncrypted() ? DecodeEventType.CALL_UNIT_TO_UNIT_ENCRYPTED : DecodeEventType.CALL_UNIT_TO_UNIT;
        }
        else
        {
            decodeEventType = eki.isEncrypted() ? DecodeEventType.CALL_GROUP_ENCRYPTED : DecodeEventType.CALL_GROUP;
        }
        return decodeEventType;
    }

    /**
     * Updates an identifier for an ongoing call event on the frequency and updates the event duration timestamp.
     *
     * Note: if this manager does not have an existing call event for the frequency, the update is ignored
     * because we don't have enough detail to create a call event.
     *
     * This is used primarily to add encryption, GPS, talker alias, etc. but can be used for any identifier update.
     *
     * @param frequency for the call event
     * @param identifier to update within the event.
     * @param timestamp for the update
     */
    public AudioActivityCallEvent processP1TrafficCurrentUser(long frequency, Identifier identifier, long timestamp)
    {
        return processP1TrafficCurrentUser(frequency, identifier, timestamp, null, timestamp);
    }

    /** Applies source-less metadata only to the exact current user that supplied its fragments. */
    public AudioActivityCallEvent processP1TrafficCurrentUser(long frequency, Identifier identifier, long timestamp,
                                                            RadioIdentifier expectedSource, long firstFragmentTimestampMs)
    {
        mLock.lock();

        try
        {
            P25TrafficChannelEventTracker tracker = getTracker(frequency, TimeslotMessage.TIMESLOT_1);
            if(tracker != null && timestamp < tracker.getEvent().getTimeStart()) return null;

            if(tracker != null && tracker.isComplete())
            {
                removeTracker(frequency, TimeslotMessage.TIMESLOT_1);
                tracker = null;
            }

            if(tracker != null)
            {
                if(expectedSource != null)
                {
                    if(tracker.getEvent().getTimeStart() > firstFragmentTimestampMs) return null;
                    var expected = ResolvedRadioIdentity.from(expectedSource);
                    var accepted = tracker.getEvent().getIdentifierCollection().getFromIdentifier() instanceof RadioIdentifier radio ?
                        ResolvedRadioIdentity.from(radio) : null;
                    if(expected == null || accepted == null || !expected.matchesWithinScope(accepted)) return null;
                }
                tracker.addIdentifierIfMissing(identifier);

                //Add the encryption key to the call event details.
                if(identifier instanceof EncryptionKeyIdentifier eki && eki.isEncrypted())
                {
                    P25EncryptionConfirmationTracker.observe(tracker.getEvent(), eki, timestamp);
                    tracker.addDetailsIfMissing(VoiceEncryptionDisplay.format(eki));
                }

                tracker.updateDurationTraffic(timestamp);
                broadcast(tracker, timestamp);
            }
            return tracker != null ? tracker.audioCallEvent(0) : null;
        }
        finally
        {
            mLock.unlock();
        }
    }

    /**
     * Recovers identifiers carried by a valid P25 call-ending frame.  The ending frame can supply a source, target,
     * or NAC that was missed at call start, but it must not change established call metadata or attach to a newer
     * call that has already started on the same resource.
     *
     * <p>This method only operates on an existing, active traffic tracker.  It never creates or replaces a tracker.
     * Returned identifiers are safe for the decoder state to apply to its audio metadata collection: an identifier
     * is returned when the corresponding semantic source/target slot or exact NAC slot was empty and has been filled,
     * or when the tracked slot already contains that exact identifier.</p>
     *
     * @param frequency traffic-channel frequency
     * @param timeslot traffic-channel timeslot
     * @param protocol APCO25 or APCO25_PHASE2
     * @param identifiers end-frame identifiers to consider
     * @param timestamp end-frame timestamp
     * @return identifiers that are compatible with the existing tracked call
     */
    public List<Identifier> recoverP25TrafficEndFrameIdentifiers(long frequency, int timeslot, Protocol protocol,
                                                                  List<Identifier> identifiers, long timestamp)
    {
        if((protocol != Protocol.APCO25 && protocol != Protocol.APCO25_PHASE2) ||
            identifiers == null || identifiers.isEmpty())
        {
            return Collections.emptyList();
        }

        mLock.lock();

        try
        {
            P25TrafficChannelEventTracker tracker = getTracker(frequency, timeslot);

            if(tracker == null || !tracker.isStarted() || tracker.isComplete() ||
                timestamp < tracker.getEvent().getTimeStart())
            {
                return Collections.emptyList();
            }

            IdentifierCollection existingIdentifiers = tracker.getEvent().getIdentifierCollection();
            MutableIdentifierCollection tracked = new MutableIdentifierCollection(existingIdentifiers.getIdentifiers(),
                existingIdentifiers.getTimeslot());
            List<Identifier> accepted = new ArrayList<>();
            boolean changed = false;

            for(Identifier identifier: identifiers)
            {
                if(!isEligibleP25EndFrameIdentifier(protocol, identifier))
                {
                    continue;
                }

                Identifier trackedExisting = getP25EndFrameSlot(tracked, identifier);
                if(trackedExisting != null && !(identifier.getIdentifierClass() == IdentifierClass.USER ?
                    tracker.matchesCallIdentifier(trackedExisting, identifier) : trackedExisting.equals(identifier)))
                    return Collections.emptyList();

                if(trackedExisting == null)
                {
                    tracked.update(identifier);
                    changed = true;
                }

                accepted.add(identifier);
            }

            if(changed)
            {
                tracker.getEvent().setIdentifierCollection(tracked);
                broadcast(tracker, timestamp);
            }

            return accepted.isEmpty() ? Collections.emptyList() : List.copyOf(accepted);
        }
        finally
        {
            mLock.unlock();
        }
    }

    private static boolean isEligibleP25EndFrameIdentifier(Protocol protocol, Identifier identifier)
    {
        if(identifier == null || !identifier.isValid())
        {
            return false;
        }

        if(identifier.getIdentifierClass() == IdentifierClass.NETWORK &&
            identifier.getForm() == Form.NETWORK_ACCESS_CODE && identifier.getRole() == Role.BROADCAST)
        {
            return true;
        }

        if(identifier.getIdentifierClass() != IdentifierClass.USER)
        {
            return false;
        }

        boolean expectedRole = (identifier.getRole() == Role.FROM && identifier.getForm() == Form.RADIO) ||
            (identifier.getRole() == Role.TO && (identifier.getForm() == Form.TALKGROUP ||
                identifier.getForm() == Form.PATCH_GROUP || identifier.getForm() == Form.RADIO));

        return expectedRole && TrunkedIdentityEligibility.isEligibleDecodedIdentifier(protocol,
            TrunkedIdentityDomain.STANDARD, identifier);
    }

    private static Identifier getP25EndFrameSlot(IdentifierCollection identifiers, Identifier candidate)
    {
        if(candidate.getIdentifierClass() == IdentifierClass.USER)
        {
            return candidate.getRole() == Role.FROM ? identifiers.getIdentifier(IdentifierClass.USER, Form.RADIO,
                Role.FROM) : identifiers.getToIdentifier();
        }

        return identifiers.getIdentifier(candidate.getIdentifierClass(), candidate.getForm(), candidate.getRole());
    }

    /**
     * Marks valid LDU1 voice activity on the existing accepted call. Current-user LC admits identity separately;
     * a decoder's cached users cannot create or reattribute a call here.
     *
     * @param frequency for the call event
     * @param timestamp for the update
     * @return exact selected call attribution, or null when the observation cannot bind a call
     */
    public AudioActivityCallEvent processP1TrafficVoice(long frequency, long timestamp)
    {
        MyEventBus.getGlobalEventBus().post(
            new P25TrafficChannelConfirmationEvent(mParentChannel, frequency, TimeslotMessage.TIMESLOT_1, timestamp));
        mLock.lock();

        try
        {
            P25TrafficChannelEventTracker tracker = getTrackerRemoveIfStale(frequency, TimeslotMessage.TIMESLOT_1,
                timestamp);
            if(tracker == null || tracker.isComplete() || timestamp < tracker.getEvent().getTimeStart()) return null;
            tracker.updateDurationTraffic(timestamp);
            broadcast(tracker, timestamp);
            return tracker.audioCallEvent(0);
        }
        finally
        {
            mLock.unlock();
        }
    }

    /**
     * Processes traffic channel announced current user information.
     * @param frequency of the traffic channel
     * @param channelDescriptor for the traffic channel
     * @param decodeEventType to use if the call event is not currently tracked
     * @param serviceOptions for the call
     * @param ic identifiers for the call
     * @param timestamp for the message that is being processed
     * @return exact selected call attribution, or null for a stale observation
     */
    public AudioActivityCallEvent processP1TrafficCurrentUser(long frequency, IChannelDescriptor channelDescriptor,
                                            DecodeEventType decodeEventType, ServiceOptions serviceOptions,
                                            IdentifierCollection ic, long timestamp, String additionalDetails)
    {
        mLock.lock();

        try
        {
            P25TrafficChannelEventTracker tracker = getTracker(frequency, TimeslotMessage.TIMESLOT_1);
            if(tracker != null && timestamp < tracker.getEvent().getTimeStart()) return null;

            if(tracker != null && tracker.isComplete())
            {
                removeTracker(frequency, TimeslotMessage.TIMESLOT_1);
                tracker = null;
            }

            if(tracker != null && tracker.isSameCallCheckingToAndFrom(ic, timestamp))
            {
                for(Identifier identifier: ic.getIdentifiers())
                {
                    tracker.addIdentifierIfMissing(identifier);
                }

                tracker.updateDurationTraffic(timestamp);
                tracker.addDetailsIfMissing(additionalDetails);
                broadcast(tracker, timestamp);
                return tracker.audioCallEvent(0);
            }

            //Create a new event for the current call.
            P25ChannelGrantEvent callEvent = P25ChannelGrantEvent.builder(decodeEventType, timestamp, serviceOptions)
                    .channelDescriptor(channelDescriptor)
                    .details(additionalDetails != null ? additionalDetails : PHASE_1_CALL_DETAILS +
                            (serviceOptions != null ? serviceOptions : ""))
                    .identifiers(ic)
                    .build();

            tracker = createTracker(callEvent, frequency, TimeslotMessage.TIMESLOT_1);
            broadcast(tracker, timestamp);
            return tracker != null ? tracker.audioCallEvent(0) : null;
        }
        finally
        {
            mLock.unlock();
        }
    }

    /**
     * Processes a P25 Phase 1 control channel announced update to an allocated traffic channel.  If the initial traffic
     * channel grant was not detected, invokes the process channel grant method to auto-create the channel.
     *
     * From the update message we only get the TO talkgroup value, so we'll do a tracked event comparison using only
     * the TO identifier to determine if the update refers to the currently tracked event or if the update is for a
     * new and different event.
     *
     * @param channel where the activity is taking place.
     * @param serviceOptions for the call
     * @param ic identifier collection
     * @param opcode for the update message
     * @param timestamp of the message
     */
    public void processP1ControlAnnouncedTrafficUpdate(APCO25Channel channel, ServiceOptions serviceOptions,
                                                       IdentifierCollection ic, Opcode opcode, long timestamp)
    {
        mLock.lock();

        try
        {
            P25TrafficChannelEventTracker tracker = getControlContinuationTracker(channel, timestamp);

            //If we have a tracked event, update it.  Otherwise, make sure we have the traffic channel allocated
            if(tracker != null && tracker.isSameControlContinuationCheckingToOnly(ic, timestamp))
            {
                notifyActivityGrant(channel, ic, getEventType(opcode, serviceOptions, null), serviceOptions, timestamp, true);

                //Only rebroadcast the tracked event if the timestamp was updated from this control channel timestamp
                //Once the traffic channel takes over updating the tracked event time/duration, further control channel
                // updates are ignored.
                if(tracker.updateDurationControl(timestamp))
                {
                    broadcast(tracker, timestamp);
                }
            }
            else
            {
                //Remove the existing call tracker because it's a different call now
                removeTracker(channel.getDownlinkFrequency(), channel.getTimeslot());
                processP1ControlDirectedChannelGrant(channel, serviceOptions, ic, opcode, timestamp, true);
            }
        }
        finally
        {
            mLock.unlock();
        }
    }

    /**
     * Marks the tracked traffic channel event as complete but does not remove the event from the tracker map so
     * that we can continue to track the event for the traffic channel.
     * @param frequency for the channel
     * @return true if the tracked call event was marked as complete.
     */
    public boolean processP1TrafficCallEnd(long frequency, long timestamp)
    {
        boolean completed = false;

        mLock.lock();

        try
        {
            P25TrafficChannelEventTracker tracker = getTracker(frequency, TimeslotMessage.TIMESLOT_1);

            //If we have a tracker that we can mark complete, broadcast the updated tracker/event.
            if(tracker != null && tracker.isStarted() && tracker.completeTraffic(timestamp))
            {
                completed = true;
                broadcast(tracker, timestamp);
                P25EncryptionConfirmationTracker.complete(tracker.getEvent(), timestamp);
            }
        }
        finally
        {
            mLock.unlock();
        }

        return completed;
    }

    private void notifyActivityGrant(APCO25Channel channel, IdentifierCollection identifiers, DecodeEventType eventType,
                                     ServiceOptions serviceOptions, long timestamp, boolean continuation)
    {
        if(channel != null)
        {
            MyEventBus.getGlobalEventBus().post(new P25GrantObservationEvent(mParentChannel, channel, identifiers,
                eventType, P25CallStartEvent.encryptionState(eventType, serviceOptions, identifiers),
                timestamp, continuation, isConfirmedBand(channel)));
        }

        if(mChannelActivityModel != null && channel != null)
        {
            Channel trafficChannel = mAllocatedTrafficChannelMap.get(channel.getDownlinkFrequency());
            mChannelActivityModel.p25TrafficGrant(mParentChannel, trafficChannel, channel,
                identifiers, eventType, continuation ? 0 : timestamp, timestamp);
        }
    }

    private boolean isConfirmedBand(APCO25Channel channel)
    {
        if(channel == null || channel.getValue() == null)
        {
            return false;
        }

        IFrequencyBand band = getEffectiveFrequencyBands().get(channel.getValue().getDownlinkBandIdentifier());
        return band != null && channel.getDownlinkFrequency() > 0 &&
            band.getDownlinkFrequency(channel.getValue().getDownlinkChannelNumber()) == channel.getDownlinkFrequency();
    }

    private void notifyActivityCallFacts(P25TrafficChannelEventTracker tracker, long observedAt)
    {
        P25ChannelGrantEvent event = tracker != null ? tracker.getEvent() : null;
        IdentifierCollection identifiers = event != null ? event.getIdentifierCollection() : null;

        if(mChannelActivityModel != null && event != null &&
            event.getChannelDescriptor() instanceof APCO25Channel channel && identifiers != null)
        {
            Channel trafficChannel = mAllocatedTrafficChannelMap.get(channel.getDownlinkFrequency());
            mChannelActivityModel.trunkedTrafficEvent(mParentChannel, trafficChannel, channel,
                channel.isTDMAChannel() ? channel.getTimeslot() : null,
                identifiers, event.getEventType(), 0, event.getTimeStart(), observedAt);
        }
    }

    /**
     * Allocates a host mirror only after the sender confirms that its physical traffic chain started. Remote control
     * grants remain visible to activity tracking but never allocate from this host pool.
     */
    public RemoteTrafficOpenResult acceptRemoteTrafficOpen(P25RemoteTrafficOpen open)
    {
        if(open == null || open.control() || mGrantAllocationEnabled ||
            !Objects.equals(mParentChannel.getConfigurationId(), open.parentConfigurationId()) ||
            !(mParentChannel.getSourceConfiguration() instanceof SourceConfigRemote parentSource) ||
            !Objects.equals(parentSource.getFeedId(), open.feedId()))
        {
            return RemoteTrafficOpenResult.REJECTED;
        }

        mLock.lock();

        try
        {
            RemoteTrafficAllocation existing = mRemoteTrafficAllocations.get(open.streamId());

            if(existing != null)
            {
                return existing.generation() == open.generation() && existing.frequency() == open.frequency() &&
                    existing.phase() == open.phase() ? RemoteTrafficOpenResult.ALREADY_OPEN :
                        RemoteTrafficOpenResult.REJECTED;
            }

            Long lastGeneration = mRemoteTrafficGenerations.get(open.streamId());

            if(lastGeneration != null && open.generation() <= lastGeneration)
            {
                return RemoteTrafficOpenResult.REJECTED;
            }

            if(mAllocatedTrafficChannelMap.containsKey(open.frequency()))
            {
                return RemoteTrafficOpenResult.REJECTED;
            }

            Channel trafficChannel = (open.phase() == P25RemotePhase.PHASE_1 ?
                mAvailablePhase1TrafficChannelQueue : mAvailablePhase2TrafficChannelQueue).poll();

            if(trafficChannel == null)
            {
                return RemoteTrafficOpenResult.REJECTED;
            }

            syncTrafficChannelIdentity(trafficChannel);
            SourceConfigRemote trafficSource = new SourceConfigRemote();
            trafficSource.setSenderId(parentSource.getSenderId());
            trafficSource.setFeedId(parentSource.getFeedId());
            trafficSource.setFrequency(open.frequency());
            trafficChannel.setSourceConfiguration(trafficSource);

            ScrambleParameters scrambleParameters = null;

            if(open.phase() == P25RemotePhase.PHASE_2 &&
                trafficChannel.getDecodeConfiguration() instanceof DecodeConfigP25Phase2 phase2)
            {
                scrambleParameters = new ScrambleParameters(open.wacn(), open.systemId(), open.nac());
                phase2.setScrambleParameters(scrambleParameters.copy());
            }

            mAllocatedTrafficChannelMap.put(open.frequency(), trafficChannel);
            mRemoteTrafficAllocations.put(open.streamId(),
                new RemoteTrafficAllocation(open.generation(), open.frequency(), open.phase(), trafficChannel));
            mRemoteTrafficGenerations.record(open.streamId(), open.generation());

            ChannelStartProcessingRequest request = new ChannelStartProcessingRequest(trafficChannel,
                new P25RemoteChannelDescriptor(open.frequency(), open.phase()),
                getRemoteGrantIdentifiers(open), this);
            request.setRemoteTrafficOpen(open);
            request.addPreloadDataContent(new P25FrequencyBandPreloadDataContent(getEffectiveFrequencyBands().values()));

            if(open.phase() == P25RemotePhase.PHASE_1)
            {
                request.addPreloadDataContent(new P25P1NACPreloadDataContent(open.nac()));
            }
            else if(scrambleParameters != null)
            {
                request.addPreloadDataContent(new P25P2ScrambleParametersPreloadData(scrambleParameters.copy()));
            }

            if(getInterModuleEventBus() == null)
            {
                removeRemoteAllocation(trafficChannel);
                mAllocatedTrafficChannelMap.remove(open.frequency());
                returnTrafficChannelToPool(trafficChannel);
                return RemoteTrafficOpenResult.REJECTED;
            }

            getInterModuleEventBus().post(request);
            RemoteTrafficAllocation started = mRemoteTrafficAllocations.get(open.streamId());
            return started != null && started.generation() == open.generation() ?
                RemoteTrafficOpenResult.STARTING : RemoteTrafficOpenResult.REJECTED;
        }
        finally
        {
            mLock.unlock();
        }
    }

    /**
     * Seeds the remote traffic mirror from the grant already decoded on this host. The sender OPEN remains the sole
     * allocation authority; this only preserves the talkgroup/radio context that a normal local allocation passes to
     * its traffic chain. A Phase 2 OPEN represents both timeslots, so prefer the most recently started active grant
     * when both slots are present. The other slot continues to receive its identifiers from traffic signalling.
     */
    private IdentifierCollection getRemoteGrantIdentifiers(P25RemoteTrafficOpen open)
    {
        P25TrafficChannelEventTracker tracker = mTS1ChannelGrantEventMap.get(open.frequency());

        if(open.phase() == P25RemotePhase.PHASE_2)
        {
            P25TrafficChannelEventTracker timeslot2 = mTS2ChannelGrantEventMap.get(open.frequency());

            if(tracker == null || tracker.isComplete() || timeslot2 != null && !timeslot2.isComplete() &&
                timeslot2.getEvent().getTimeStart() > tracker.getEvent().getTimeStart())
            {
                tracker = timeslot2;
            }
        }

        IdentifierCollection tracked = tracker != null && !tracker.isComplete() ?
            tracker.getEvent().getIdentifierCollection() : null;

        if(tracked == null)
        {
            return new IdentifierCollection();
        }

        IdentifierCollection copy = new IdentifierCollection(tracked.getIdentifiers());
        copy.setTimeslot(tracked.getTimeslot());
        return copy;
    }

    /** Stops only the exact active generation; stale CLOSE frames cannot tear down a replacement stream. */
    public boolean acceptRemoteTrafficClose(String streamId, long generation)
    {
        Channel channel = null;
        mLock.lock();

        try
        {
            RemoteTrafficAllocation allocation = mRemoteTrafficAllocations.get(streamId);

            if(allocation != null && allocation.generation() == generation)
            {
                channel = allocation.channel();
            }
        }
        finally
        {
            mLock.unlock();
        }

        if(channel != null)
        {
            broadcast(new ChannelEvent(channel, Event.REQUEST_DISABLE));
            return true;
        }

        return false;
    }

    private void removeRemoteAllocation(Channel channel)
    {
        mRemoteTrafficAllocations.entrySet().removeIf(entry -> entry.getValue().channel() == channel);
    }

    /**
     * Sends a channel start request to the ChannelProcessingManager.
     *
     * Note: this method is not thread safe and the calling method must protect access using mLock.
     *
     * @param trafficChannel to use for the traffic channel
     * @param apco25Channel that describes the traffic channel downlink frequency
     * @param identifierCollection containing identifiers for the call
     * @param timestamp of the request event
     */
    private CallOutcome requestTrafficChannelStart(Channel trafficChannel, APCO25Channel apco25Channel,
                                                   IdentifierCollection identifierCollection, long timestamp)
    {
        if(P25FrequencyBandValidator.isResolvedChannel(apco25Channel) && getInterModuleEventBus() != null)
        {
            P25P1NACPreloadDataContent nacPreloadData = null;

            if(trafficChannel.getDecodeConfiguration() instanceof DecodeConfigP25Phase1)
            {
                Identifier nacIdentifier = identifierCollection.getIdentifier(IdentifierClass.NETWORK,
                    Form.NETWORK_ACCESS_CODE, Role.BROADCAST);
                Object nacValue = nacIdentifier != null ? nacIdentifier.getValue() : null;

                if(!(nacValue instanceof Number number) ||
                    !P25P1NACPreloadDataContent.isConcreteNAC(number.intValue()))
                {
                    mLog.warn("P25 Phase 1 traffic channel rejected - control grant has no concrete NAC for channel:{}",
                        apco25Channel);
                    returnTrafficChannelToPool(trafficChannel);
                    return CallOutcome.NO_SOURCE;
                }

                nacPreloadData = new P25P1NACPreloadDataContent(number.intValue());
            }

            syncTrafficChannelIdentity(trafficChannel);

            if(mParentChannel.getSourceConfiguration() instanceof SourceConfigTunerMultipleFrequency parentMulti &&
                parentMulti.hasFrequencyEnvelope())
            {
                long downlink = apco25Channel.getDownlinkFrequency();
                if(downlink < parentMulti.getMinimumFrequency() || downlink > parentMulti.getMaximumFrequency())
                {
                    mLog.warn("P25 traffic channel rejected - downlink {} Hz is outside site envelope [{} - {}] Hz channel:{} {}",
                        downlink, parentMulti.getMinimumFrequency(), parentMulti.getMaximumFrequency(), apco25Channel,
                        describeFrequencyResolution(apco25Channel));
                    returnTrafficChannelToPool(trafficChannel);
                    return CallOutcome.NO_SOURCE;
                }

                SourceConfigTunerMultipleFrequency sourceConfig = new SourceConfigTunerMultipleFrequency();
                sourceConfig.addFrequency(downlink);
                sourceConfig.setPreferredFrequency(downlink);
                sourceConfig.setPreferredTuner(parentMulti.getPreferredTuner());
                sourceConfig.setMinimumFrequency(parentMulti.getMinimumFrequency());
                sourceConfig.setMaximumFrequency(parentMulti.getMaximumFrequency());
                trafficChannel.setSourceConfiguration(sourceConfig);
            }
            else
            {
                SourceConfigTuner sourceConfig = new SourceConfigTuner();
                sourceConfig.setFrequency(apco25Channel.getDownlinkFrequency());

                if(mParentChannel.getSourceConfiguration() instanceof SourceConfigTuner parentConfigTuner)
                {
                    sourceConfig.setPreferredTuner(parentConfigTuner.getPreferredTuner());
                }
                else if(mParentChannel.getSourceConfiguration() instanceof SourceConfigTunerMultipleFrequency parentMulti)
                {
                    sourceConfig.setPreferredTuner(parentMulti.getPreferredTuner());
                }

                trafficChannel.setSourceConfiguration(sourceConfig);
            }

            //If this is a phase2 request and we have scramble/randomizer parameters, set them
            if(mPhase2ScrambleParameters != null && trafficChannel.getDecodeConfiguration() instanceof DecodeConfigP25Phase2 p2)
            {
                p2.setScrambleParameters(mPhase2ScrambleParameters.copy());
            }

            mAllocatedTrafficChannelMap.put(apco25Channel.getDownlinkFrequency(), trafficChannel);

            ChannelStartProcessingRequest startChannelRequest = new ChannelStartProcessingRequest(trafficChannel,
                    apco25Channel, identifierCollection, this);
            startChannelRequest.addPreloadDataContent(new PatchGroupPreLoadDataContent(identifierCollection, timestamp));
            startChannelRequest.addPreloadDataContent(
                new P25FrequencyBandPreloadDataContent(getEffectiveFrequencyBands().values()));

            if(nacPreloadData != null)
            {
                startChannelRequest.addPreloadDataContent(nacPreloadData);
            }

            getInterModuleEventBus().post(startChannelRequest);
            return CallOutcome.RECORDED;
        }
        else
        {
            returnTrafficChannelToPool(trafficChannel);
            return P25FrequencyBandValidator.isResolvedChannel(apco25Channel) ? CallOutcome.NO_SOURCE :
                CallOutcome.NO_FREQUENCY;
        }
    }

    /**
     * Returns an unstarted traffic channel to its owning pool.
     */
    private void returnTrafficChannelToPool(Channel trafficChannel)
    {
        if(mManagedPhase1TrafficChannels != null && mManagedPhase1TrafficChannels.contains(trafficChannel))
        {
            mAvailablePhase1TrafficChannelQueue.add(trafficChannel);
        }
        else if(mManagedPhase2TrafficChannels != null && mManagedPhase2TrafficChannels.contains(trafficChannel))
        {
            mAvailablePhase2TrafficChannelQueue.add(trafficChannel);
        }
    }

    private String describeFrequencyResolution(APCO25Channel apco25Channel)
    {
        P25Channel channel = apco25Channel.getValue();
        StringBuilder sb = new StringBuilder();
        sb.append("[downlinkBand=").append(channel.getDownlinkBandIdentifier());
        sb.append(" downlinkChannel=").append(channel.getDownlinkChannelNumber());
        appendBandDetails(sb, "downlink", channel.getFrequencyBand());

        if(channel instanceof P25ExplicitChannel explicit)
        {
            sb.append(" uplinkBand=").append(explicit.getUplinkBandIdentifier());
            sb.append(" uplinkChannel=").append(explicit.getUplinkChannelNumber());
        }

        sb.append("]");
        return sb.toString();
    }

    private void appendBandDetails(StringBuilder sb, String label, IFrequencyBand band)
    {
        if(band == null)
        {
            sb.append(" ").append(label).append("BandClass=null");
            return;
        }

        sb.append(" ").append(label).append("BandClass=").append(band.getClass().getSimpleName());
        sb.append(" ").append(label).append("BandId=").append(band.getIdentifier());
        sb.append(" ").append(label).append("Base=").append(band.getBaseFrequency());
        sb.append(" ").append(label).append("Spacing=").append(band.getChannelSpacing());
        sb.append(" ").append(label).append("Bandwidth=").append(band.getBandwidth());
        sb.append(" ").append(label).append("Slots=").append(band.getTimeslotCount());
        sb.append(" ").append(label).append("BandHash=").append(System.identityHashCode(band));
    }

    /**
     * Processes Phase 1 control-only channel grants to allocate traffic channels and track overall channel usage.
     * Generates a tracked decode event for each new channel that is allocated.
     *
     * Note: this method is not thread safe and the calling method must protect access using mLock.
     *
     * @param apco25Channel for the traffic channel
     * @param serviceOptions for the traffic channel - optional can be null
     * @param ic associated with the channel grant
     * @param decodeEventType to use
     * @param isDataChannelGrant indicator if this is a data channel grant
     * @param timestamp for the grant event.
     */
    private void processPhase1ControlChannelGrant(APCO25Channel apco25Channel, ServiceOptions serviceOptions,
                                                  IdentifierCollection ic, DecodeEventType decodeEventType,
                                                  boolean isDataChannelGrant, long timestamp,
                                                  boolean controlContinuation)
    {
        long frequency = apco25Channel.getDownlinkFrequency();
        P25TrafficChannelEventTracker tracker = controlContinuation ?
            getControlContinuationTracker(frequency, TimeslotMessage.TIMESLOT_1, timestamp) :
            getTrackerRemoveIfStale(frequency, TimeslotMessage.TIMESLOT_1, timestamp);
        Identifier from = ic.getFromIdentifier();
        boolean sameCall = tracker != null && (controlContinuation ?
            tracker.isSameControlContinuationCheckingToOnly(ic, timestamp) :
            tracker.isSameCallCheckingToOnly(ic, timestamp));
        boolean differentTalker = sameCall && from != null && tracker.isDifferentTalker(from);
        notifyActivityGrant(apco25Channel, ic, decodeEventType, serviceOptions, timestamp, sameCall && !differentTalker);

        if(sameCall)
        {
            if(differentTalker)
            {
                P25ChannelGrantEvent event = P25ChannelGrantEvent.builder(decodeEventType, timestamp, serviceOptions)
                    .channelDescriptor(apco25Channel)
                    .details("CONTINUE - PHASE 1 CHANNEL GRANT " + (serviceOptions != null ? serviceOptions : ""))
                    .identifiers(ic)
                    .build();

                tracker = createTracker(event, frequency, TimeslotMessage.TIMESLOT_1);
            }

            //The tracked event can have an empty FROM identifier at start of call ... update here
            tracker.addIdentifierIfMissing(from);

            //update the ending timestamp so that the duration value is correctly calculated
            tracker.updateDurationControl(timestamp);

            boolean needsAllocation = !mAllocatedTrafficChannelMap.containsKey(frequency);
            boolean skipEncryptedAllocation = needsAllocation &&
                shouldIgnoreEncryptedVoiceCall(serviceOptions, decodeEventType);

            if(skipEncryptedAllocation &&
                !PHASE_1_ENCRYPTED_CALL_IGNORED.equals(tracker.getEvent().getDetails()))
            {
                tracker.setDetails(PHASE_1_ENCRYPTED_CALL_IGNORED);
            }

            tallyNotAllocated(tracker, needsAllocation, skipEncryptedAllocation,
                shouldIgnoreDataCall(isDataChannelGrant, decodeEventType));
            broadcast(tracker, timestamp);

            //Even though we have a tracked event, the initial channel grant may have been rejected.  Check to see if there
            //is a traffic channel allocated.  If not, allocate one and update the event description.
            if(mGrantAllocationEnabled && needsAllocation && !skipEncryptedAllocation &&
                !shouldIgnoreDataCall(isDataChannelGrant, decodeEventType))
            {
                Channel trafficChannel = mAvailablePhase1TrafficChannelQueue.poll();

                if(trafficChannel != null)
                {
                    if(isDataChannelGrant)
                    {
                        tracker.setDetails("PHASE 1 DATA CHANNEL GRANT " + (serviceOptions != null ? serviceOptions : ""));
                    }
                    else
                    {
                        tracker.setDetails("PHASE 1 CHANNEL GRANT " + (serviceOptions != null ? serviceOptions : ""));
                    }
                    tracker.addChannelDescriptorIfMissing(apco25Channel);
                    broadcast(tracker, timestamp);

                    startAndTally(tracker, trafficChannel, apco25Channel, ic, timestamp);
                }
                else
                {
                    tracker.setDetails(MAX_TRAFFIC_CHANNELS_EXCEEDED);
                    tally(tracker, CallOutcome.NO_RECORDER);
                }
            }

            return;
        }

        if(shouldIgnoreDataCall(isDataChannelGrant, decodeEventType))
        {
            if(tracker == null)
            {
                P25ChannelGrantEvent event = P25ChannelGrantEvent.builder(decodeEventType, timestamp, serviceOptions)
                        .channelDescriptor(apco25Channel)
                        .details("IGNORED: PHASE 1 DATA CALL " + (serviceOptions != null ? serviceOptions : ""))
                        .identifiers(ic)
                        .build();
                tracker = createTracker(event, frequency, TimeslotMessage.TIMESLOT_1);
                tally(tracker, CallOutcome.DATA);
                broadcast(tracker, timestamp);
            }

            return;
        }

        boolean needsAllocation = !mAllocatedTrafficChannelMap.containsKey(frequency);
        boolean skipEncryptedAllocation = needsAllocation &&
            shouldIgnoreEncryptedVoiceCall(serviceOptions, decodeEventType);
        String details = skipEncryptedAllocation ? PHASE_1_ENCRYPTED_CALL_IGNORED :
            isDataChannelGrant ? "PHASE 1 DATA CHANNEL GRANT " : "PHASE 1 CHANNEL GRANT " +
                (serviceOptions != null ? serviceOptions : "");

        P25ChannelGrantEvent event = P25ChannelGrantEvent.builder(decodeEventType, timestamp, serviceOptions)
            .channelDescriptor(apco25Channel)
            .details(details)
            .identifiers(ic)
            .build();
        tracker = createTracker(event, frequency, TimeslotMessage.TIMESLOT_1);
        tallyNotAllocated(tracker, needsAllocation, skipEncryptedAllocation, false);

        //Allocate a traffic channel for the downlink frequency if one isn't already allocated
        if(mGrantAllocationEnabled && needsAllocation && !skipEncryptedAllocation)
        {
            Channel trafficChannel = mAvailablePhase1TrafficChannelQueue.poll();

            if(trafficChannel == null)
            {
                tracker.setDetails(MAX_TRAFFIC_CHANNELS_EXCEEDED + " - " + (event.getDetails() != null ? event.getDetails() : ""));
                tally(tracker, CallOutcome.NO_RECORDER);
                return;
            }

            startAndTally(tracker, trafficChannel, apco25Channel, ic, timestamp);
        }

        broadcast(tracker, timestamp);
    }

    /**
     * Processes Phase 2 channel grants from both the control channel and from traffic channels to allocate traffic
     * channels and track overall channel usage.  Generates decode events for each new channel that is allocated.
     *
     * Note: this method is not thread safe and the calling method must protect access using mLock.
     *
     * @param apco25Channel for the traffic channel
     * @param serviceOptions for the traffic channel - optional can be null
     * @param ic associated with the channel grant
     * @param decodeEventType to use for the event.
     * @param isDataChannelGrant indicator if this is a data channel grant
     * @param timestamp for the event
     */
    private void processPhase2ChannelGrant(APCO25Channel apco25Channel, ServiceOptions serviceOptions,
                                           IdentifierCollection ic, DecodeEventType decodeEventType,
                                           boolean isDataChannelGrant, long timestamp,
                                           boolean controlContinuation)
    {
        if(mPhase2ScrambleParameters != null && ic instanceof MutableIdentifierCollection mutableidentifiercollection)
        {
            mutableidentifiercollection.silentUpdate(ScrambleParameterIdentifier.create(mPhase2ScrambleParameters));
        }

        int timeslot = apco25Channel.getTimeslot();
        long frequency = apco25Channel.getDownlinkFrequency();
        ic.setTimeslot(timeslot);
        P25TrafficChannelEventTracker tracker = controlContinuation ?
            getControlContinuationTracker(apco25Channel, timestamp) :
            getTrackerRemoveIfStale(apco25Channel, timestamp);
        Identifier from = ic.getFromIdentifier();
        boolean sameCall = tracker != null && (controlContinuation ?
            tracker.isSameControlContinuationCheckingToOnly(ic, timestamp) :
            tracker.isSameCallCheckingToOnly(ic, timestamp));
        boolean differentTalker = sameCall && from != null && tracker.isDifferentTalker(from);
        notifyActivityGrant(apco25Channel, ic, decodeEventType, serviceOptions, timestamp, sameCall && !differentTalker);

        if(sameCall)
        {
            if(differentTalker)
            {
                P25ChannelGrantEvent continuationGrantEvent = P25ChannelGrantEvent.builder(decodeEventType, timestamp, serviceOptions)
                    .channelDescriptor(apco25Channel)
                    .details("CONTINUE - PHASE 2 CHANNEL GRANT " + (serviceOptions != null ? serviceOptions : ""))
                    .identifiers(ic)
                    .timeslot(apco25Channel.getTimeslot())
                    .build();

                tracker = createTracker(continuationGrantEvent, frequency, timeslot);
                broadcast(tracker, timestamp);
            }

            //The tracked event can have an empty FROM identifier at start of call ... update here
            tracker.addIdentifierIfMissing(from);

            //update the ending timestamp so that the duration value is correctly calculated
            tracker.updateDurationControl(timestamp);

            boolean needsAllocation = !mAllocatedTrafficChannelMap.containsKey(frequency) &&
                getCurrentControlFrequency() != frequency;
            boolean skipEncryptedAllocation = needsAllocation &&
                shouldIgnoreEncryptedVoiceCall(serviceOptions, decodeEventType);

            if(skipEncryptedAllocation &&
                !PHASE_2_ENCRYPTED_CALL_IGNORED.equals(tracker.getEvent().getDetails()))
            {
                tracker.setDetails(PHASE_2_ENCRYPTED_CALL_IGNORED);
            }

            tallyNotAllocated(tracker, needsAllocation, skipEncryptedAllocation,
                shouldIgnoreDataCall(isDataChannelGrant, decodeEventType));
            broadcast(tracker, timestamp);

            //Even though we have a tracked event, the initial channel grant may have been rejected.  Check to see if there
            //is a traffic channel allocated.  If not, allocate one and update the event description.
            if(mGrantAllocationEnabled && needsAllocation && !skipEncryptedAllocation &&
                !shouldIgnoreDataCall(isDataChannelGrant, decodeEventType))
            {
                Channel trafficChannel = mAvailablePhase2TrafficChannelQueue.poll();

                if(trafficChannel != null)
                {
                    tracker.setDetails("PHASE 2 CHANNEL GRANT " + (serviceOptions != null ? serviceOptions : ""));
                    tracker.addChannelDescriptorIfMissing(apco25Channel);
                    broadcast(tracker, timestamp);
                    startAndTally(tracker, trafficChannel, apco25Channel, ic, timestamp);
                }
                else
                {
                    tracker.setDetails(MAX_TRAFFIC_CHANNELS_EXCEEDED);
                    tally(tracker, CallOutcome.NO_RECORDER);
                }
            }

            return;
        }

        if(shouldIgnoreDataCall(isDataChannelGrant, decodeEventType) && tracker == null)
        {
            P25ChannelGrantEvent event = P25ChannelGrantEvent.builder(decodeEventType, timestamp, serviceOptions)
                .channelDescriptor(apco25Channel)
                .details("PHASE 2 DATA CALL IGNORED: " + (serviceOptions != null ? serviceOptions : ""))
                .identifiers(ic)
                .timeslot(apco25Channel.getTimeslot())
                .build();

            tracker = createTracker(event, frequency, TimeslotMessage.TIMESLOT_1);
            tally(tracker, CallOutcome.DATA);
            broadcast(tracker, timestamp);
            return;
        }

        boolean needsAllocation = !mAllocatedTrafficChannelMap.containsKey(frequency) &&
            frequency != getCurrentControlFrequency();
        boolean skipEncryptedAllocation = needsAllocation &&
            shouldIgnoreEncryptedVoiceCall(serviceOptions, decodeEventType);
        String details = skipEncryptedAllocation ? PHASE_2_ENCRYPTED_CALL_IGNORED :
            "PHASE 2 CHANNEL GRANT " + (serviceOptions != null ? serviceOptions : "");

        P25ChannelGrantEvent event = P25ChannelGrantEvent.builder(decodeEventType, timestamp, serviceOptions)
            .channelDescriptor(apco25Channel)
            .details(details)
            .identifiers(ic)
            .timeslot(apco25Channel.getTimeslot())
            .build();

        tracker = createTracker(event, frequency, timeslot);
        tallyNotAllocated(tracker, needsAllocation, skipEncryptedAllocation, false);

        //Allocate a traffic channel for the downlink frequency if one isn't already allocated
        if(mGrantAllocationEnabled && needsAllocation && !skipEncryptedAllocation)
        {
            Channel trafficChannel = mAvailablePhase2TrafficChannelQueue.poll();

            if(trafficChannel == null)
            {
                tracker.setDetails(MAX_TRAFFIC_CHANNELS_EXCEEDED + " - IGNORED");
                tally(tracker, CallOutcome.NO_RECORDER);
            }
            else
            {
                startAndTally(tracker, trafficChannel, apco25Channel, ic, timestamp);
            }
        }

        broadcast(tracker, timestamp);
    }

    /** Data event types also cover vendor grants absent from the standard data-opcode set. */
    private boolean shouldIgnoreDataCall(boolean isDataChannelGrant, DecodeEventType eventType)
    {
        return mIgnoreDataCalls && (isDataChannelGrant || eventType == DecodeEventType.DATA_CALL ||
            eventType == DecodeEventType.DATA_CALL_ENCRYPTED);
    }

    /**
     * Calls this control channel announced and what became of each, for node health reports, or null when it doesn't
     * report trunked grants (a conventional decoder, or a remote mirror whose sender counts them).
     */
    private CallTally calls()
    {
        if(mCallTally == null || !mCallTally.isEnabled()) return null;
        long generation = mCallTally.generation();
        if(mUnresolvedHealthGeneration != generation)
        {
            mUnresolvedGrants = new UnresolvedGrants();
            mUnresolvedHealthGeneration = generation;
        }
        return mCallTally;
    }

    /**
     * A grant on a channel the band plan doesn't cover: counted as noFrequency once its call ends unresolved.
     */
    private void tallyUnresolvedGrant(IdentifierCollection ic, long timestamp)
    {
        CallTally tally = calls();
        if(tally != null)
        {
            mUnresolvedGrants.unresolved(callKey(ic), timestamp, tally);
        }
    }

    /**
     * A grant on a channel the band plan covers: its call is counted as tracked, not as unresolved.
     */
    private void tallyResolvedGrant(IdentifierCollection ic, long timestamp)
    {
        if(calls() != null)
        {
            mUnresolvedGrants.resolved(callKey(ic), timestamp);
        }
    }

    /**
     * Who a grant is to (talkgroup or radio), which tells one unresolved call from another.
     */
    private static String callKey(IdentifierCollection ic)
    {
        Identifier to = ic != null ? ic.getToIdentifier() : null;
        return to != null && to.getValue() != null ? to.getForm() + ":" + to.getValue() : null;
    }

    /**
     * Counts a call by what has become of it so far (see P25TrafficChannelEventTracker.tally).
     */
    private void tally(P25TrafficChannelEventTracker tracker, CallOutcome outcome)
    {
        if(tracker != null)
        {
            tracker.tally(calls(), outcome);
        }
    }

    /**
     * Counts a call this grant starts no traffic channel for: followed when one already runs on its frequency (or it's
     * the control channel's own), else not followed by the user's choice (encrypted, data).  A call that needs a
     * traffic channel is counted when one is requested (startAndTally), or when none is free.
     */
    private void tallyNotAllocated(P25TrafficChannelEventTracker tracker, boolean needsAllocation,
                                   boolean skipEncrypted, boolean ignoredData)
    {
        if(!needsAllocation)
        {
            tally(tracker, CallOutcome.RECORDED);
        }
        else if(skipEncrypted)
        {
            tally(tracker, CallOutcome.ENCRYPTED);
        }
        else if(ignoredData)
        {
            tally(tracker, CallOutcome.DATA);
        }
    }

    /**
     * Counts a call whose traffic channel no tuner could take as noSource.  Only a call counted as recorded moves: one
     * already counted another way (encrypted, say, on the other timeslot) stays as it is.
     */
    private void tallyRejected(P25TrafficChannelEventTracker tracker)
    {
        if(tracker != null && tracker.getCallOutcome() == CallOutcome.RECORDED)
        {
            tally(tracker, CallOutcome.NO_SOURCE);
        }
    }

    /**
     * Starts a traffic channel for a call and counts the call as recorded.  It's counted before the request, because a
     * request no tuner can take is rejected while it's made (the rejection moves the call to noSource), and a call
     * counted after would be counted recorded over it.  A request that can't be made says why.
     */
    private void startAndTally(P25TrafficChannelEventTracker tracker, Channel trafficChannel,
                               APCO25Channel apco25Channel, IdentifierCollection ic, long timestamp)
    {
        tally(tracker, CallOutcome.RECORDED);
        CallOutcome outcome = requestTrafficChannelStart(trafficChannel, apco25Channel, ic, timestamp);

        if(outcome != CallOutcome.RECORDED)
        {
            tally(tracker, outcome);
        }
    }

    /**
     * Only skips a new carrier allocation when control signaling explicitly marks a voice call encrypted.  A loaded
     * decryption module always keeps encrypted traffic eligible for allocation.
     */
    private boolean shouldIgnoreEncryptedVoiceCall(ServiceOptions serviceOptions, DecodeEventType eventType)
    {
        return mIgnoreEncryptedCalls && serviceOptions != null && serviceOptions.isEncrypted() && eventType != null &&
            eventType.isVoiceCallEvent() && !mVoiceDecryptionModuleLoaded.getAsBoolean();
    }

    /**
     * Creates a Phase 2 call event type description for the specified opcode and service options
     * @param macOpcode to evaluate
     * @param serviceOptions for the call
     * @param current decode event type (optional null).
     * @return event type for the mac opcode.
     */
    private DecodeEventType getEventType(MacOpcode macOpcode, ServiceOptions serviceOptions, DecodeEventType current)
    {
        boolean encrypted = serviceOptions != null && serviceOptions.isEncrypted();

        DecodeEventType type = null;

        switch(macOpcode)
        {
            case PUSH_TO_TALK:
                if(current != null)
                {
                    type = current;
                }
                else
                {
                    type = encrypted ? DecodeEventType.CALL_GROUP_ENCRYPTED : DecodeEventType.CALL_GROUP;
                }
                break;
              case MOTOROLA_A1_PTT_LOCATION, TDMA_01_GROUP_VOICE_CHANNEL_USER_ABBREVIATED,
                  TDMA_05_GROUP_VOICE_CHANNEL_GRANT_UPDATE_MULTIPLE_IMPLICIT,
                  TDMA_21_GROUP_VOICE_CHANNEL_USER_EXTENDED,
                  TDMA_25_GROUP_VOICE_CHANNEL_GRANT_UPDATE_MULTIPLE_EXPLICIT,
                  PHASE1_40_GROUP_VOICE_CHANNEL_GRANT_IMPLICIT,
                  PHASE1_42_GROUP_VOICE_CHANNEL_GRANT_UPDATE_IMPLICIT,
                  PHASE1_C0_GROUP_VOICE_CHANNEL_GRANT_EXPLICIT,
                  PHASE1_C3_GROUP_VOICE_CHANNEL_GRANT_UPDATE_EXPLICIT:
                type = encrypted ? DecodeEventType.CALL_GROUP_ENCRYPTED : DecodeEventType.CALL_GROUP;
                break;

            case MOTOROLA_80_GROUP_REGROUP_VOICE_CHANNEL_USER_ABBREVIATED,
                MOTOROLA_83_GROUP_REGROUP_VOICE_CHANNEL_UPDATE,
                PHASE1_90_GROUP_REGROUP_VOICE_CHANNEL_USER_ABBREVIATED,
                MOTOROLA_A0_GROUP_REGROUP_VOICE_CHANNEL_USER_EXTENDED,
                MOTOROLA_A3_GROUP_REGROUP_CHANNEL_GRANT_IMPLICIT,
                MOTOROLA_A4_GROUP_REGROUP_CHANNEL_GRANT_EXPLICIT,
                MOTOROLA_A5_GROUP_REGROUP_CHANNEL_GRANT_UPDATE,
                L3HARRIS_B0_GROUP_REGROUP_EXPLICIT_ENCRYPTION_COMMAND:
                type = encrypted ? DecodeEventType.CALL_PATCH_GROUP_ENCRYPTED : DecodeEventType.CALL_PATCH_GROUP;
                break;

            case TDMA_02_UNIT_TO_UNIT_VOICE_CHANNEL_USER_ABBREVIATED,
                TDMA_22_UNIT_TO_UNIT_VOICE_CHANNEL_USER_EXTENDED,
                PHASE1_44_UNIT_TO_UNIT_VOICE_SERVICE_CHANNEL_GRANT_ABBREVIATED,
                PHASE1_46_UNIT_TO_UNIT_VOICE_CHANNEL_GRANT_UPDATE_ABBREVIATED,
                PHASE1_48_TELEPHONE_INTERCONNECT_VOICE_CHANNEL_GRANT_IMPLICIT,
                PHASE1_C4_UNIT_TO_UNIT_VOICE_SERVICE_CHANNEL_GRANT_EXTENDED_VCH,
                PHASE1_C6_UNIT_TO_UNIT_VOICE_CHANNEL_GRANT_UPDATE_EXTENDED_VCH,
                PHASE1_CF_UNIT_TO_UNIT_VOICE_SERVICE_CHANNEL_GRANT_EXTENDED_LCCH:
                type = encrypted ? DecodeEventType.CALL_UNIT_TO_UNIT_ENCRYPTED : DecodeEventType.CALL_UNIT_TO_UNIT;
                break;

            case TDMA_03_TELEPHONE_INTERCONNECT_VOICE_CHANNEL_USER,
                PHASE1_C8_TELEPHONE_INTERCONNECT_VOICE_CHANNEL_GRANT_EXPLICIT:
                type = encrypted ? DecodeEventType.CALL_INTERCONNECT_ENCRYPTED : DecodeEventType.CALL_INTERCONNECT;
                break;

            case PHASE1_54_SNDCP_DATA_CHANNEL_GRANT,
                L3HARRIS_A0_PRIVATE_DATA_CHANNEL_GRANT,
                L3HARRIS_AC_UNIT_TO_UNIT_DATA_CHANNEL_GRANT:
                type = encrypted ? DecodeEventType.DATA_CALL_ENCRYPTED : DecodeEventType.DATA_CALL;
                break;
            default:
                break;
        }

        if(type == null)
        {
            LOGGING_SUPPRESSOR.error(macOpcode.name(), 2, "Unrecognized MAC opcode for determining " +
                    "decode event type: " + macOpcode.name());
            type = current;
        }

        if(type == null)
        {
            type = DecodeEventType.CALL;
        }

        return type;
    }

    /**
     * Creates a call event type description for the specified opcode and service options
     */
    private DecodeEventType getEventType(Opcode opcode, ServiceOptions serviceOptions, DecodeEventType current)
    {
        boolean encrypted = serviceOptions != null && serviceOptions.isEncrypted();

        DecodeEventType type = null;

        if(opcode != null)
        {
            type = switch(opcode)
            {
                case OSP_GROUP_VOICE_CHANNEL_GRANT, OSP_GROUP_VOICE_CHANNEL_GRANT_UPDATE,
                     OSP_GROUP_VOICE_CHANNEL_GRANT_UPDATE_EXPLICIT ->
                        encrypted ? DecodeEventType.CALL_GROUP_ENCRYPTED : DecodeEventType.CALL_GROUP;
                case OSP_UNIT_TO_UNIT_VOICE_CHANNEL_GRANT, OSP_UNIT_TO_UNIT_VOICE_CHANNEL_GRANT_UPDATE ->
                        encrypted ? DecodeEventType.CALL_UNIT_TO_UNIT_ENCRYPTED : DecodeEventType.CALL_UNIT_TO_UNIT;
                case OSP_TELEPHONE_INTERCONNECT_VOICE_CHANNEL_GRANT,
                     OSP_TELEPHONE_INTERCONNECT_VOICE_CHANNEL_GRANT_UPDATE ->
                        encrypted ? DecodeEventType.CALL_INTERCONNECT_ENCRYPTED : DecodeEventType.CALL_INTERCONNECT;
                case OSP_SNDCP_DATA_CHANNEL_GRANT, OSP_GROUP_DATA_CHANNEL_GRANT, OSP_INDIVIDUAL_DATA_CHANNEL_GRANT ->
                        encrypted ? DecodeEventType.DATA_CALL_ENCRYPTED : DecodeEventType.DATA_CALL;
                case MOTOROLA_OSP_GROUP_REGROUP_CHANNEL_GRANT, MOTOROLA_OSP_GROUP_REGROUP_CHANNEL_UPDATE ->
                        encrypted ? DecodeEventType.CALL_PATCH_GROUP_ENCRYPTED : DecodeEventType.CALL_PATCH_GROUP;
                default -> type;
            };
        }

        if(type == null)
        {
            type = current;

            if(opcode != null)
            {
                LOGGING_SUPPRESSOR.error(opcode.name(), 2, "Unrecognized opcode for determining decode " +
                        "event type: " + opcode.name());
            }
        }

        if(type == null)
        {
            type = encrypted ? DecodeEventType.CALL_ENCRYPTED : DecodeEventType.CALL;
        }

        return type;
    }

    /**
     * Channel event listener to receive notifications that a traffic channel has ended processing and we
     * can reclaim the traffic channel for reuse.
     *
     * @return listener for processing channel events.
     */
    @Override
    public Listener<ChannelEvent> getChannelEventListener()
    {
        return mTrafficChannelTeardownMonitor;
    }

    /**
     * Broadcasts a channel event to a registered external listener (for action).
     */
    private void broadcast(ChannelEvent channelEvent)
    {
        if(mChannelEventListener != null)
        {
            mChannelEventListener.receive(channelEvent);
        }
    }

    /**
     * Sets the external channel event listener to receive channel events from this traffic channel manager
     */
    @Override
    public void setChannelEventListener(Listener<ChannelEvent> listener)
    {
        mChannelEventListener = listener;
    }

    /**
     * Removes the channel event listener
     */
    @Override
    public void removeChannelEventListener()
    {
        mChannelEventListener = null;
    }

    /**
     * Implements the IDecodeEventProvider interface to provide channel events to an external listener.
     */
    @Override
    public void addDecodeEventListener(Listener<IDecodeEvent> listener)
    {
        mDecodeEventListener = listener;
    }

    /**
     * Removes the external decode event listener
     */
    @Override
    public void removeDecodeEventListener(Listener<IDecodeEvent> listener)
    {
        mDecodeEventListener = null;
    }

    @Override
    public void reset()
    {
        resetControlSourceState();
    }

    /**
     * Clears band plans and learned Phase 2 scramble parameters from the current control source.
     */
    public void resetControlSourceState()
    {
        mLock.lock();

        try
        {
            clearTrackers();
            if(mCallTally != null && mCallTally.isEnabled()) mUnresolvedGrants.reset();
            else mUnresolvedGrants = new UnresolvedGrants();
            P25SiteIdentity observedIdentity = mWuidSourceIdentity;
            if(observedIdentity != null)
            {
                mIdentityResolver.observationGap(observedIdentity, mWuidConfigurationId,
                    System.currentTimeMillis());
                mWuidSourceIdentity = null;
                mWuidLastHeartbeat = 0;
            }
            mFrequencyBandMap.clear();
            mFrequencyBandConfirmationTracker.reset();
            mStabilizedOverrideIdentity = null;
            mStabilizedRuntimeIdentity = null;
            mWuidLeaseMinutes = null;

            if(mPhase2ScrambleParameters != null)
            {
                mPhase2ScrambleParameters = null;

                if(mManagedPhase2TrafficChannels != null)
                {
                    for(Channel trafficChannel : mManagedPhase2TrafficChannels)
                    {
                        if(trafficChannel.getDecodeConfiguration() instanceof DecodeConfigP25Phase2 phase2)
                        {
                            phase2.setScrambleParameters(null);
                        }
                    }
                }
            }
        }
        finally
        {
            mLock.unlock();
        }
    }

    @Override
    public void start()
    {
        // No startup action is required for this manager.
    }

    @Override
    public void stop()
    {
        List<Channel> channels = new ArrayList<>(mAllocatedTrafficChannelMap.values());

        //Issue a disable request for each traffic channel
        for(Channel channel: channels)
        {
            mLog.info("Stopping traffic channel: {}", channel);
            broadcast(new ChannelEvent(channel, Event.REQUEST_DISABLE));
        }

        mAvailablePhase1TrafficChannelQueue.clear();
        mAvailablePhase2TrafficChannelQueue.clear();
        mRemoteTrafficAllocations.clear();
        mRemoteTrafficGenerations.clear();
        resetControlSourceState();
    }

    /**
     * Captures Phase 2 scramble parameters from the Phase 1 processor's authorized message stream.
     */
    public void processP1ControlScrambleParameters(P25P1Message message)
    {
        if(message == null || !message.isValid())
        {
            return;
        }

        ScrambleParameters candidate = null;

        if(message instanceof NetworkStatusBroadcast nsb)
        {
            candidate = nsb.getScrambleParameters();
        }
        else if(message instanceof AMBTCNetworkStatusBroadcast nsb)
        {
            candidate = nsb.getScrambleParameters();
        }

        if(candidate == null)
        {
            return;
        }

        Object nacValue = message.getNAC().getValue();

        if(!(nacValue instanceof Number number) || candidate.getNAC() != number.intValue())
        {
            return;
        }

        boolean updated = false;
        mLock.lock();

        try
        {
            if(mPhase2ScrambleParameters == null)
            {
                mPhase2ScrambleParameters = candidate;
                updated = true;
            }
        }
        finally
        {
            mLock.unlock();
        }

        if(updated)
        {
            applyPhase2ScrambleParameters();
        }
    }

    /**
     * Processes the decoded message stream and captures P25 Phase II randomizer (scramble) parameters from the TSBK
     * network status broadcast message so that we can pre-load any Phase2 channels with the correct descrambler
     * sequence.
     *
     * @return listener to process the message stream.
     */
    @Override
    public Listener<IMessage> getMessageListener()
    {
        if(mMessageListener == null)
        {
            //Standard control decoders only publish messages after the processor's NAC gate, so this listener can
            //trust the shared stream without maintaining a second authority counter.
            mMessageListener = message ->
                processP1ControlScrambleParameters(message instanceof P25P1Message p25 ? p25 : null);
        }

        return mMessageListener;
    }

    private void applyPhase2ScrambleParameters()
    {
        ScrambleParameters scrambleParameters = mPhase2ScrambleParameters;

        if(scrambleParameters == null)
        {
            return;
        }

        List<Channel> activePhase2Channels;

        mLock.lock();

        try
        {
            if(mManagedPhase2TrafficChannels != null)
            {
                for(Channel trafficChannel: mManagedPhase2TrafficChannels)
                {
                    if(trafficChannel.getDecodeConfiguration() instanceof DecodeConfigP25Phase2 p2)
                    {
                        p2.setScrambleParameters(scrambleParameters.copy());
                    }
                }
            }

            activePhase2Channels = mAllocatedTrafficChannelMap.values().stream()
                .filter(channel -> channel.getDecodeConfiguration() instanceof DecodeConfigP25Phase2)
                .distinct()
                .collect(Collectors.toList());
        }
        finally
        {
            mLock.unlock();
        }

        if(getInterModuleEventBus() != null && !activePhase2Channels.isEmpty())
        {
            getInterModuleEventBus().post(new PostChannelModuleEventRequest(activePhase2Channels,
                new P25P2ScrambleParametersPreloadData(scrambleParameters.copy())));
        }
    }

    /**
     * Converts a phase 2 channel to a phase 1 channel
     * @param channel to convert
     * @return channel converted to phase 1 or the original channel if no conversion is necessary
     */
    private static APCO25Channel convertPhase2ToPhase1(APCO25Channel channel)
    {
        P25Channel toConvert = channel.getValue();

        if(toConvert instanceof P25P2ExplicitChannel phase2)
        {
            return APCO25ExplicitChannel.create(phase2.getDownlinkBandIdentifier(),
                phase2.getDownlinkChannelNumber(), phase2.getUplinkBandIdentifier(),
                phase2.getUplinkChannelNumber());
        }
        else if(toConvert instanceof P25P2Channel phase2)
        {
            return APCO25Channel.create(phase2.getDownlinkBandIdentifier(), phase2.getDownlinkChannelNumber());
        }

        return channel;
    }

    /**
     * Monitors channel teardown events to detect when traffic channel processing has ended or channel start has been
     * rejected.  Reclaims the traffic channel instance for reuse by future traffic channel grants.
     */
    public class TrafficChannelTeardownMonitor implements Listener<ChannelEvent>
    {
        /**
         * Process channel events from the ChannelProcessingManager to account for owned child traffic channels.
         * Note: this method sees events for ALL channels and not just P25 channels managed by this instance.
         *
         * @param channelEvent to process
         */
        @Override
        public void receive(ChannelEvent channelEvent)
        {
            Channel channel = channelEvent.getChannel();

            if(mManagedPhase1TrafficChannels.contains(channel))
            {
                mLock.lock();

                try
                {
                    switch(channelEvent.getEvent())
                    {
                        case NOTIFICATION_PROCESSING_STOP:
                            removeRemoteAllocation(channel);
                            mAllocatedTrafficChannelMap.entrySet()
                                    .stream()
                                    .filter(entry -> entry.getValue() == channel)
                                    .map(Map.Entry::getKey)
                                    .findFirst()
                                    .ifPresent(frequency -> {
                                        mAllocatedTrafficChannelMap.remove(frequency);
                                        removeTracker(frequency, TimeslotMessage.TIMESLOT_1);
                                        mAvailablePhase1TrafficChannelQueue.add(channel);
                                    });
                            break;
                        case NOTIFICATION_PROCESSING_START_REJECTED:
                            removeRemoteAllocation(channel);
                            mAllocatedTrafficChannelMap.entrySet().stream()
                                    .filter(entry -> entry.getValue() == channel)
                                    .map(Map.Entry::getKey)
                                    .findFirst()
                                    .ifPresent(rejectedFrequency -> {
                                        mAllocatedTrafficChannelMap.remove(rejectedFrequency);
                                        mAvailablePhase1TrafficChannelQueue.add(channel);

                                        //Leave the event in the map so that it doesn't get recreated.  The channel
                                        //processing manager set the 'tuner not available' in the details already
                                        P25TrafficChannelEventTracker tracker = getTracker(rejectedFrequency, TimeslotMessage.TIMESLOT_1);
                                        tallyRejected(tracker);

                                        if(tracker != null && !tracker.getEvent().getDetails().contains(CHANNEL_START_REJECTED))
                                        {
                                            tracker.setDetails(CHANNEL_START_REJECTED + " " + channelEvent.getDescription() +
                                                    (tracker.getEvent().getDetails() != null ? " - " + tracker.getEvent().getDetails() : ""));
                                        }
                                        broadcast(tracker);
                                    });
                            break;
                        default:
                            break;
                    }
                }
                finally
                {
                    mLock.unlock();
                }
            }
            else if(mManagedPhase2TrafficChannels.contains(channel))
            {
                mLock.lock();

                try
                {
                    switch(channelEvent.getEvent())
                    {
                        case NOTIFICATION_PROCESSING_STOP:
                            removeRemoteAllocation(channel);
                            mAllocatedTrafficChannelMap.entrySet()
                                    .stream()
                                    .filter(entry -> entry.getValue() == channel)
                                    .map(Map.Entry::getKey)
                                    .findFirst()
                                    .ifPresent(frequency -> {
                                        mAllocatedTrafficChannelMap.remove(frequency);
                                        mAvailablePhase2TrafficChannelQueue.add(channel);
                                        //Remove tracker from both timeslots
                                        removeTracker(frequency, TimeslotMessage.TIMESLOT_1);
                                        removeTracker(frequency, TimeslotMessage.TIMESLOT_2);
                                    });
                            break;
                        case NOTIFICATION_PROCESSING_START_REJECTED:
                            removeRemoteAllocation(channel);
                            mAllocatedTrafficChannelMap.entrySet().stream()
                                    .filter(entry -> entry.getValue() == channel)
                                    .map(Map.Entry::getKey)
                                    .findFirst()
                                    .ifPresent(rejectedFrequency -> {
                                        mAllocatedTrafficChannelMap.remove(rejectedFrequency);
                                        mAvailablePhase2TrafficChannelQueue.add(channel);

                                        //Leave the tracked event in the map so that it doesn't get recreated.  The channel
                                        //processing manager set the 'tuner not available' in the details already
                                        P25TrafficChannelEventTracker tracker = getTracker(rejectedFrequency, TimeslotMessage.TIMESLOT_1);
                                        tallyRejected(tracker);
                                        if (tracker != null)
                                        {
                                            broadcast(tracker);
                                        }

                                        //Leave the tracked event in the map so that it doesn't get recreated.  The channel
                                        //processing manager set the 'tuner not available' in the details already
                                        P25TrafficChannelEventTracker tracker2 = getTracker(rejectedFrequency, TimeslotMessage.TIMESLOT_2);
                                        tallyRejected(tracker2);
                                        if (tracker2 != null)
                                        {
                                            broadcast(tracker2);
                                        }
                                    });
                            break;
                        default:
                            break;
                    }
                }
                finally
                {
                    mLock.unlock();
                }
            }
        }
    }
}
