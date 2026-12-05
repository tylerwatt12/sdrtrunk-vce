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

import io.github.dsheirer.module.decode.p25.phase1.message.lc.LinkControlOpcode;

import io.github.dsheirer.channel.IChannelDescriptor;
import io.github.dsheirer.channel.state.DecoderStateEvent;
import io.github.dsheirer.channel.state.IDecoderStateEventProvider;
import io.github.dsheirer.channel.state.State;
import io.github.dsheirer.identifier.Form;
import io.github.dsheirer.identifier.Identifier;
import io.github.dsheirer.identifier.Role;
import io.github.dsheirer.identifier.radio.RadioIdentifier;
import io.github.dsheirer.identifier.radio.ResolvedRadioIdentity;
import io.github.dsheirer.message.AbstractMessage;
import io.github.dsheirer.message.IMessage;
import io.github.dsheirer.message.SyncLossMessage;
import io.github.dsheirer.module.decode.p25.P25FrequencyBandValidator;
import io.github.dsheirer.module.decode.p25.P25FrequencyBandConfirmationTracker;
import io.github.dsheirer.module.decode.p25.P25FrequencyBandPreloadDataContent;
import io.github.dsheirer.module.decode.p25.phase1.message.IFrequencyBand;
import io.github.dsheirer.module.decode.p25.phase1.message.IFrequencyBandReceiver;
import io.github.dsheirer.module.decode.p25.phase1.message.P25P1Message;
import io.github.dsheirer.module.decode.p25.phase1.message.hdu.HDUMessage;
import io.github.dsheirer.module.decode.p25.phase1.message.lc.IExtendedSourceMessage;
import io.github.dsheirer.module.decode.p25.phase1.message.lc.LinkControlWord;
import io.github.dsheirer.module.decode.p25.phase1.message.lc.l3harris.HarrisTalkerAliasAssembler;
import io.github.dsheirer.module.decode.p25.phase1.message.lc.l3harris.LCHarrisTalkerAliasBase;
import io.github.dsheirer.module.decode.p25.phase1.message.lc.l3harris.LCHarrisTalkerAliasComplete;
import io.github.dsheirer.module.decode.p25.phase1.message.lc.l3harris.LCHarrisTalkerGPSBlock1;
import io.github.dsheirer.module.decode.p25.phase1.message.lc.l3harris.LCHarrisTalkerGPSBlock2;
import io.github.dsheirer.module.decode.p25.phase1.message.lc.l3harris.LCHarrisTalkerGPSComplete;
import io.github.dsheirer.module.decode.p25.phase1.message.lc.motorola.LCMotorolaTalkerAliasAssembler;
import io.github.dsheirer.module.decode.p25.phase1.message.lc.standard.LCSourceIDExtension;
import io.github.dsheirer.module.decode.p25.phase1.message.ldu.LDU1Message;
import io.github.dsheirer.module.decode.p25.phase1.message.ldu.LDU2Message;
import io.github.dsheirer.module.decode.p25.phase1.message.tdu.TDULCMessage;
import io.github.dsheirer.module.decode.p25.phase1.message.tdu.TDUMessage;
import io.github.dsheirer.module.decode.p25.phase1.message.tsbk.TSBKMessage;
import io.github.dsheirer.sample.Listener;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * APCO25 Phase 1 Message Processor.
 *
 * Performs post-message creation processing and enrichment before the message is sent downstream.
 */
public class P25P1MessageProcessor implements Listener<IMessage>, IDecoderStateEventProvider
{
    private static final Logger mLog = LoggerFactory.getLogger(P25P1MessageProcessor.class);

    /**
     * Downstream message listener
     */
    private Listener<IMessage> mMessageListener;
    private Listener<DecoderStateEvent> mDecoderStateEventListener;

