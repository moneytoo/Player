package com.brouken.player;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.media3.common.C;
import androidx.media3.common.Format;
import androidx.media3.common.MimeTypes;
import androidx.media3.common.util.ParsableBitArray;
import androidx.media3.common.util.ParsableByteArray;
import androidx.media3.extractor.Ac3Util;
import androidx.media3.extractor.ExtractorOutput;
import androidx.media3.extractor.TrackOutput;
import androidx.media3.extractor.ts.ElementaryStreamReader;
import androidx.media3.extractor.ts.PesReader;
import androidx.media3.extractor.ts.TsPayloadReader;

import java.util.Arrays;
import java.util.Objects;

/**
 * Reads Blu-ray (HDMV) E-AC-3 audio, which consists of an independent (usually AC-3) frame followed
 * by dependent E-AC-3 frames carrying additional channels. Unlike {@link
 * androidx.media3.extractor.ts.Ac3Reader}, which outputs each syncframe as a separate sample, the
 * frames are combined into a single access unit.
 */
final class BdEac3Reader implements ElementaryStreamReader {

    private static final int HEADER_SIZE = 128;

    private static final int STATE_FINDING_SYNC = 0;
    private static final int STATE_READING_HEADER = 1;
    private static final int STATE_READING_FRAME = 2;

    @Nullable
    private final String language;
    private final @C.RoleFlags int roleFlags;
    private final ParsableBitArray headerBits = new ParsableBitArray();

    private String formatId;
    private TrackOutput output;
    @Nullable
    private Format format;

    private int state;
    private boolean lastByteWas0B;
    private byte[] frame = new byte[HEADER_SIZE];
    private int frameBytesRead;
    private Ac3Util.SyncFrameInfo frameInfo;
    private long pendingPesTimeUs = C.TIME_UNSET;
    private long frameStartTimeUs = C.TIME_UNSET;
    private long timeUs = C.TIME_UNSET;

    private byte[] accessUnit = new byte[0];
    private int accessUnitSize;
    private long accessUnitTimeUs = C.TIME_UNSET;
    @Nullable
    private Ac3Util.SyncFrameInfo accessUnitInfo;
    private int accessUnitChannelCount;
    private boolean accessUnitHasDependentFrames;

    BdEac3Reader(@Nullable String language, @C.RoleFlags int roleFlags) {
        this.language = language;
        this.roleFlags = roleFlags;
    }

    @Override
    public void seek() {
        state = STATE_FINDING_SYNC;
        lastByteWas0B = false;
        pendingPesTimeUs = C.TIME_UNSET;
        frameStartTimeUs = C.TIME_UNSET;
        timeUs = C.TIME_UNSET;
        accessUnitInfo = null;
        accessUnitSize = 0;
    }

    @Override
    public void createTracks(@NonNull ExtractorOutput extractorOutput, @NonNull PesReader.TrackIdGenerator idGenerator) {
        idGenerator.generateNewId();
        formatId = idGenerator.getFormatId();
        output = extractorOutput.track(idGenerator.getTrackId(), C.TRACK_TYPE_AUDIO);
    }

    @Override
    public void packetStarted(long pesTimeUs, @TsPayloadReader.Flags int flags) {
        pendingPesTimeUs = pesTimeUs;
    }

    @Override
    public void consume(@NonNull ParsableByteArray data) {
        while (data.bytesLeft() > 0) {
            switch (state) {
                case STATE_FINDING_SYNC:
                    if (skipToNextSync(data)) {
                        frame[0] = 0x0B;
                        frame[1] = 0x77;
                        frameBytesRead = 2;
                        frameStartTimeUs = pendingPesTimeUs;
                        state = STATE_READING_HEADER;
                    }
                    break;
                case STATE_READING_HEADER:
                    if (continueRead(data, HEADER_SIZE)) {
                        headerBits.reset(frame);
                        frameInfo = Ac3Util.parseAc3SyncframeInfo(headerBits);
                        if (frameInfo.frameSize < HEADER_SIZE) {
                            state = STATE_FINDING_SYNC;
                            break;
                        }
                        if (frame.length < frameInfo.frameSize) {
                            frame = Arrays.copyOf(frame, frameInfo.frameSize);
                        }
                        state = STATE_READING_FRAME;
                    }
                    break;
                case STATE_READING_FRAME:
                    if (continueRead(data, frameInfo.frameSize)) {
                        onFrameRead();
                        state = STATE_FINDING_SYNC;
                    }
                    break;
                default:
                    break;
            }
        }
    }

    @Override
    public void endOfInputReached() {
        outputAccessUnit();
        accessUnitInfo = null;
    }

