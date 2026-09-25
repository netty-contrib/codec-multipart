/*
 * Copyright 2025 The Netty Project
 *
 * The Netty Project licenses this file to you under the Apache License,
 * version 2.0 (the "License"); you may not use this file except in compliance
 * with the License. You may obtain a copy of the License at:
 *
 *   https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS, WITHOUT
 * WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied. See the
 * License for the specific language governing permissions and limitations
 * under the License.
 */
package io.netty.contrib.multipart;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.CompositeByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.handler.codec.http.HttpHeaderNames;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ThreadLocalRandom;
import java.util.stream.Stream;

class UrlEncodedDecoderTest {
    private void expectField(PostBodyDecoder decoder, String name, String value) {
        Assertions.assertEquals(PostBodyDecoder.Event.BEGIN_FIELD, decoder.next());

        Assertions.assertEquals(PostBodyDecoder.Event.HEADER, decoder.next());
        Assertions.assertEquals(HttpHeaderNames.CONTENT_DISPOSITION, decoder.headerName());
        var cd = Assertions.assertInstanceOf(ContentDisposition.class, decoder.parsedHeaderValue());
        Assertions.assertEquals(name, cd.name());
        Assertions.assertNull(cd.fileName());

        Assertions.assertEquals(PostBodyDecoder.Event.HEADERS_COMPLETE, decoder.next());

        PostBodyDecoder.Event next = decoder.next();

        if (next == PostBodyDecoder.Event.CONTENT) {
            Assertions.assertEquals(PostBodyDecoder.Event.CONTENT, next);
            Assertions.assertEquals(value, decoder.decodedContentString());
            next = decoder.next();
        } else {
            //noinspection MisorderedAssertEqualsArguments
            Assertions.assertEquals(value, "");
        }

        Assertions.assertEquals(PostBodyDecoder.Event.FIELD_COMPLETE, next);
    }

    @Test
    public void simple() {
        try (PostBodyDecoder decoder = PostBodyDecoder.builder().forUrlEncodedData()) {
            decoder.add(Unpooled.copiedBuffer("foo=bar&fizz=buzz", StandardCharsets.UTF_8));
            decoder.endInput();

            expectField(decoder, "foo", "bar");
            expectField(decoder, "fizz", "buzz");
            Assertions.assertNull(decoder.next());
        }
    }

    @Test
    public void decodePlus() {
        try (PostBodyDecoder decoder = PostBodyDecoder.builder().forUrlEncodedData()) {
            decoder.add(Unpooled.copiedBuffer("foo=xyz+abc", StandardCharsets.UTF_8));
            decoder.endInput();

            expectField(decoder, "foo", "xyz abc");
            Assertions.assertNull(decoder.next());
        }
    }

    @Test
    public void decodePercent() {
        try (PostBodyDecoder decoder = PostBodyDecoder.builder().forUrlEncodedData()) {
            decoder.add(Unpooled.copiedBuffer("foo=xyz%20abc", StandardCharsets.UTF_8));
            decoder.endInput();

            expectField(decoder, "foo", "xyz abc");
            Assertions.assertNull(decoder.next());
        }
    }

    @Test
    public void special() {
        try (PostBodyDecoder decoder = PostBodyDecoder.builder().forUrlEncodedData()) {
            decoder.add(Unpooled.copiedBuffer("foo", StandardCharsets.UTF_8));
            decoder.endInput();

            expectField(decoder, "foo", "");
            Assertions.assertNull(decoder.next());
        }
    }

    @Test
    public void spacesNoValue() {
        // the url spec does not require stripping spaces: https://url.spec.whatwg.org/#urlencoded-parsing
        try (PostBodyDecoder decoder = PostBodyDecoder.builder().forUrlEncodedData()) {
            decoder.add(Unpooled.copiedBuffer("    ", StandardCharsets.UTF_8));
            decoder.endInput();

            expectField(decoder, "    ", "");
            Assertions.assertNull(decoder.next());
        }
    }

    @Test
    public void spacesValue() {
        // the url spec does not require stripping spaces: https://url.spec.whatwg.org/#urlencoded-parsing
        try (PostBodyDecoder decoder = PostBodyDecoder.builder().forUrlEncodedData()) {
            decoder.add(Unpooled.copiedBuffer("    =   ", StandardCharsets.UTF_8));
            decoder.endInput();

            expectField(decoder, "    ", "   ");
            Assertions.assertNull(decoder.next());
        }
    }

    private void expectFooBar(PostBodyDecoder decoder, ByteBuf first) {
        decoder.add(first);
        decoder.add(Unpooled.copiedBuffer("ar&fizz=buzz", StandardCharsets.UTF_8));
        decoder.endInput();

        expectField(decoder, "foo", "bar");
        expectField(decoder, "fizz", "buzz");
        Assertions.assertNull(decoder.next());
    }