    /**
     * Map of up to 16 band identifiers per RFSS.  These identifier update messages are inserted into any message that
     * conveys channel information so that the uplink/downlink frequencies can be calculated
     */
    private Map<Integer,IFrequencyBand> mFrequencyBandMap = new TreeMap<>();
    private final P25FrequencyBandConfirmationTracker mFrequencyBandConfirmationTracker =
        new P25FrequencyBandConfirmationTracker();
    private final boolean mControlNACGuardEnabled;
    private final P25P1ControlNACAuthority mControlNACAuthority = new P25P1ControlNACAuthority();

    /**
     * Temporary holding for an extended source link control message while it awaits the extension message to arrive.
     */
    private TDULCMessage mHeldTDULCMessage;
    private HDUMessage mHeldHDUMessage;
    private LDU1Message mHeldLDU1Message;
    private LDU2Message mHeldLDU2Message;
    private LCHarrisTalkerGPSBlock1 mHeldHarrisGPSBlock1;
    private long mHeldHarrisGPSBlock1Timestamp;
    private Identifier mHarrisGpsTarget;
    private RadioIdentifier mHarrisGpsSource;

    /**
     * Motorola talker alias assembler for link control header and data blocks.
     */
    private LCMotorolaTalkerAliasAssembler mMotorolaTalkerAliasAssembler = new LCMotorolaTalkerAliasAssembler();

    /**
     * Harris talker alias assembler for link control talker alias blocks
     */
    private HarrisTalkerAliasAssembler mHarrisTalkerAliasAssembler = new HarrisTalkerAliasAssembler();
    private RadioIdentifier mHarrisTalkerAliasSource;
    private int mHarrisTalkerAliasNac = -1;
    private long mReceptionGeneration;
    private long mReceiveGeneration;
    private int mReceiveDepth;

    public P25P1MessageProcessor()
    {
        this(false);
    }

    public P25P1MessageProcessor(boolean controlNACGuardEnabled)
    {
        mControlNACGuardEnabled = controlNACGuardEnabled;
    }

    /**
     * Preloads frequency band information from the control channel.
     * @param content to preload
     */
    public void preload(P25FrequencyBandPreloadDataContent content)
    {
        if(content.hasData())
        {
            for(IFrequencyBand frequencyBand: content.getData())
            {
                processFrequencyBand(frequencyBand, "preload");
            }
        }
    }

    /**
     * Processes the message for enrichment or reassembly of fragments and sends the enriched message and any additional
     * messages that were created during the enrichment to the registered message listener.
     * @param message to process
     */
    @Override
    public synchronized void receive(IMessage message)
    {
        //A listener may reset and reenter this processor. Its nested work still belongs to the retired callback.
        if(mReceiveDepth == 0) mReceiveGeneration = mReceptionGeneration;
        mReceiveDepth++;
        try
        {
            if(isCurrentReception()) process(message);
        }
        finally
        {
            mReceiveDepth--;
        }
    }

    private boolean isCurrentReception()
    {
        return mReceiveGeneration == mReceptionGeneration;
    }

