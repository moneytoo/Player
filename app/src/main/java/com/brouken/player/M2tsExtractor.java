package com.brouken.player;

import android.net.Uri;
import android.util.SparseArray;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.media3.common.C;
import androidx.media3.common.MimeTypes;
import androidx.media3.common.ParserException;
import androidx.media3.common.util.ParsableByteArray;
import androidx.media3.common.util.TimestampAdjuster;
import androidx.media3.extractor.DefaultExtractorsFactory;
import androidx.media3.extractor.Extractor;
import androidx.media3.extractor.ExtractorInput;
import androidx.media3.extractor.ExtractorOutput;
import androidx.media3.extractor.ExtractorsFactory;
import androidx.media3.extractor.PositionHolder;
import androidx.media3.extractor.SeekMap;
import androidx.media3.extractor.SeekPoint;
import androidx.media3.extractor.TrackOutput;
import androidx.media3.extractor.text.DefaultSubtitleParserFactory;
import androidx.media3.extractor.text.SubtitleParser;
import androidx.media3.extractor.ts.Ac3Reader;
import androidx.media3.extractor.ts.DefaultTsPayloadReaderFactory;
import androidx.media3.extractor.ts.ElementaryStreamReader;
import androidx.media3.extractor.ts.PesReader;
import androidx.media3.extractor.ts.TsExtractor;
import androidx.media3.extractor.ts.TsPayloadReader;

import java.io.IOException;
import java.util.Collections;
import java.util.List;
import java.util.Map;

/**
 * Extracts BDAV MPEG-2 transport streams (.m2ts/.mts), which use 192 byte packets consisting of a
 * 4 byte TP_extra_header followed by a regular 188 byte TS packet. The headers are stripped and
 * the remaining stream is handed to a {@link TsExtractor}, translating positions between both.
 */
final class M2tsExtractor implements Extractor {

    private static final int M2TS_HEADER_SIZE = 4;
    private static final int M2TS_PACKET_SIZE = M2TS_HEADER_SIZE + TsExtractor.TS_PACKET_SIZE;
    private static final int SNIFF_PACKET_COUNT = 5;

    private final TsExtractor tsExtractor;

    M2tsExtractor(TsExtractor tsExtractor) {
        this.tsExtractor = tsExtractor;
    }

    @Override
    public boolean sniff(ExtractorInput input) throws IOException {
        byte[] buffer = new byte[M2TS_PACKET_SIZE * SNIFF_PACKET_COUNT];
        input.peekFully(buffer, 0, buffer.length);

        for (int i = 0; i < SNIFF_PACKET_COUNT; i++) {
            if (buffer[i * M2TS_PACKET_SIZE + M2TS_HEADER_SIZE] != TsExtractor.TS_SYNC_BYTE) {
                return false;
            }
        }
        return true;
    }

    @Override
    public void init(ExtractorOutput output) {
        tsExtractor.init(new M2tsExtractorOutput(output));
    }

    @Override
    public int read(ExtractorInput input, PositionHolder seekPosition) throws IOException {
        int result = tsExtractor.read(new M2tsExtractorInput(input), seekPosition);
        if (result == RESULT_SEEK) {
            seekPosition.position = toM2tsPosition(seekPosition.position);
        }
        return result;
    }

    @Override
    public void seek(long position, long timeUs) {
        tsExtractor.seek(toTsPosition(position), timeUs);
    }

    @Override
    public void release() {
        tsExtractor.release();
    }

    private static long toTsPosition(long m2tsPosition) {
        long packetIndex = m2tsPosition / M2TS_PACKET_SIZE;
        long offsetInPacket = m2tsPosition % M2TS_PACKET_SIZE;
        return packetIndex * TsExtractor.TS_PACKET_SIZE + Math.max(0, offsetInPacket - M2TS_HEADER_SIZE);
    }

    private static long toM2tsPosition(long tsPosition) {
        long packetIndex = tsPosition / TsExtractor.TS_PACKET_SIZE;
        long offsetInPacket = tsPosition % TsExtractor.TS_PACKET_SIZE;
        return packetIndex * M2TS_PACKET_SIZE + (offsetInPacket == 0 ? 0 : M2TS_HEADER_SIZE + offsetInPacket);
    }

    private static int bytesLeftInPacket(long m2tsPosition) {
        return (int) (M2TS_PACKET_SIZE - m2tsPosition % M2TS_PACKET_SIZE);
    }

    /** Wraps a {@link DefaultExtractorsFactory}, prepending an {@link M2tsExtractor} that shares its TS configuration. */
    static final class Factory implements ExtractorsFactory {

