package com.streamvault.player;

import androidx.media3.common.C;
import androidx.media3.common.DataReader;
import androidx.media3.common.Format;
import androidx.media3.common.MimeTypes;
import androidx.media3.common.text.Cue;
import androidx.media3.common.util.ParsableByteArray;
import androidx.media3.extractor.DefaultExtractorsFactory;
import androidx.media3.extractor.Extractor;
import androidx.media3.extractor.ExtractorInput;
import androidx.media3.extractor.ExtractorOutput;
import androidx.media3.extractor.PositionHolder;
import androidx.media3.extractor.SeekMap;
import androidx.media3.extractor.TrackOutput;
import androidx.media3.extractor.text.CueDecoder;
import androidx.media3.extractor.text.CuesWithTiming;

import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.BooleanSupplier;

/** Demux local text subtitles with the same Media3 parsers as the player; never decode video. */
@SuppressWarnings("UnsafeOptInUsageError")
public final class LocalCastSubtitleReader {
    private LocalCastSubtitleReader() {}
    private static final int MAX_TRACKS = 12;
    private static final int MAX_BYTES = 4 * 1024 * 1024;
    private static final int MAX_CUES = 20000;

    public static final class Document {
        public final int number;
        public final String language;
        public final String label;
        public final String webVtt;
        Document(int number, String language, String label, String webVtt) {
            this.number = number; this.language = language; this.label = label; this.webVtt = webVtt;
        }
    }

    /** The caller owns the seekable channel and sets a deadline/cancellation policy. */
    public static List<Document> read(FileChannel channel, long offset, long length,
                                      BooleanSupplier cancelled) throws IOException {
        if (offset < 0 || length <= 0 || offset > Long.MAX_VALUE - length
                || channel.size() < offset + length) return new ArrayList<>();
        Input input = new Input(channel, offset, length, cancelled);
        Extractor chosen = null;
        // Restrict to containers we support for downloaded media, and use Media3's
        // default subtitle transcoding (text -> APPLICATION_MEDIA3_CUES).
        for (Extractor candidate : new DefaultExtractorsFactory().createExtractors()) {
            String name = candidate.getClass().getSimpleName();
            if (!name.equals("MatroskaExtractor") && !name.equals("Mp4Extractor")
                    && !name.equals("FragmentedMp4Extractor")) continue;
            try {
                input.seek(0);
                if (candidate.sniff(input)) { chosen = candidate; break; }
            } catch (EOFException ignored) {
                // Try the next container.
            }
        }
        if (chosen == null) return new ArrayList<>();
        Collector output = new Collector();
        try {
            input.seek(0);
            chosen.init(output);
            PositionHolder holder = new PositionHolder();
            while (true) {
                input.check();
                int result = chosen.read(input, holder);
                if (result == Extractor.RESULT_END_OF_INPUT) break;
                if (result == Extractor.RESULT_SEEK) input.seek(holder.position);
                if (output.ended && output.text.isEmpty()) break;
            }
            return output.documents();
        } finally {
            chosen.release();
        }
    }

    private static final class Collector implements ExtractorOutput {
        final Map<Integer, TextOutput> text = new LinkedHashMap<>();
        boolean ended;
        @Override public TrackOutput track(int id, int type) {
            if (type != C.TRACK_TYPE_TEXT || (!text.containsKey(id) && text.size() >= MAX_TRACKS))
                return new SkipOutput();
            TextOutput track = text.get(id);
            if (track == null) { track = new TextOutput(id); text.put(id, track); }
            return track;
        }
        @Override public void endTracks() { ended = true; }
        @Override public void seekMap(SeekMap map) {}
        List<Document> documents() {
            List<Document> result = new ArrayList<>();
            for (TextOutput track : text.values()) {
                Document doc = track.document();
                if (doc != null) result.add(doc);
            }
            return result;
        }
    }

    private static class SkipOutput implements TrackOutput {
        private final byte[] scratch = new byte[4096];
        @Override public void format(Format format) {}
        @Override public int sampleData(DataReader reader, int length, boolean allowEnd, int part)
                throws IOException {
            int count = reader instanceof ExtractorInput
                    ? ((ExtractorInput) reader).skip(length)
                    : reader.read(scratch, 0, Math.min(length, scratch.length));
            if (count == -1 && !allowEnd) throw new EOFException();
            return count;
        }
        @Override public void sampleData(ParsableByteArray data, int length, int part) { data.skipBytes(length); }
        @Override public void sampleMetadata(long timeUs, int flags, int size, int offset, CryptoData crypto) {}
    }

