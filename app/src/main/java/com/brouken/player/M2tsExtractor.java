package com.brouken.player;

import android.net.Uri;

import androidx.annotation.NonNull;
import androidx.media3.common.C;
import androidx.media3.extractor.DefaultExtractorsFactory;
import androidx.media3.extractor.Extractor;
import androidx.media3.extractor.ExtractorInput;
import androidx.media3.extractor.ExtractorOutput;
import androidx.media3.extractor.ExtractorsFactory;
import androidx.media3.extractor.PositionHolder;
import androidx.media3.extractor.SeekMap;
import androidx.media3.extractor.SeekPoint;
import androidx.media3.extractor.TrackOutput;
import androidx.media3.extractor.text.SubtitleParser;
import androidx.media3.extractor.ts.TsExtractor;

import java.io.IOException;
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

        Factory(DefaultExtractorsFactory defaultExtractorsFactory) {
            this.defaultExtractorsFactory = defaultExtractorsFactory;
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
            defaultExtractorsFactory.experimentalSetTextTrackTranscodingEnabled(textTrackTranscodingEnabled);
            return this;
        }

        @NonNull
        @Override
        public ExtractorsFactory setSubtitleParserFactory(@NonNull SubtitleParser.Factory subtitleParserFactory) {
            defaultExtractorsFactory.setSubtitleParserFactory(subtitleParserFactory);
            return this;
        }

        private Extractor[] prependM2tsExtractor(Extractor[] extractors) {
            TsExtractor tsExtractor = null;
            for (Extractor extractor : defaultExtractorsFactory.createExtractors()) {
                if (extractor instanceof TsExtractor) {
                    tsExtractor = (TsExtractor) extractor;
                    break;
                }
            }
            if (tsExtractor == null) {
                return extractors;
            }

            Extractor[] result = new Extractor[extractors.length + 1];
            result[0] = new M2tsExtractor(tsExtractor);
            System.arraycopy(extractors, 0, result, 1, extractors.length);
            return result;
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