    private void process(IMessage message)
    {
        if(message instanceof SyncLossMessage)
        {
            clearReassemblyState();
        }
        else if(message instanceof HDUMessage && message.isValid() ||
            message instanceof TDULCMessage tdulc &&
                (!tdulc.isValid() || !tdulc.getLinkControlWord().isValid() || tdulc.getLinkControlWord().isEncrypted()))
        {
            //An interrupted call or untrusted protected LC cannot supply the next alias's header or body.
            mMotorolaTalkerAliasAssembler.reset();
        }

        if(mControlNACGuardEnabled && message instanceof P25P1Message p25P1Message)
        {
            P25P1ControlNACAuthority.Result result = mControlNACAuthority.observe(p25P1Message);

            if(result == P25P1ControlNACAuthority.Result.CANDIDATE)
            {
                if(mDecoderStateEventListener != null)
                {
                    //Hold a multi-frequency control channel while authority is being established without exposing the
                    //candidate message to audio, recording, streaming, or other shared message listeners.
                    mDecoderStateEventListener.receive(
                        new DecoderStateEvent(this, DecoderStateEvent.Event.DECODE, State.CONTROL));
                }

                return;
            }

            if(result == P25P1ControlNACAuthority.Result.REJECTED)
            {
                clearReassemblyState();
                return;
            }

            if(result == P25P1ControlNACAuthority.Result.ESTABLISHED)
            {
                //The third matching control unit establishes this source. Clear anything assembled before trust was
                //earned, then process this unit normally so channel startup does not wait for a fourth message.
                clearSourceState();
            }
        }

        if(!message.isValid())
        {
            clearHarrisGps();
            if(message instanceof LDU1Message)
            {
                mMotorolaTalkerAliasAssembler.reset();
                mHarrisTalkerAliasAssembler.reset();
                mHarrisTalkerAliasSource = null;
            }
        }
        if(message.isValid())
        {
            if(message instanceof P25P1Message p25 && p25.getNAC().getValue() instanceof Integer nac &&
                mHarrisTalkerAliasNac != nac)
            {
                mMotorolaTalkerAliasAssembler.reset();
                mHarrisTalkerAliasAssembler.reset();
                mHarrisTalkerAliasSource = null;
                mHarrisTalkerAliasNac = nac;
                clearHarrisGpsContext();
            }
            if(message instanceof TDUMessage || message instanceof HDUMessage)
            {
                //Both call endings and a fresh header delimit source-less Harris fragments, including when a
                //terminator or one of the alias's fragments was missed.
                mMotorolaTalkerAliasAssembler.reset();
                mHarrisTalkerAliasAssembler.reset();
                mHarrisTalkerAliasSource = null;
                clearHarrisGpsContext();
            }
            //Reassemble extended source link control messages.
            if(message instanceof LDU1Message ldu1)
            {
                LinkControlWord lcw = ldu1.getLinkControlWord();
                LCHarrisTalkerAliasComplete harrisTalkerAliasComplete = null;
                boolean motorolaTalkerAliasComplete = false;

                if(!lcw.isValid() || lcw.isEncrypted())
                {
                    mMotorolaTalkerAliasAssembler.reset();
                    mHarrisTalkerAliasAssembler.reset();
                    mHarrisTalkerAliasSource = null;
                    clearHarrisGpsContext();
                }

                switch(lcw)
                {
                    case LCSourceIDExtension extension:
                        if(!processSourceIDExtension(extension)) return;
                        break;
                    case IExtendedSourceMessage esm when esm.isExtensionRequired():
                        if(!processSourceIDExtension(null)) return;
                        mHeldLDU1Message = ldu1;
                        return;
                    case LCHarrisTalkerAliasBase harrisTalkerAlias:
                        //A held source-bearing LDU belongs before this fragment. Establish its source before
                        //deciding whether this source-less text has a fresh radio anchor.
                        if(!processSourceIDExtension(null)) return;
                        if(mHarrisTalkerAliasSource != null)
                        {
                            harrisTalkerAliasComplete =
                                mHarrisTalkerAliasAssembler.process(harrisTalkerAlias, ldu1.getTimestamp());
                        }
                        break;
                    default:
                        if(lcw.isValid() && !lcw.isEncrypted())
                        {
                            motorolaTalkerAliasComplete = mMotorolaTalkerAliasAssembler.add(lcw, ldu1.getTimestamp());
                        }
                        break;
                }

                //Flush any held messages
                if(!processSourceIDExtension(null)) return;

                if(!dispatch(ldu1)) return;

                //Dispatch after the source LDU so the decoder state can anchor the assembly to the active FROM radio.
                if(!dispatch(harrisTalkerAliasComplete)) return;
                if(motorolaTalkerAliasComplete && !dispatch(mMotorolaTalkerAliasAssembler.assemble())) return;

                //GPS fragments borrow only the current admitted source anchor, never coordinate bytes.
                if(mHeldHarrisGPSBlock1 != null && (ldu1.getTimestamp() < mHeldHarrisGPSBlock1Timestamp ||
                    ldu1.getTimestamp() - mHeldHarrisGPSBlock1Timestamp >= 2000)) clearHarrisGps();
                if((lcw instanceof LCHarrisTalkerGPSBlock1 || lcw instanceof LCHarrisTalkerGPSBlock2) &&
                    lcw.getMessage().size() != 72) clearHarrisGps();
                else if(lcw.isValid() && !lcw.isEncrypted() && mHarrisGpsSource != null)
                {
                    if(lcw instanceof LCHarrisTalkerGPSBlock1 block1)
                    {
                        if(mHeldHarrisGPSBlock1 == null)
                        {
                            mHeldHarrisGPSBlock1 = block1;
                            mHeldHarrisGPSBlock1Timestamp = ldu1.getTimestamp();
                        }
                        else if(block1.getOpcodeNumber() != mHeldHarrisGPSBlock1.getOpcodeNumber() ||
                            !block1.getMessage().equals(mHeldHarrisGPSBlock1.getMessage()))
                        {
                            //Competing first parts make the following second part ambiguous.
                            clearHarrisGps();
                        }
                        //An identical repeat does not refresh the two-second assembly lifetime.
                    }
                    else if(lcw instanceof LCHarrisTalkerGPSBlock2 block2 && mHeldHarrisGPSBlock1 != null)
                    {
                        if(block2.getOpcodeNumber() == mHeldHarrisGPSBlock1.getOpcodeNumber() + 1)
                        {
                            LCHarrisTalkerGPSComplete gps = LCHarrisTalkerGPSComplete.create(mHeldHarrisGPSBlock1,
                                block2, ldu1.getTimestamp(), mHarrisGpsSource, mHeldHarrisGPSBlock1Timestamp);
                            clearHarrisGps();
                            if(!dispatch(gps)) return;
                        }
                        else clearHarrisGps();
                    }
                }

            }
            else if(message instanceof LDU2Message ldu2)
            {
                //If we held onto an LDU1 awaiting a source ID extension, then also hold onto this LDU2 and flush them in sequence.
                if(mHeldLDU1Message != null)
                {
                    mHeldLDU2Message = ldu2;
                }
                else
                {
                    dispatch(ldu2);
                }
            }
            else if(message instanceof TDULCMessage tdulc)
            {
                LinkControlWord lcw = tdulc.getLinkControlWord();
                if(lcw.getOpcode() == LinkControlOpcode.MOTOROLA_BASE_STATION_ID)
                {
                    //Carrier metadata can precede voice. Preserve held source extensions and alias assembly.
                    dispatch(tdulc);
                    return;
                }
                //Clear before an extended terminator can be held awaiting its source extension.
                mHarrisTalkerAliasAssembler.reset();
                mHarrisTalkerAliasSource = null;
                clearHarrisGpsContext();
                boolean motorolaTalkerAliasComplete = false;

                if(lcw instanceof IExtendedSourceMessage esm)
                {
                    if(lcw instanceof LCSourceIDExtension sourceIDExtension)
                    {
                        if(!processSourceIDExtension(sourceIDExtension)) return;
                    }
                    else if(esm.isExtensionRequired())
                    {
                        if(!processSourceIDExtension(null)) return;
                        mHeldTDULCMessage = tdulc;
                        return;
                    }
                }

                //Motorola carries the talker alias in the TDULC
                else if(lcw.isValid() && !lcw.isEncrypted() && mMotorolaTalkerAliasAssembler.add(lcw, message.getTimestamp()))
                {
                    motorolaTalkerAliasComplete = true;
                }

                if(!dispatch(tdulc)) return;

                // Dispatch the complete talker alias after the TDULC to ensure correct log sequencing.
                if(motorolaTalkerAliasComplete)
                {
                    dispatch(mMotorolaTalkerAliasAssembler.assemble());
                }
            }
            else if(message instanceof HDUMessage hdu && mHeldTDULCMessage != null)
            {
                //If the last TDULC message was held because it needs an extension that can arrive in the first LDU1,
                //hold onto the intermediate HDU message and send everything (TDU, HDU, LDU) in correct sequence.
                mHeldHDUMessage = hdu;
            }
            else
            {
                //flush any held messages
                if(!processSourceIDExtension(null)) return;
                dispatch(message);
            }
        }
        else
        {
            dispatch(message);
        }
    }