        private final DefaultExtractorsFactory defaultExtractorsFactory;
        private final @DefaultTsPayloadReaderFactory.Flags int tsFlags;
        private final int tsTimestampSearchBytes;
        private SubtitleParser.Factory subtitleParserFactory = new DefaultSubtitleParserFactory();
        private boolean textTrackTranscodingEnabled = true;

        Factory(@DefaultTsPayloadReaderFactory.Flags int tsFlags, int tsTimestampSearchBytes) {
            this.tsFlags = tsFlags;
            this.tsTimestampSearchBytes = tsTimestampSearchBytes;
            defaultExtractorsFactory = new DefaultExtractorsFactory()
                    .setTsExtractorFlags(tsFlags)
                    .setTsExtractorTimestampSearchBytes(tsTimestampSearchBytes);
        }

        @NonNull
        @Override
        public Extractor[] createExtractors() {
            return prependM2tsExtractor(defaultExtractorsFactory.createExtractors());
        }

        @NonNull
        @Override
        public Extractor[] createExtractors(@NonNull Uri uri, @NonNull Map<String, List<String>> responseHeaders) {
            return prependM2tsExtractor(defaultExtractorsFactory.createExtractors(uri, responseHeaders));
        }

        @NonNull
        @Override
        @SuppressWarnings("deprecation")
        public ExtractorsFactory experimentalSetTextTrackTranscodingEnabled(boolean textTrackTranscodingEnabled) {
            this.textTrackTranscodingEnabled = textTrackTranscodingEnabled;
            defaultExtractorsFactory.experimentalSetTextTrackTranscodingEnabled(textTrackTranscodingEnabled);
            return this;
        }

        @NonNull
        @Override
        public ExtractorsFactory setSubtitleParserFactory(@NonNull SubtitleParser.Factory subtitleParserFactory) {
            this.subtitleParserFactory = subtitleParserFactory;
            defaultExtractorsFactory.setSubtitleParserFactory(subtitleParserFactory);
            return this;
        }

        private Extractor[] prependM2tsExtractor(Extractor[] extractors) {
            TsExtractor tsExtractor = new TsExtractor(
                    TsExtractor.MODE_SINGLE_PMT,
                    textTrackTranscodingEnabled ? 0 : TsExtractor.FLAG_EMIT_RAW_SUBTITLE_DATA,
                    subtitleParserFactory,
                    new TimestampAdjuster(0),
                    new HdmvTsPayloadReaderFactory(new DefaultTsPayloadReaderFactory(tsFlags, Collections.emptyList())),
                    tsTimestampSearchBytes);

            Extractor[] result = new Extractor[extractors.length + 1];
            result[0] = new M2tsExtractor(tsExtractor);
            System.arraycopy(extractors, 0, result, 1, extractors.length);
            return result;
        }
    }

    /**
     * Adds support for Blu-ray (HDMV) audio stream types, which differ from the ones used in regular
     * transport streams. TrueHD isn't supported by the TS readers, so its embedded AC-3 core is used.
     */
    private static final class HdmvTsPayloadReaderFactory implements TsPayloadReader.Factory {

        private static final int STREAM_TYPE_LPCM = 0x80;
        private static final int STREAM_TYPE_TRUEHD = 0x83;
        private static final int STREAM_TYPE_E_AC3 = 0x84;
        private static final int STREAM_TYPE_DTS_HD_HRA = 0x85;
        private static final int STREAM_TYPE_DTS_HD_MA = 0x86;
        private static final int STREAM_TYPE_SECONDARY_E_AC3 = 0xA1;
        private static final int STREAM_TYPE_SECONDARY_DTS_HD = 0xA2;

        private final DefaultTsPayloadReaderFactory defaultFactory;

        HdmvTsPayloadReaderFactory(DefaultTsPayloadReaderFactory defaultFactory) {
            this.defaultFactory = defaultFactory;
        }

        @NonNull
        @Override
        public SparseArray<TsPayloadReader> createInitialPayloadReaders() {
            return defaultFactory.createInitialPayloadReaders();
        }

        @Nullable
        @Override
        public TsPayloadReader createPayloadReader(int streamType, @NonNull TsPayloadReader.EsInfo esInfo) {
            switch (streamType) {
                case STREAM_TYPE_LPCM:
                    return new PesReader(new BdLpcmReader(esInfo.language, esInfo.getRoleFlags()));
                case STREAM_TYPE_TRUEHD:
                    return new PesReader(new Ac3CoreReader(
                            new Ac3Reader(esInfo.language, esInfo.getRoleFlags(), MimeTypes.VIDEO_MP2T)));
                case STREAM_TYPE_E_AC3:
                case STREAM_TYPE_SECONDARY_E_AC3:
                    return defaultFactory.createPayloadReader(TsExtractor.TS_STREAM_TYPE_E_AC3, esInfo);
                case STREAM_TYPE_DTS_HD_HRA:
                case STREAM_TYPE_DTS_HD_MA:
                case STREAM_TYPE_SECONDARY_DTS_HD:
                    return defaultFactory.createPayloadReader(TsExtractor.TS_STREAM_TYPE_DTS_HD, esInfo);
                default:
                    return defaultFactory.createPayloadReader(streamType, esInfo);
            }
        }
    }

