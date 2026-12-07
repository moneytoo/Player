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

/**
 * Reads Blu-ray (HDMV) Dolby TrueHD audio. These streams interleave PES packets containing TrueHD
 * access units with PES packets containing an embedded AC-3 stream, which is skipped. Like
 * {@link androidx.media3.extractor.TrueHdSampleRechunker}, access units are combined into samples
 * of {@link Ac3Util#TRUEHD_RECHUNK_SAMPLE_COUNT}, as expected for passthrough.
 */
final class BdTrueHdReader implements ElementaryStreamReader {

    // First bytes of the AC-3 sync word. TrueHD access units can't start with them, as that would
    // imply an access unit length far beyond the maximum.
    private static final int AC3_SYNC_BYTE_1 = 0x0B;
    private static final int AC3_SYNC_BYTE_2 = 0x77;

    private static final int MAX_ACCESS_UNIT_SIZE = 0xFFF * 2;
    private static final int MIN_ACCESS_UNIT_SIZE = 4;
    private static final int MAJOR_SYNC_SIZE = 12;
    private static final int FORMAT_SYNC_OFFSET = 4;
    private static final byte[] FORMAT_SYNC = {(byte) 0xF8, 0x72, 0x6F, (byte) 0xBA};
    // Channel counts of the channel arrangement bits (L/R, C, LFE, Ls/Rs, Lvh/Rvh, Lc/Rc, Lrs/Rrs, Cs, Ts,
    // Lsd/Rsd, Lw/Rw, Cvh, LFE2).
    private static final int[] CHANNEL_ARRANGEMENT_COUNTS = {2, 1, 1, 2, 2, 2, 2, 1, 1, 2, 2, 1, 1};

    @Nullable
    private final String language;
    private final @C.RoleFlags int roleFlags;

    private String formatId;
    private TrackOutput output;
    @Nullable
    private Format format;

    private boolean isPacketStart;
    private boolean isTrueHdPacket;
    private long packetTimeUs = C.TIME_UNSET;
    private long pendingPesTimeUs = C.TIME_UNSET;

    private boolean synced;
    private final byte[] accessUnit = new byte[MAX_ACCESS_UNIT_SIZE];
    private int accessUnitBytesRead;
    private int accessUnitSize;
    private long accessUnitStartTimeUs = C.TIME_UNSET;
    private long timeUs = C.TIME_UNSET;
    private int sampleRate;
    private int samplesPerAccessUnit;
    private int channelCount;

    private byte[] chunk = new byte[0];
    private int chunkSize;
    private int chunkAccessUnitCount;
    private long chunkTimeUs = C.TIME_UNSET;

    BdTrueHdReader(@Nullable String language, @C.RoleFlags int roleFlags) {
        this.language = language;
        this.roleFlags = roleFlags;
    }

    @Override
    public void seek() {
        isPacketStart = false;
        isTrueHdPacket = false;
        pendingPesTimeUs = C.TIME_UNSET;
        synced = false;
        accessUnitBytesRead = 0;
        timeUs = C.TIME_UNSET;
        chunkSize = 0;
        chunkAccessUnitCount = 0;
    }

    @Override
    public void createTracks(@NonNull ExtractorOutput extractorOutput, @NonNull PesReader.TrackIdGenerator idGenerator) {
        idGenerator.generateNewId();
        formatId = idGenerator.getFormatId();
        output = extractorOutput.track(idGenerator.getTrackId(), C.TRACK_TYPE_AUDIO);
    }

    @Override
    public void packetStarted(long pesTimeUs, @TsPayloadReader.Flags int flags) {
        packetTimeUs = pesTimeUs;
        isPacketStart = true;
        isTrueHdPacket = false;
    }

    @Override
    public void consume(@NonNull ParsableByteArray data) {
        if (isPacketStart) {
            if (data.bytesLeft() == 0) {
                return;
            }
            isPacketStart = false;
            isTrueHdPacket = !isAc3Packet(data);
            if (isTrueHdPacket) {
                pendingPesTimeUs = packetTimeUs;
            }
        }

        if (!isTrueHdPacket) {
            data.skipBytes(data.bytesLeft());
            return;
        }

        while (data.bytesLeft() > 0) {
            if (synced) {
                readSyncedAccessUnit(data);
            } else {
                findMajorSync(data);
            }
        }
    }

    @Override
    public void packetFinished() {
    }

    @Override
    public void endOfInputReached() {
        outputChunk();
    }

    private static boolean isAc3Packet(ParsableByteArray data) {
        byte[] bytes = data.getData();
        int position = data.getPosition();
        return (bytes[position] & 0xFF) == AC3_SYNC_BYTE_1
                && (data.bytesLeft() < 2 || (bytes[position + 1] & 0xFF) == AC3_SYNC_BYTE_2);
    }

    private void findMajorSync(ParsableByteArray data) {
        if (accessUnitBytesRead == 0) {
            accessUnitStartTimeUs = pendingPesTimeUs;
        }
        if (!continueRead(data, FORMAT_SYNC_OFFSET + FORMAT_SYNC.length)) {
            return;
        }

        if (hasFormatSync()) {
            readAccessUnitSize();
            synced = accessUnitSize >= MAJOR_SYNC_SIZE;
            if (synced) {
                return;
            }
        }
        System.arraycopy(accessUnit, 1, accessUnit, 0, accessUnitBytesRead - 1);
        accessUnitBytesRead--;
    }