    /**
     * Processes the source extension message and attaches it to any held TDULC or LDU1 with LC messages and flushes any
     * held messages.
     * @param extension to attach to held message(s) or null extension to flush all held messages.
     */
    private boolean processSourceIDExtension(LCSourceIDExtension extension)
    {
        if(mHeldTDULCMessage != null && mHeldTDULCMessage.getLinkControlWord() instanceof IExtendedSourceMessage esm)
        {
            esm.setSourceIDExtension(extension);
            if(!dispatch(mHeldTDULCMessage)) return false;
            mHeldTDULCMessage = null;
            if(!dispatch(mHeldHDUMessage)) return false;
            mHeldHDUMessage = null;
        }

        if(mHeldLDU1Message != null && mHeldLDU1Message.getLinkControlWord() instanceof IExtendedSourceMessage esm)
        {
            esm.setSourceIDExtension(extension);
            if(!dispatch(mHeldLDU1Message)) return false;
            mHeldLDU1Message = null;
            if(!dispatch(mHeldLDU2Message)) return false;
            mHeldLDU2Message = null;
        }
        return isCurrentReception();
    }

    /**
     * Post-process the message for frequency band details.
     * @param message to post process and dispatch
     */
    private boolean dispatch(IMessage message)
    {
        if(!isCurrentReception()) return false;
        if(message == null)
        {
            return true;
        }

        //A protected TSBK has a valid CRC over encrypted opcode and argument fields.  Keep publishing the message so
        //that downstream consumers can account for valid control-channel activity, but never use ciphertext to seed
        //or enrich the frequency plan.
        if(message.isValid() && (!(message instanceof TSBKMessage tsbk) || !tsbk.isEncrypted()) &&
            !(message instanceof LDU1Message) && !(message instanceof TDULCMessage))
        {
            processForFrequencyBands(message);
        }

        //Also process the link control messages for frequency bands.
        if(message.isValid() && message instanceof LDU1Message ldu1 &&
            ldu1.getLinkControlWord() instanceof LinkControlWord lcw && lcw.isValid() && !lcw.isEncrypted())
        {
            observeHarrisTalkerAliasSource(lcw);
            observeHarrisGpsSource(lcw);
            processForFrequencyBands(lcw);
        }
        else if(message.isValid() && message instanceof TDULCMessage tdulc &&
            tdulc.getLinkControlWord() instanceof LinkControlWord lcw && lcw.isValid() && !lcw.isEncrypted())
        {
            processForFrequencyBands(lcw);
        }

        if(mMessageListener != null)
        {
            mMessageListener.receive(message);
        }
        return isCurrentReception();
    }