    @Test
    public void wrappedFirstBuffer() {
        try (PostBodyDecoder decoder = PostBodyDecoder.builder().forUrlEncodedData()) {
            expectFooBar(decoder, Unpooled.wrappedBuffer("foo=b".getBytes(StandardCharsets.UTF_8)));
        }
    }

    @Test
    public void sliceFirstBuffer() {
        ByteBuf full = Unpooled.copiedBuffer("foo=bxyz", StandardCharsets.UTF_8);
        try (PostBodyDecoder decoder = PostBodyDecoder.builder().forUrlEncodedData()) {
            expectFooBar(decoder, full.retainedSlice(0, 5));
            Assertions.assertEquals("foo=bxyz", full.toString(StandardCharsets.UTF_8));
        } finally {
            full.release();
        }
    }

    @Test
    public void readOnlyFirstBuffer() {
        try (PostBodyDecoder decoder = PostBodyDecoder.builder().forUrlEncodedData()) {
            expectFooBar(decoder, Unpooled.copiedBuffer("foo=b", StandardCharsets.UTF_8).asReadOnly());
        }
    }

    @Test
    public void callerBufferNotModified() {
        ByteBuf first = Unpooled.buffer(64).writeBytes("foo=b".getBytes(StandardCharsets.UTF_8));
        try (PostBodyDecoder decoder = PostBodyDecoder.builder().forUrlEncodedData()) {
            expectFooBar(decoder, first.retain());
            Assertions.assertEquals(5, first.writerIndex());
            Assertions.assertEquals("foo=b", first.toString(0, 5, StandardCharsets.UTF_8));
            // spare capacity must not have been written to either
            Assertions.assertEquals(0, first.getByte(5));
        } finally {
            first.release();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"foo=b%41r", "f%41o=bar", "f%41o=b%41r", "foo=b+r", "f+o=bar", "f%41o=b+r&x%41=y%41"})
    public void percentDecodingDoesNotModifyCallerBuffer(String input) {
        ByteBuf first = Unpooled.copiedBuffer(input, StandardCharsets.UTF_8);
        try (PostBodyDecoder decoder = PostBodyDecoder.builder().forUrlEncodedData()) {
            decoder.add(first.retain());
            decoder.endInput();
            drainAndDecode(decoder);
            Assertions.assertEquals(input.length(), first.writerIndex());
            Assertions.assertEquals(input, first.toString(0, input.length(), StandardCharsets.UTF_8));
        } finally {
            first.release();
        }
    }

    @Test
    public void callerCompositeBufferNotModified() {
        CompositeByteBuf first = Unpooled.compositeBuffer();
        first.addComponent(true, Unpooled.copiedBuffer("foo", StandardCharsets.UTF_8));
        first.addComponent(true, Unpooled.copiedBuffer("=b", StandardCharsets.UTF_8));
        try (PostBodyDecoder decoder = PostBodyDecoder.builder().forUrlEncodedData()) {
            // pass the composite itself (not a duplicate) so that the decoder sees a CompositeByteBuf
            expectFooBar(decoder, first.retain());
            Assertions.assertEquals(2, first.numComponents());
            Assertions.assertEquals(5, first.writerIndex());
            Assertions.assertEquals("foo=b", first.toString(0, 5, StandardCharsets.UTF_8));
        } finally {
            first.release();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"foo=b%41r", "f%41o=bar", "foo=b+r", "f+o=bar", "f%41o=b+r&x%41=y%41"})
    public void percentDecodingDoesNotModifyCallerBufferWithoutEof(String input) {
        // without endInput, an unterminated value is handed out as the whole remaining input buffer
        ByteBuf first = Unpooled.copiedBuffer(input, StandardCharsets.UTF_8);
        try (PostBodyDecoder decoder = PostBodyDecoder.builder().forUrlEncodedData()) {
            decoder.add(first.retain());
            drainAndDecode(decoder);
            Assertions.assertEquals(input.length(), first.writerIndex());
            Assertions.assertEquals(input, first.toString(0, input.length(), StandardCharsets.UTF_8));
        } finally {
            first.release();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"foo=b%41r", "f%41o=bar", "foo=b+r", "f+o=bar", "f%41o=b+r&x%41=y%41"})
    public void percentDecodingReadOnlyBuffer(String input) {
        try (PostBodyDecoder decoder = PostBodyDecoder.builder().forUrlEncodedData()) {
            decoder.add(Unpooled.copiedBuffer(input, StandardCharsets.UTF_8).asReadOnly());
            decoder.endInput();
            drainAndDecode(decoder);
        }
    }