    private void readSyncedAccessUnit(ParsableByteArray data) {
        if (accessUnitBytesRead == 0) {
            accessUnitStartTimeUs = pendingPesTimeUs;
        }
        if (accessUnitBytesRead < 2) {
            if (!continueRead(data, 2)) {
                return;
            }
            readAccessUnitSize();
            if (accessUnitSize < MIN_ACCESS_UNIT_SIZE) {
                loseSync();
                return;
            }
        }
        if (!continueRead(data, accessUnitSize)) {
            return;
        }

        if (accessUnitSize >= MAJOR_SYNC_SIZE && hasFormatSync() && !parseMajorSync()) {
            loseSync();
            return;
        }
        onAccessUnitRead();
        accessUnitBytesRead = 0;
    }

    private void readAccessUnitSize() {
        accessUnitSize = (((accessUnit[0] & 0x0F) << 8) | (accessUnit[1] & 0xFF)) * 2;
    }

    private boolean continueRead(ParsableByteArray data, int targetLength) {
        int bytesToRead = Math.min(data.bytesLeft(), targetLength - accessUnitBytesRead);
        data.readBytes(accessUnit, accessUnitBytesRead, bytesToRead);
        accessUnitBytesRead += bytesToRead;
        return accessUnitBytesRead == targetLength;
    }

    private boolean hasFormatSync() {
        for (int i = 0; i < FORMAT_SYNC.length; i++) {
            if (accessUnit[FORMAT_SYNC_OFFSET + i] != FORMAT_SYNC[i]) {
                return false;
            }
        }
        return true;
    }

    private boolean parseMajorSync() {
        ParsableBitArray bits = new ParsableBitArray(accessUnit, accessUnitSize);
        bits.skipBits(64); // access unit header, format_sync
        int sampleRateCode = bits.readBits(4);
        bits.skipBits(4 + 2 + 2); // multichannel types, reserved, channel modifiers
        int sixChannelArrangement = bits.readBits(5);
        bits.skipBits(2); // eight channel presentation modifier
        int eightChannelArrangement = bits.readBits(13);
        if (sampleRateCode == 0x0F) {
            return false;
        }

        int baseSampleRate = (sampleRateCode & 0x08) != 0 ? 44100 : 48000;
        sampleRate = baseSampleRate << (sampleRateCode & 0x07);
        samplesPerAccessUnit = 40 << (sampleRateCode & 0x07);
        channelCount = getChannelCount(eightChannelArrangement != 0 ? eightChannelArrangement : sixChannelArrangement);
        if (channelCount == 0) {
            channelCount = 2;
        }
        return true;
    }

    private static int getChannelCount(int channelArrangement) {
        int count = 0;
        for (int i = 0; i < CHANNEL_ARRANGEMENT_COUNTS.length; i++) {
            if ((channelArrangement & (1 << i)) != 0) {
                count += CHANNEL_ARRANGEMENT_COUNTS[i];
            }
        }
        return count;
    }

    private void loseSync() {
        synced = false;
        accessUnitBytesRead = 0;
        chunkSize = 0;
        chunkAccessUnitCount = 0;
    }

    private void onAccessUnitRead() {
        // A PES timestamp belongs to the first access unit starting in the packet.
        if (accessUnitStartTimeUs != C.TIME_UNSET && accessUnitStartTimeUs == pendingPesTimeUs) {
            timeUs = accessUnitStartTimeUs;
            pendingPesTimeUs = C.TIME_UNSET;
        }
        if (timeUs == C.TIME_UNSET) {
            return;
        }

        if (chunkAccessUnitCount == 0) {
            chunkTimeUs = timeUs;
        }
        if (chunkSize + accessUnitSize > chunk.length) {
            chunk = Arrays.copyOf(chunk, chunkSize + accessUnitSize);
        }
        System.arraycopy(accessUnit, 0, chunk, chunkSize, accessUnitSize);
        chunkSize += accessUnitSize;
        chunkAccessUnitCount++;
        timeUs += C.MICROS_PER_SECOND * samplesPerAccessUnit / sampleRate;

        if (chunkAccessUnitCount == Ac3Util.TRUEHD_RECHUNK_SAMPLE_COUNT) {
            outputChunk();
        }
    }

    private void outputChunk() {
        if (chunkAccessUnitCount == 0) {
            return;
        }

        maybeOutputFormat();
        output.sampleData(new ParsableByteArray(chunk, chunkSize), chunkSize);
        output.sampleMetadata(chunkTimeUs, C.BUFFER_FLAG_KEY_FRAME, chunkSize, 0, null);

        chunkSize = 0;
        chunkAccessUnitCount = 0;
    }

    private void maybeOutputFormat() {
        if (format != null && format.channelCount == channelCount && format.sampleRate == sampleRate) {
            return;
        }

        format = new Format.Builder()
                .setId(formatId)
                .setContainerMimeType(MimeTypes.VIDEO_MP2T)
                .setSampleMimeType(MimeTypes.AUDIO_TRUEHD)
                .setChannelCount(channelCount)
                .setSampleRate(sampleRate)
                .setLanguage(language)
                .setRoleFlags(roleFlags)
                .build();
        output.format(format);
    }
}