    /** Source changes delimit proprietary fragments even when no call-ending frame was decoded. */
    private void observeHarrisTalkerAliasSource(LinkControlWord lcw)
    {
        switch(lcw.getOpcode())
        {
            case GROUP_VOICE_CHANNEL_USER, HARRIS_GROUP_VOICE_CHANNEL_USER, MOTOROLA_GROUP_REGROUP_VOICE_CHANNEL_USER,
                TELEPHONE_INTERCONNECT_VOICE_CHANNEL_USER, UNIT_TO_UNIT_VOICE_CHANNEL_USER,
                UNIT_TO_UNIT_VOICE_CHANNEL_USER_EXTENDED -> { }
            default -> { return; }
        }
        for(Identifier identifier: lcw.getIdentifiers())
        {
            if(identifier instanceof RadioIdentifier radio && radio.getForm() == Form.RADIO &&
                radio.getRole() == Role.FROM && radio.isValid())
            {
                ResolvedRadioIdentity previous = ResolvedRadioIdentity.from(mHarrisTalkerAliasSource);
                ResolvedRadioIdentity next = ResolvedRadioIdentity.from(radio);
                if(next == null) continue;
                if(previous == null || !previous.matchesWithinScope(next))
                {
                    mHarrisTalkerAliasAssembler.reset();
                }
                mHarrisTalkerAliasSource = radio;
                return;
            }
        }
        switch(lcw.getOpcode())
        {
            case GROUP_VOICE_CHANNEL_USER, HARRIS_GROUP_VOICE_CHANNEL_USER, MOTOROLA_GROUP_REGROUP_VOICE_CHANNEL_USER,
                TELEPHONE_INTERCONNECT_VOICE_CHANNEL_USER, UNIT_TO_UNIT_VOICE_CHANNEL_USER,
                UNIT_TO_UNIT_VOICE_CHANNEL_USER_EXTENDED ->
            {
                //These LCs explicitly describe the current caller. A missing/zero source is an unknown owner,
                //not permission for later source-less text to borrow the previous radio's anchor.
                mHarrisTalkerAliasAssembler.reset();
                mHarrisTalkerAliasSource = null;
            }
            default -> { }
        }
    }

