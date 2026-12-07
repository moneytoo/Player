package com.brouken.player;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.media3.common.C;
import androidx.media3.common.Format;
import androidx.media3.common.MimeTypes;
import androidx.media3.common.util.ParsableByteArray;
import androidx.media3.extractor.ExtractorOutput;
import androidx.media3.extractor.TrackOutput;
import androidx.media3.extractor.ts.ElementaryStreamReader;
import androidx.media3.extractor.ts.PesReader;
import androidx.media3.extractor.ts.TsPayloadReader;

import java.util.Arrays;

/**
 * Reads Blu-ray (HDMV) LPCM audio. Each PES packet holds a 4 byte header followed by big endian
 * samples, which are converted to little endian PCM in the channel order expected by Android.
 */
final class BdLpcmReader implements ElementaryStreamReader {

    private static final int HEADER_SIZE = 4;

    // Output channel indices for each coded channel, indexed by the header's channel assignment.
    // Coded channels without indices are padding. Output follows the Android channel order
    // (FL, FR, FC, LFE, BL, BR, SL, SR) for the respective channel count.
    private static final int[][][] CHANNEL_MAPS = {
            null,
            {{0}, {}}, // Mono
            null,
            {{0}, {1}}, // Stereo
            {{0}, {1}, {2}, {}}, // L R C
            {{0}, {1}, {2, 3}, {}}, // L R S, surround duplicated to quad
            {{0}, {1}, {2}, {3, 4}}, // L R C S, surround duplicated to 5.0
            {{0}, {1}, {2}, {3}}, // L R Ls Rs
            {{0}, {1}, {2}, {3}, {4}, {}}, // 5.0
            {{0}, {1}, {2}, {4}, {5}, {3}}, // 5.1
            {{0}, {1}, {2}, {6}, {4}, {5}, {7}, {}}, // 7.0, output as 7.1 with silent LFE
            {{0}, {1}, {2}, {6}, {4}, {5}, {7}, {3}}, // 7.1
            null,
            null,
            null,
            null,
    };
    private static final int[] OUTPUT_CHANNEL_COUNTS = {0, 1, 0, 2, 3, 4, 5, 4, 5, 6, 8, 8, 0, 0, 0, 0};

    @Nullable
    private final String language;
    private final @C.RoleFlags int roleFlags;

    private String formatId;
    private TrackOutput output;
    @Nullable
    private Format format;
    private byte[] packetData = new byte[0];
    private int packetSize;
    private long timeUs = C.TIME_UNSET;

    BdLpcmReader(@Nullable String language, @C.RoleFlags int roleFlags) {
        this.language = language;
        this.roleFlags = roleFlags;
    }

    @Override
    public void seek() {
        packetSize = 0;
        timeUs = C.TIME_UNSET;
    }

    @Override
    public void createTracks(@NonNull ExtractorOutput extractorOutput, @NonNull PesReader.TrackIdGenerator idGenerator) {
        idGenerator.generateNewId();
        formatId = idGenerator.getFormatId();
        output = extractorOutput.track(idGenerator.getTrackId(), C.TRACK_TYPE_AUDIO);
    }

    @Override
    public void packetStarted(long pesTimeUs, @TsPayloadReader.Flags int flags) {
        if (pesTimeUs != C.TIME_UNSET) {
            timeUs = pesTimeUs;
        }
        packetSize = 0;
    }

    @Override
    public void consume(@NonNull ParsableByteArray data) {
        int length = data.bytesLeft();
        if (packetSize + length > packetData.length) {
            packetData = Arrays.copyOf(packetData, packetSize + length);
        }
        data.readBytes(packetData, packetSize, length);
        packetSize += length;
    }

    @Override
    public void packetFinished() {
        if (packetSize < HEADER_SIZE || timeUs == C.TIME_UNSET) {
            return;
        }

        int channelAssignment = (packetData[2] & 0xF0) >> 4;
        int sampleRate = getSampleRate(packetData[2] & 0x0F);
        int bitsPerSampleCode = (packetData[3] & 0xC0) >> 6;
        int[][] channelMap = CHANNEL_MAPS[channelAssignment];
        if (channelMap == null || sampleRate == 0 || bitsPerSampleCode == 0) {
            return;
        }

        // 20 bit samples are stored in 24 bit containers.
        int bytesPerSample = bitsPerSampleCode == 1 ? 2 : 3;
        int outputChannelCount = OUTPUT_CHANNEL_COUNTS[channelAssignment];
        int codedFrameSize = channelMap.length * bytesPerSample;
        int outputFrameSize = outputChannelCount * bytesPerSample;
        int frameCount = (packetSize - HEADER_SIZE) / codedFrameSize;
        if (frameCount == 0) {
            return;
        }

        maybeOutputFormat(outputChannelCount, sampleRate,
                bytesPerSample == 2 ? C.ENCODING_PCM_16BIT : C.ENCODING_PCM_24BIT);

        byte[] sample = new byte[frameCount * outputFrameSize];
        for (int frame = 0; frame < frameCount; frame++) {
            int codedFrameOffset = HEADER_SIZE + frame * codedFrameSize;
            int outputFrameOffset = frame * outputFrameSize;
            for (int channel = 0; channel < channelMap.length; channel++) {
                int codedOffset = codedFrameOffset + channel * bytesPerSample;
                for (int outputChannel : channelMap[channel]) {
                    int outputOffset = outputFrameOffset + outputChannel * bytesPerSample;
                    for (int i = 0; i < bytesPerSample; i++) {
                        sample[outputOffset + i] = packetData[codedOffset + bytesPerSample - 1 - i];
                    }
                }
            }
        }

        output.sampleData(new ParsableByteArray(sample), sample.length);
        output.sampleMetadata(timeUs, C.BUFFER_FLAG_KEY_FRAME, sample.length, 0, null);
        timeUs += frameCount * C.MICROS_PER_SECOND / sampleRate;
    }

    private void maybeOutputFormat(int channelCount, int sampleRate, @C.PcmEncoding int pcmEncoding) {
        if (format != null
                && format.channelCount == channelCount
                && format.sampleRate == sampleRate
                && format.pcmEncoding == pcmEncoding) {
            return;
        }

        format = new Format.Builder()
                .setId(formatId)
                .setContainerMimeType(MimeTypes.VIDEO_MP2T)
                .setSampleMimeType(MimeTypes.AUDIO_RAW)
                .setChannelCount(channelCount)
                .setSampleRate(sampleRate)
                .setPcmEncoding(pcmEncoding)
                .setLanguage(language)
                .setRoleFlags(roleFlags)
                .build();
        output.format(format);
    }

    private static int getSampleRate(int sampleRateCode) {
        switch (sampleRateCode) {
            case 1:
                return 48000;
            case 4:
                return 96000;
            case 5:
                return 192000;
            default:
                return 0;
        }
    }
}