    @Test
    public void percentDecodingReadOnlyBufferValues() {
        try (PostBodyDecoder decoder = PostBodyDecoder.builder().forUrlEncodedData()) {
            decoder.add(Unpooled.copiedBuffer("f%41o=b%41r&x+y=1+2", StandardCharsets.UTF_8).asReadOnly());
            decoder.endInput();

            expectField(decoder, "fAo", "bAr");
            expectField(decoder, "x y", "1 2");
            Assertions.assertNull(decoder.next());
        }
    }

    private static void drainAndDecode(PostBodyDecoder decoder) {
        PostBodyDecoder.Event event;
        while ((event = decoder.next()) != null) {
            if (event == PostBodyDecoder.Event.HEADER) {
                Assertions.assertNotNull(decoder.parsedHeaderValue());
            } else if (event == PostBodyDecoder.Event.CONTENT) {
                decoder.decodedContent().release();
            }
        }
    }

    @Test
    public void bufferCompaction() throws IOException {
        byte[] fullData = new byte[10 * 1024 * 1024];
        for (int i = 0; i < fullData.length; i++) {
            // avoid *valid* escape sequences, but we still need some invalid ones to trigger buffering behavior
            int c = ThreadLocalRandom.current().nextInt('f', 'z' + 1);
            if (c == 'f') {
                c = '%';
            }
            fullData[i] = (byte) c;
        }

        MultipartDecoderTest.bufferCompaction(PostBodyDecoder.builder().forUrlEncodedData(), "xyz=", fullData, "");
    }

    private static final Set<DecoderQuirk> URL_QUIRKS = EnumSet.of(
            DecoderQuirk.EARLY_DECODE,
            DecoderQuirk.WAIT_ON_CR,
            DecoderQuirk.EARLY_CRLF_CHECK,
            DecoderQuirk.REFUSE_NON_HEX_PERCENT_DECODE,
            DecoderQuirk.REFUSE_SHORT_PERCENT_DECODE);

    static Stream<Set<DecoderQuirk>> quirkConfigurations() {
        List<Set<DecoderQuirk>> configurations = new ArrayList<>();
        configurations.add(EnumSet.noneOf(DecoderQuirk.class));
        for (DecoderQuirk quirk : URL_QUIRKS) {
            configurations.add(EnumSet.of(quirk));
        }
        configurations.add(EnumSet.allOf(DecoderQuirk.class));
        return configurations.stream();
    }

    // values deliberately contain no percent escapes: chunking of escapes in values is quirk-dependent (see #47), this
    // is only concerned with keys
    private static final String[] SPLIT_INPUTS = {
            "foo=bar&fizz=buzz",
            "a%20key=v&k%C3%A4y+2=x+y&last",
            "&&leading=1&&empty=&novalue&=anon&trailing=",
            "longkeylongkeylongkeylongkey%41%42%43=longvalue&second%2Bkey",
            "k1=v1&k2=v2\r\n",
            "k1=v1\nignored",
            // line endings in key position: without LENIENT_END_OF_LINE, resumed key scans must stop at them
            "k1=v1&longnovaluekey\r\n",
            "longnovaluekey\ntrailing",
            "k1=v1&longnovaluekey\r",
            "bad%zzkey=v",
            "short%4",
            "trailing%=v&x%4=y",
    };

    /**
     * Run the decoder on the given input, split into chunks of {@code chunkSize} bytes, and describe the resulting
     * fields (or failure) as a list of strings.
     */
    private static List<String> decodeChunked(Set<DecoderQuirk> quirks, byte[] input, int chunkSize,
                                              int compactionThreshold) {
        PostBodyDecoder.Builder builder = PostBodyDecoder.builder().compactionThreshold(compactionThreshold);
        builder.enableQuirks(quirks.toArray(new DecoderQuirk[0]));
        List<String> result = new ArrayList<>();
        StringBuilder value = new StringBuilder();
        try (PostBodyDecoder decoder = builder.forUrlEncodedData()) {
            try {
                for (int i = 0; i < input.length; i += chunkSize) {
                    decoder.add(Unpooled.copiedBuffer(input, i, Math.min(chunkSize, input.length - i)));
                    drain(decoder, result, value);
                }
                decoder.endInput();
                drain(decoder, result, value);
            } catch (FormDecoderException e) {
                result.add("failed: " + e.getClass().getSimpleName());
            }
        }
        return result;
    }

    private static void drain(PostBodyDecoder decoder, List<String> result, StringBuilder value) {
        while (true) {
            PostBodyDecoder.Event event = decoder.next();
            if (event == null) {
                return;
            }
            switch (event) {
                case HEADER:
                    result.add("name: " + ((ContentDisposition) decoder.parsedHeaderValue()).name());
                    break;
                case CONTENT:
                    value.append(decoder.decodedContentString());
                    break;
                case FIELD_COMPLETE:
                    result.add("value: " + value);
                    value.setLength(0);
                    break;
                default:
                    break;
            }
        }
    }