    /**
     * Clears source-specific NAC, band-plan and fragment history when the RF source changes.
     */
    public synchronized void resetForSourceFrequencyChange()
    {
        mReceptionGeneration++;
        mControlNACAuthority.reset();
        clearSourceState();
    }

    private void clearSourceState()
    {
        mFrequencyBandMap.clear();
        mFrequencyBandConfirmationTracker.reset();
        clearReassemblyState();
    }

    /**
     * Clears partially assembled messages without discarding the frozen source authority or confirmed band plan.
     */
    private void clearReassemblyState()
    {
        mHeldTDULCMessage = null;
        mHeldHDUMessage = null;
        mHeldLDU1Message = null;
        mHeldLDU2Message = null;
        clearHarrisGpsContext();
        mMotorolaTalkerAliasAssembler.reset();
        mHarrisTalkerAliasAssembler.reset();
        mHarrisTalkerAliasSource = null;
        mHarrisTalkerAliasNac = -1;
    }

    /** Only current-user voice LCs may establish GPS ownership; signaling endpoints are not talkers. */
    private void observeHarrisGpsSource(LinkControlWord lcw)
    {
        switch(lcw.getOpcode())
        {
            case GROUP_VOICE_CHANNEL_USER, HARRIS_GROUP_VOICE_CHANNEL_USER, MOTOROLA_GROUP_REGROUP_VOICE_CHANNEL_USER,
                TELEPHONE_INTERCONNECT_VOICE_CHANNEL_USER, UNIT_TO_UNIT_VOICE_CHANNEL_USER,
                UNIT_TO_UNIT_VOICE_CHANNEL_USER_EXTENDED -> { }
            default -> { return; }
        }
        RadioIdentifier source = null;
        Identifier target = null;
        for(Identifier identifier: lcw.getIdentifiers())
        {
            if(identifier instanceof RadioIdentifier radio && radio.getRole() == Role.FROM && radio.isValid())
                source = radio;
            else if(identifier.getRole() == Role.TO) target = identifier;
        }
        var previous = ResolvedRadioIdentity.from(mHarrisGpsSource);
        var next = ResolvedRadioIdentity.from(source);
        if(next == null)
        {
            mMotorolaTalkerAliasAssembler.reset();
            mHarrisTalkerAliasAssembler.reset();
            clearHarrisGpsContext();
            return;
        }
        if(previous == null || !previous.matchesWithinScope(next) ||
            !java.util.Objects.equals(mHarrisGpsTarget, target))
        {
            mMotorolaTalkerAliasAssembler.reset();
            mHarrisTalkerAliasAssembler.reset();
            clearHarrisGps();
        }
        mHarrisGpsSource = source;
        mHarrisGpsTarget = target;
    }