    /**
     * Blu-ray TrueHD streams interleave PES packets containing TrueHD access units with PES packets
     * containing AC-3 frames. Only the latter are passed on to the wrapped {@link Ac3Reader}.
     */
    private static final class Ac3CoreReader implements ElementaryStreamReader {

        // First byte of the AC-3 sync word. TrueHD access units can't start with it, as that would
        // imply an access unit length far beyond the maximum.
        private static final int AC3_SYNC_BYTE = 0x0B;

        private final Ac3Reader ac3Reader;
        private boolean isPacketStart;
        private boolean isAc3Packet;
        private long pesTimeUs;
        private @TsPayloadReader.Flags int flags;

        Ac3CoreReader(Ac3Reader ac3Reader) {
            this.ac3Reader = ac3Reader;
        }

        @Override
        public void seek() {
            ac3Reader.seek();
        }

        @Override
        public void createTracks(@NonNull ExtractorOutput extractorOutput, @NonNull PesReader.TrackIdGenerator idGenerator) {
            ac3Reader.createTracks(extractorOutput, idGenerator);
        }

        @Override
        public void packetStarted(long pesTimeUs, @TsPayloadReader.Flags int flags) {
            this.pesTimeUs = pesTimeUs;
            this.flags = flags;
            isPacketStart = true;
            isAc3Packet = false;
        }

        @Override
        public void consume(@NonNull ParsableByteArray data) throws ParserException {
            if (isPacketStart) {
                if (data.bytesLeft() == 0) {
                    return;
                }
                isPacketStart = false;
                isAc3Packet = data.peekUnsignedByte() == AC3_SYNC_BYTE;
                if (isAc3Packet) {
                    ac3Reader.packetStarted(pesTimeUs, flags);
                }
            }

            if (isAc3Packet) {
                ac3Reader.consume(data);
            } else {
                data.skipBytes(data.bytesLeft());
            }
        }

        @Override
        public void packetFinished() {
            if (isAc3Packet) {
                ac3Reader.packetFinished();
            }
        }

        @Override
        public void endOfInputReached() {
            ac3Reader.endOfInputReached();
        }
    }

    /** Exposes an M2TS input as a plain TS input by skipping the 4 byte header of each packet. */
    private static final class M2tsExtractorInput implements ExtractorInput {

        private final ExtractorInput input;

        M2tsExtractorInput(ExtractorInput input) {
            this.input = input;
        }

        private boolean skipHeaderForRead(boolean allowEndOfInput) throws IOException {
            int offsetInPacket = (int) (input.getPosition() % M2TS_PACKET_SIZE);
            return offsetInPacket >= M2TS_HEADER_SIZE
                    || input.skipFully(M2TS_HEADER_SIZE - offsetInPacket, allowEndOfInput);
        }

        private boolean skipHeaderForPeek(boolean allowEndOfInput) throws IOException {
            int offsetInPacket = (int) (input.getPeekPosition() % M2TS_PACKET_SIZE);
            return offsetInPacket >= M2TS_HEADER_SIZE
                    || input.advancePeekPosition(M2TS_HEADER_SIZE - offsetInPacket, allowEndOfInput);
        }

        @Override
        public int read(@NonNull byte[] buffer, int offset, int length) throws IOException {
            if (length == 0) {
                return 0;
            }
            if (!skipHeaderForRead(true)) {
                return C.RESULT_END_OF_INPUT;
            }
            return input.read(buffer, offset, Math.min(length, bytesLeftInPacket(input.getPosition())));
        }

        @Override
        public boolean readFully(@NonNull byte[] target, int offset, int length, boolean allowEndOfInput) throws IOException {
            int done = 0;
            while (done < length) {
                boolean allowEnd = allowEndOfInput && done == 0;
                if (!skipHeaderForRead(allowEnd)) {
                    return false;
                }
                int chunk = Math.min(length - done, bytesLeftInPacket(input.getPosition()));
                if (!input.readFully(target, offset + done, chunk, allowEnd)) {
                    return false;
                }
                done += chunk;
            }
            return true;
        }

        @Override
        public void readFully(@NonNull byte[] target, int offset, int length) throws IOException {
            readFully(target, offset, length, false);
        }