    private boolean skipToNextSync(ParsableByteArray data) {
        while (data.bytesLeft() > 0) {
            if (!lastByteWas0B) {
                lastByteWas0B = data.readUnsignedByte() == 0x0B;
                continue;
            }
            int secondByte = data.readUnsignedByte();
            if (secondByte == 0x77) {
                lastByteWas0B = false;
                return true;
            }
            lastByteWas0B = secondByte == 0x0B;
        }
        return false;
    }

    private boolean continueRead(ParsableByteArray data, int targetLength) {
        int bytesToRead = Math.min(data.bytesLeft(), targetLength - frameBytesRead);
        data.readBytes(frame, frameBytesRead, bytesToRead);
        frameBytesRead += bytesToRead;
        return frameBytesRead == targetLength;
    }

    private void onFrameRead() {
        if (frameInfo.streamType == Ac3Util.SyncFrameInfo.STREAM_TYPE_TYPE1) {
            if (accessUnitInfo != null) {
                appendFrame();
                accessUnitChannelCount += getDependentFrameExtraChannelCount();
                accessUnitHasDependentFrames = true;
            }
            return;
        }

        outputAccessUnit();

        // A PES timestamp belongs to the first access unit starting in the packet.
        if (frameStartTimeUs != C.TIME_UNSET && frameStartTimeUs == pendingPesTimeUs) {
            timeUs = frameStartTimeUs;
            pendingPesTimeUs = C.TIME_UNSET;
        }
        accessUnitTimeUs = timeUs;
        if (timeUs != C.TIME_UNSET && frameInfo.sampleRate > 0) {
            timeUs += C.MICROS_PER_SECOND * frameInfo.sampleCount / frameInfo.sampleRate;
        }

        accessUnitInfo = frameInfo;
        accessUnitChannelCount = frameInfo.channelCount;
        accessUnitHasDependentFrames = false;
        accessUnitSize = 0;
        appendFrame();
    }

    private void appendFrame() {
        int frameSize = frameInfo.frameSize;
        if (accessUnitSize + frameSize > accessUnit.length) {
            accessUnit = Arrays.copyOf(accessUnit, accessUnitSize + frameSize);
        }
        System.arraycopy(frame, 0, accessUnit, accessUnitSize, frameSize);
        accessUnitSize += frameSize;
    }

    /** Returns the number of channels a dependent frame adds on top of the standard 5.1 locations. */
    private int getDependentFrameExtraChannelCount() {
        ParsableBitArray bits = new ParsableBitArray(frame);
        bits.skipBits(16 + 2 + 3 + 11 + 2 + 2); // syncword, strmtyp, substreamid, frmsiz, fscod, numblkscod
        int acmod = bits.readBits(3);
        bits.skipBits(1 + 5 + 5); // lfeon, bsid, dialnorm
        if (bits.readBit()) { // compre
            bits.skipBits(8);
        }
        if (acmod == 0) {
            bits.skipBits(5); // dialnorm2
            if (bits.readBit()) { // compr2e
                bits.skipBits(8);
            }
        }
        if (!bits.readBit()) { // chanmape
            return 0;
        }

        // Locations 0-4 (L, C, R, Ls, Rs) and 15 (LFE) are part of 5.1. Some locations are pairs.
        int chanmap = bits.readBits(16);
        int extraChannelCount = 0;
        for (int location = 5; location < 15; location++) {
            if ((chanmap & (0x8000 >> location)) != 0) {
                boolean isPair = location == 5 || location == 6 || (location >= 9 && location <= 11) || location == 13;
                extraChannelCount += isPair ? 2 : 1;
            }
        }
        return extraChannelCount;
    }

    private void outputAccessUnit() {
        if (accessUnitInfo == null || accessUnitInfo.mimeType == null || accessUnitTimeUs == C.TIME_UNSET) {
            return;
        }

        String mimeType = accessUnitHasDependentFrames && !MimeTypes.AUDIO_E_AC3_JOC.equals(accessUnitInfo.mimeType)
                ? MimeTypes.AUDIO_E_AC3
                : accessUnitInfo.mimeType;
        maybeOutputFormat(mimeType, accessUnitChannelCount, accessUnitInfo.sampleRate);

        output.sampleData(new ParsableByteArray(accessUnit, accessUnitSize), accessUnitSize);
        output.sampleMetadata(accessUnitTimeUs, C.BUFFER_FLAG_KEY_FRAME, accessUnitSize, 0, null);
    }

    private void maybeOutputFormat(String mimeType, int channelCount, int sampleRate) {
        if (format != null
                && Objects.equals(format.sampleMimeType, mimeType)
                && format.channelCount == channelCount
                && format.sampleRate == sampleRate) {
            return;
        }

        format = new Format.Builder()
                .setId(formatId)
                .setContainerMimeType(MimeTypes.VIDEO_MP2T)
                .setSampleMimeType(mimeType)
                .setChannelCount(channelCount)
                .setSampleRate(sampleRate)
                .setLanguage(language)
                .setRoleFlags(roleFlags)
                .build();
        output.format(format);
    }
}