    private void clearHarrisGpsContext()
    {
        clearHarrisGps();
        mHarrisGpsSource = null;
        mHarrisGpsTarget = null;
    }

    private void clearHarrisGps()
    {
        mHeldHarrisGPSBlock1 = null;
        mHeldHarrisGPSBlock1Timestamp = 0;
    }

    /**
     * Captures IDEN_UPDATE messages and attaches them to messages with channel descriptors.
     * @param message to process for frequency band assembly.
     */
    private void processForFrequencyBands(IMessage message)
    {
        if(message instanceof AbstractMessage am)
        {
            processForFrequencyBands(am);
        }
    }

    /**
     * Captures IDEN_UPDATE messages and attaches them to messages with channel descriptors.
     * @param message to process for frequency band assembly.
     */
    private void processForFrequencyBands(AbstractMessage message)
    {
        //Insert frequency band identifier update messages into channel-type messages */
        if(message instanceof IFrequencyBandReceiver receiver)
        {
            List<IChannelDescriptor> channels = receiver.getChannels();

            for(IChannelDescriptor channel : channels)
            {
                P25FrequencyBandValidator.applyFrequencyBands(channel, mFrequencyBandMap);
            }
        }

        //Store band identifiers so that they can be injected into channel type messages
        if(message instanceof IFrequencyBand bandIdentifier)
        {
            processFrequencyBand(bandIdentifier, message.getClass().getSimpleName());
        }
    }

    /**
     * Prepares for disposal of this instance.
     */
    public void dispose()
    {
        resetForSourceFrequencyChange();
        mDecoderStateEventListener = null;
        mMessageListener = null;
    }

    @Override
    public void setDecoderStateListener(Listener<DecoderStateEvent> listener)
    {
        mDecoderStateEventListener = listener;
    }

    @Override
    public void removeDecoderStateListener()
    {
        mDecoderStateEventListener = null;
    }

    /**
     * Sets the message listener to receive the output from this processor.
     * @param listener to receive output messages
     */
    public void setMessageListener(Listener<IMessage> listener)
    {
        mMessageListener = listener;
    }

    /**
     * Clears a registered message listener.
     */
    public void removeMessageListener()
    {
        mMessageListener = null;
    }

    private void processFrequencyBand(IFrequencyBand frequencyBand, String source)
    {
        P25FrequencyBandConfirmationTracker.ObservationResult observation =
            mFrequencyBandConfirmationTracker.observe(mFrequencyBandMap, frequencyBand, "preload".equals(source));

        if(observation.pending())
        {
            return;
        }

        P25FrequencyBandValidator.RegistrationResult result = observation.registration();

        if(result.replaced())
        {
            mLog.warn("P25 P1 frequency band replacing existing source:{} existing:{} with candidate:{}",
                source, P25FrequencyBandValidator.describe(result.existing()),
                P25FrequencyBandValidator.describe(frequencyBand));
        }
        else if(!result.accepted())
        {
            mLog.warn("P25 P1 frequency band rejected source:{} {} correctedBits:{} - {}{}",
                source, P25FrequencyBandValidator.describe(frequencyBand),
                P25FrequencyBandValidator.getCorrectedBitCount(frequencyBand),
                result.rejectReason().getDescription(),
                result.existing() != null ? " existing:" + P25FrequencyBandValidator.describe(result.existing()) : "");
        }
    }

}