    @ParameterizedTest
    @MethodSource("quirkConfigurations")
    public void byteAtATimeMatchesWholeInput(Set<DecoderQuirk> quirks) {
        for (String input : SPLIT_INPUTS) {
            byte[] bytes = input.getBytes(StandardCharsets.UTF_8);
            List<String> whole = decodeChunked(quirks, bytes, bytes.length, -1);
            Assertions.assertFalse(whole.isEmpty(), input);
            for (int compactionThreshold : new int[] {-1, 0, 4}) {
                for (int chunkSize = 1; chunkSize < bytes.length; chunkSize++) {
                    Assertions.assertEquals(whole, decodeChunked(quirks, bytes, chunkSize, compactionThreshold),
                            () -> Arrays.toString(bytes) + " " + quirks);
                }
            }
        }
    }

    @Test
    public void longKeyByteAtATimeIsLinear() {
        // before resuming the key delimiter search, this took quadratic time and would run for minutes
        int keyLength = 1024 * 1024;
        Assertions.assertTimeoutPreemptively(Duration.ofSeconds(30), () -> {
            try (PostBodyDecoder decoder = PostBodyDecoder.builder().undecodedLimit(-1).forUrlEncodedData()) {
                ByteBuf chunk = Unpooled.wrappedBuffer(new byte[] {'k'});
                for (int i = 0; i < keyLength; i++) {
                    decoder.add(chunk.retainedDuplicate());
                    Assertions.assertNull(decoder.next());
                }
                chunk.release();
                decoder.add(Unpooled.copiedBuffer("=v", StandardCharsets.UTF_8));
                decoder.endInput();
                expectField(decoder, "k".repeat(keyLength), "v");
                Assertions.assertNull(decoder.next());
            }
        });
    }

    /**
     * Decode {@code input} with {@link UrlEncodedDecoder#decodeComponent(ByteBuf, boolean, boolean)} in pieces of the
     * given size, carrying over the undecoded remainder of each piece like the vintage decoder does.
     */
    private static String decodePiecewise(UrlEncodedDecoder decoder, String input, int pieceSize) {
        byte[] bytes = input.getBytes(StandardCharsets.US_ASCII);
        ByteBuf result = Unpooled.buffer();
        ByteBuf carry = Unpooled.EMPTY_BUFFER;
        try {
            for (int i = 0; i < bytes.length || i == 0; i += pieceSize) {
                boolean last = i + pieceSize >= bytes.length;
                ByteBuf piece = Unpooled.wrappedBuffer(carry,
                        Unpooled.wrappedBuffer(bytes, i, Math.min(pieceSize, bytes.length - i)).asReadOnly());
                carry = Unpooled.EMPTY_BUFFER;
                try {
                    ByteBuf decoded = decoder.decodeComponent(piece, false, last);
                    result.writeBytes(decoded);
                    decoded.release();
                    Assertions.assertTrue(last ? !piece.isReadable() : piece.readableBytes() <= 2);
                    carry = piece.copy();
                } finally {
                    piece.release();
                }
            }
            Assertions.assertFalse(carry.isReadable());
            return result.toString(StandardCharsets.ISO_8859_1);
        } finally {
            carry.release();
            result.release();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"a%41b", "%4%41", "%%%41", "%z%41", "%%", "%4%", "%%4", "%41%", "%%%%%%", "a+b%2B%", "%4"})
    public void decodeComponentPiecewise(String input) {
        for (Set<DecoderQuirk> quirks : Arrays.asList(
                EnumSet.noneOf(DecoderQuirk.class),
                EnumSet.of(DecoderQuirk.REFUSE_SHORT_PERCENT_DECODE),
                EnumSet.of(DecoderQuirk.REFUSE_NON_HEX_PERCENT_DECODE))) {
            UrlEncodedDecoder decoder = (UrlEncodedDecoder) PostBodyDecoder.builder()
                    .enableQuirks(quirks.toArray(new DecoderQuirk[0]))
                    .forUrlEncodedData();
            try {
                String whole;
                try {
                    whole = decodePiecewise(decoder, input, input.length());
                } catch (FormDecoderException e) {
                    whole = null;
                }
                for (int pieceSize = 1; pieceSize < input.length(); pieceSize++) {
                    String piecewise;
                    try {
                        piecewise = decodePiecewise(decoder, input, pieceSize);
                    } catch (FormDecoderException e) {
                        piecewise = null;
                    }
                    Assertions.assertEquals(whole, piecewise, "quirks: " + quirks + ", piece size: " + pieceSize);
                }
            } finally {
                decoder.close();
            }
        }
    }
}