    private static final class Timed {
        final long start;
        long end;
        final String text;
        Timed(long start, long end, String text) { this.start=start; this.end=end; this.text=text; }
    }

    private static final class TextOutput extends SkipOutput {
        private final int id;
        private final ByteArrayOutputStream pending = new ByteArrayOutputStream();
        private final CueDecoder decoder = new CueDecoder();
        private final List<Timed> cues = new ArrayList<>();
        private final byte[] bytes = new byte[8192];
        private Format format;
        private int textBytes;
        private boolean invalid;
        TextOutput(int id) { this.id = id; }
        @Override public void format(Format format) { this.format = format; }
        private boolean usable() {
            return !invalid && format != null && MimeTypes.APPLICATION_MEDIA3_CUES.equals(format.sampleMimeType);
        }
        private void append(byte[] data, int size) {
            if (pending.size() > MAX_BYTES - size) { invalid = true; pending.reset(); }
            else pending.write(data, 0, size);
        }
        @Override public int sampleData(DataReader reader, int length, boolean allowEnd, int part)
                throws IOException {
            if (!usable()) return super.sampleData(reader, length, allowEnd, part);
            int count = reader.read(bytes, 0, Math.min(length, bytes.length));
            if (count == -1 && !allowEnd) throw new EOFException();
            if (count > 0) append(bytes, count);
            return count;
        }
        @Override public void sampleData(ParsableByteArray data, int length, int part) {
            if (!usable()) { data.skipBytes(length); return; }
            int remaining = length;
            while (remaining > 0) {
                int count = Math.min(remaining, bytes.length);
                data.readBytes(bytes, 0, count);
                append(bytes, count);
                remaining -= count;
            }
        }
        @Override public void sampleMetadata(long timeUs, int flags, int size, int offset, CryptoData crypto) {
            if (!usable()) return;
            byte[] data = pending.toByteArray();
            pending.reset();
            int start = data.length - offset - size;
            if (offset < 0 || size < 0 || start < 0 || crypto != null) { invalid = true; return; }
            if (offset > 0) pending.write(data, data.length - offset, offset);
            if (cues.size() >= MAX_CUES || textBytes >= MAX_BYTES) { invalid = true; return; }
            CuesWithTiming decoded = decoder.decode(timeUs, data, start, size);
            long startMs = Math.max(0, (decoded.startTimeUs == C.TIME_UNSET ? timeUs : decoded.startTimeUs) / 1000);
            // MP4 timed text can omit cue duration: the following sample (including an empty
            // sample that clears captions) determines the end of the previous cue.
            if (!cues.isEmpty()) {
                Timed previous = cues.get(cues.size() - 1);
                if (previous.end < 0 && startMs > previous.start) previous.end = startMs;
            }
            StringBuilder text = new StringBuilder();
            for (Cue cue : decoded.cues) {
                if (cue.text == null) continue; // Bitmap subtitles require transcoding, not WebVTT.
                if (text.length() > 0) text.append('\n');
                text.append(cue.text);
            }
            String clean = text.toString().replace("\r\n", "\n").replace('\r', '\n')
                    .replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
                    .replaceAll("\\n[ \\t]*\\n+", "\n").trim();
            if (clean.isEmpty()) return;
            long endMs = decoded.durationUs == C.TIME_UNSET || decoded.durationUs <= 0
                    ? -1 : startMs + decoded.durationUs / 1000;
            if (endMs >= 0 && endMs <= startMs) return;
            textBytes += clean.length();
            cues.add(new Timed(startMs, endMs, clean));
        }
        Document document() {
            if (invalid || cues.isEmpty() || format == null) return null;
            cues.sort(Comparator.comparingLong(c -> c.start));
            StringBuilder vtt = new StringBuilder("WEBVTT\n\n");
            for (Timed cue : cues) {
                vtt.append(time(cue.start)).append(" --> ").append(time(cue.end < 0 ? cue.start + 5000 : cue.end))
                        .append('\n').append(cue.text).append("\n\n");
            }
            return new Document(id, format.language, format.label, vtt.toString());
        }
    }