        @Override
        public int skip(int length) throws IOException {
            if (length == 0) {
                return 0;
            }
            if (!skipHeaderForRead(true)) {
                return C.RESULT_END_OF_INPUT;
            }
            return input.skip(Math.min(length, bytesLeftInPacket(input.getPosition())));
        }

        @Override
        public boolean skipFully(int length, boolean allowEndOfInput) throws IOException {
            int done = 0;
            while (done < length) {
                boolean allowEnd = allowEndOfInput && done == 0;
                if (!skipHeaderForRead(allowEnd)) {
                    return false;
                }
                int chunk = Math.min(length - done, bytesLeftInPacket(input.getPosition()));
                if (!input.skipFully(chunk, allowEnd)) {
                    return false;
                }
                done += chunk;
            }
            return true;
        }

        @Override
        public void skipFully(int length) throws IOException {
            skipFully(length, false);
        }

        @Override
        public int peek(@NonNull byte[] target, int offset, int length) throws IOException {
            if (length == 0) {
                return 0;
            }
            if (!skipHeaderForPeek(true)) {
                return C.RESULT_END_OF_INPUT;
            }
            return input.peek(target, offset, Math.min(length, bytesLeftInPacket(input.getPeekPosition())));
        }

        @Override
        public boolean peekFully(@NonNull byte[] target, int offset, int length, boolean allowEndOfInput) throws IOException {
            int done = 0;
            while (done < length) {
                boolean allowEnd = allowEndOfInput && done == 0;
                if (!skipHeaderForPeek(allowEnd)) {
                    return false;
                }
                int chunk = Math.min(length - done, bytesLeftInPacket(input.getPeekPosition()));
                if (!input.peekFully(target, offset + done, chunk, allowEnd)) {
                    return false;
                }
                done += chunk;
            }
            return true;
        }

        @Override
        public void peekFully(@NonNull byte[] target, int offset, int length) throws IOException {
            peekFully(target, offset, length, false);
        }

        @Override
        public boolean advancePeekPosition(int length, boolean allowEndOfInput) throws IOException {
            int done = 0;
            while (done < length) {
                boolean allowEnd = allowEndOfInput && done == 0;
                if (!skipHeaderForPeek(allowEnd)) {
                    return false;
                }
                int chunk = Math.min(length - done, bytesLeftInPacket(input.getPeekPosition()));
                if (!input.advancePeekPosition(chunk, allowEnd)) {
                    return false;
                }
                done += chunk;
            }
            return true;
        }

        @Override
        public void advancePeekPosition(int length) throws IOException {
            advancePeekPosition(length, false);
        }

        @Override
        public void resetPeekPosition() {
            input.resetPeekPosition();
        }

        @Override
        public long getPeekPosition() {
            return toTsPosition(input.getPeekPosition());
        }

        @Override
        public long getPosition() {
            return toTsPosition(input.getPosition());
        }

        @Override
        public long getLength() {
            long length = input.getLength();
            return length == C.LENGTH_UNSET ? C.LENGTH_UNSET : toTsPosition(length);
        }

        @Override
        public <E extends Throwable> void setRetryPosition(long position, E e) throws E {
            input.setRetryPosition(toM2tsPosition(position), e);
        }
    }

    /** Translates seek positions reported by the {@link TsExtractor} back to M2TS positions. */
    private static final class M2tsExtractorOutput implements ExtractorOutput {

        private final ExtractorOutput output;

        M2tsExtractorOutput(ExtractorOutput output) {
            this.output = output;
        }

        @NonNull
        @Override
        public TrackOutput track(int id, int type) {
            return output.track(id, type);
        }

        @Override
        public void endTracks() {
            output.endTracks();
        }

        @Override
        public void seekMap(@NonNull SeekMap seekMap) {
            output.seekMap(new M2tsSeekMap(seekMap));
        }
    }

    private static final class M2tsSeekMap implements SeekMap {

        private final SeekMap seekMap;

        M2tsSeekMap(SeekMap seekMap) {
            this.seekMap = seekMap;
        }

        private static SeekPoint toM2tsSeekPoint(SeekPoint seekPoint) {
            return new SeekPoint(seekPoint.timeUs, toM2tsPosition(seekPoint.position));
        }

        @Override
        public boolean isSeekable() {
            return seekMap.isSeekable();
        }

        @Override
        public long getDurationUs() {
            return seekMap.getDurationUs();
        }

        @NonNull
        @Override
        public SeekPoints getSeekPoints(long timeUs) {
            SeekPoints seekPoints = seekMap.getSeekPoints(timeUs);
            return new SeekPoints(toM2tsSeekPoint(seekPoints.first), toM2tsSeekPoint(seekPoints.second));
        }
    }
}