    private static String time(long ms) {
        return String.format(Locale.ROOT, "%02d:%02d:%02d.%03d",
                ms / 3600000, ms / 60000 % 60, ms / 1000 % 60, ms % 1000);
    }

    /** Random access means skipping a 500 MB video payload costs no read/copy. */
    private static final class Input implements ExtractorInput {
        private final FileChannel channel;
        private final long base, length;
        private final BooleanSupplier cancelled;
        private final byte[] cache = new byte[8192];
        private long cachedAt = -1, position, peek;
        private int cached;
        Input(FileChannel channel, long base, long length, BooleanSupplier cancelled) {
            this.channel=channel; this.base=base; this.length=length; this.cancelled=cancelled;
        }
        void check() throws IOException {
            if (cancelled.getAsBoolean()) throw new IOException("Subtitle extraction stopped");
        }
        void seek(long pos) throws IOException {
            if (pos < 0 || pos > length) throw new EOFException();
            position = peek = pos;
        }
        private int readAt(long at, byte[] target, int offset, int count) throws IOException {
            check();
            if (count == 0) return 0;
            if (at >= length) return -1;
            if (at < cachedAt || at >= cachedAt + cached) {
                cachedAt = at;
                cached = channel.read(ByteBuffer.wrap(cache, 0, (int)Math.min(cache.length, length-at)), base+at);
                if (cached <= 0) throw new EOFException();
            }
            int copied = (int)Math.min(count, cachedAt+cached-at);
            System.arraycopy(cache, (int)(at-cachedAt), target, offset, copied);
            return copied;
        }
        private boolean full(long at, byte[] dst, int off, int count, boolean allowEnd) throws IOException {
            if (count == 0) return true;
            if (at == length && allowEnd) return false;
            if (count > length-at) throw new EOFException();
            int done = 0;
            while (done < count) {
                int read = readAt(at+done,dst,off+done,count-done);
                if (read < 0) throw new EOFException();
                done += read;
            }
            return true;
        }
        @Override public int read(byte[] dst, int off, int count) throws IOException {
            int n=readAt(position,dst,off,count);
            if (n>0) position+=n;
            peek=position; return n;
        }
        @Override public boolean readFully(byte[] dst,int off,int count,boolean allowEnd) throws IOException {
            if (!full(position,dst,off,count,allowEnd)) return false;
            position+=count; peek=position; return true;
        }
        @Override public void readFully(byte[] dst,int off,int count) throws IOException { readFully(dst,off,count,false); }
        @Override public int skip(int count) throws IOException {
            check();
            if (count==0) return 0;
            if (position==length) return -1;
            int n=(int)Math.min(count,length-position); position+=n; peek=position; return n;
        }
        @Override public boolean skipFully(int count,boolean allowEnd) throws IOException {
            check();
            if (count>0 && position==length && allowEnd) return false;
            if (count>length-position) throw new EOFException();
            position+=count; peek=position; return true;
        }
        @Override public void skipFully(int count) throws IOException { skipFully(count,false); }
        @Override public int peek(byte[] dst,int off,int count) throws IOException {
            int n=readAt(peek,dst,off,count); if(n>0) peek+=n; return n;
        }
        @Override public boolean peekFully(byte[] dst,int off,int count,boolean allowEnd) throws IOException {
            if (!full(peek,dst,off,count,allowEnd)) return false;
            peek+=count; return true;
        }
        @Override public void peekFully(byte[] dst,int off,int count) throws IOException { peekFully(dst,off,count,false); }
        @Override public boolean advancePeekPosition(int count,boolean allowEnd) throws IOException {
            check();
            if(count>0 && peek==length && allowEnd) return false;
            if(count>length-peek) throw new EOFException();
            peek+=count; return true;
        }
        @Override public void advancePeekPosition(int count) throws IOException { advancePeekPosition(count,false); }
        @Override public void resetPeekPosition() { peek=position; }
        @Override public long getPeekPosition() { return peek; }
        @Override public long getPosition() { return position; }
        @Override public long getLength() { return length; }
        @Override public <E extends Throwable> void setRetryPosition(long pos,E error) throws E {
            position=peek=pos; throw error;
        }
    }
}
