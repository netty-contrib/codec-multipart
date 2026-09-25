/*
 * Copyright 2026 The Netty Project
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
package io.netty.contrib.multipart.vintage;

import io.micronaut.fuzzing.util.ByteSplitter;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.contrib.multipart.DecoderQuirk;
import io.netty.contrib.multipart.FormDecoderException;
import io.netty.contrib.multipart.TooManyFormFieldsException;
import io.netty.handler.codec.http.DefaultHttpContent;
import io.netty.handler.codec.http.DefaultHttpRequest;
import io.netty.handler.codec.http.DefaultLastHttpContent;
import io.netty.handler.codec.http.HttpContent;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpRequest;
import io.netty.handler.codec.http.HttpVersion;
import io.netty.handler.codec.http.multipart.Attribute;
import io.netty.handler.codec.http.multipart.DefaultHttpDataFactory;
import io.netty.handler.codec.http.multipart.DiskAttribute;
import io.netty.handler.codec.http.multipart.HttpData;
import io.netty.handler.codec.http.multipart.HttpDataFactory;
import io.netty.handler.codec.http.multipart.InterfaceHttpData;
import io.netty.handler.codec.http.multipart.InterfaceHttpPostRequestDecoder;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.net.URISyntaxException;
import java.net.URL;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumSet;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests for url-encoded values that are spilled to disk. These must not be materialized on the heap in one piece when
 * the field completes.
 */
class UrlEncodedDiskAttributeTest {
    private static final HttpRequest REQUEST = new DefaultHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.POST, "/");
    private static final byte[] HEX = "0123456789abcdefABCDEF".getBytes(StandardCharsets.US_ASCII);

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void largeValueWithEscapesAcrossChunkBoundaries(boolean quirks) throws IOException {
        Random random = new Random(0);
        byte[] expected = new byte[200_000];
        random.nextBytes(expected);
        byte[] encoded = encode(expected, random);

        NoMaterializeFactory factory = new NoMaterializeFactory();
        HttpPostStandardRequestDecoder decoder = builder(factory, quirks).buildStandard(REQUEST);
        try {
            byte[] body = concat("a=".getBytes(StandardCharsets.US_ASCII), encoded,
                    "&b=%41%2b+c".getBytes(StandardCharsets.US_ASCII));
            // odd chunk size so that escapes are also split across http chunks
            offerChunked(decoder, body, 4099);

            List<InterfaceHttpData> datas = decoder.getBodyHttpDatas();
            assertEquals(2, datas.size());
            Attribute a = (Attribute) datas.get(0);
            assertEquals("a", a.getName());
            assertTrue(a.isCompleted());
            assertFalse(a.isInMemory());
            assertEquals(expected.length, a.length());
            assertArrayEquals(expected, Files.readAllBytes(a.getFile().toPath()));

            Attribute b = (Attribute) datas.get(1);
            assertEquals("b", b.getName());
            assertArrayEquals("A+ c".getBytes(StandardCharsets.US_ASCII), Files.readAllBytes(b.getFile().toPath()));
        } finally {
            decoder.destroy();
        }
        factory.assertAllReleased();
    }

    @ParameterizedTest
    @ValueSource(ints = {8190, 8191, 8192, 8193})
    void escapeAtDecodeChunkBoundary(int prefixLength) throws IOException {
        // place escapes right at the internal read-back chunk boundaries
        byte[] prefix = new byte[prefixLength];
        Arrays.fill(prefix, (byte) 'x');
        byte[] encoded = concat(prefix, "%41%%42%4".getBytes(StandardCharsets.US_ASCII));

        // without quirks, invalid escapes are left as-is
        NoMaterializeFactory factory = new NoMaterializeFactory();
        HttpPostStandardRequestDecoder decoder = builder(factory, false).buildStandard(REQUEST);
        try {
            offerChunked(decoder, concat("a=".getBytes(StandardCharsets.US_ASCII), encoded), 1000);
            Attribute a = (Attribute) decoder.getBodyHttpData("a");
            assertArrayEquals(concat(prefix, "A%B%4".getBytes(StandardCharsets.US_ASCII)),
                    Files.readAllBytes(a.getFile().toPath()));
        } finally {
            decoder.destroy();
        }
        factory.assertAllReleased();
    }

    @ParameterizedTest
    @ValueSource(strings = {"%4", "%", "%zz", "%%41"})
    void invalidEscapeWithQuirks(String suffix) {
        byte[] prefix = new byte[20_000];
        Arrays.fill(prefix, (byte) 'x');
        byte[] body = concat("a=".getBytes(StandardCharsets.US_ASCII), prefix,
                suffix.getBytes(StandardCharsets.US_ASCII));

        NoMaterializeFactory factory = new NoMaterializeFactory();
        HttpPostStandardRequestDecoder decoder = builder(factory, true).buildStandard(REQUEST);
        try {
            FormDecoderException e = assertThrows(FormDecoderException.class, () -> offerChunked(decoder, body, 4096));
            assertEquals("Invalid hex byte", e.getMessage());
        } finally {
            decoder.destroy();
        }
        factory.assertAllReleased();
    }

    static Stream<Arguments> escapeAtDecodeChunkBoundaryWithQuirks() {
        List<Arguments> args = new ArrayList<>();
        for (int prefixLength = 8186; prefixLength <= 8193; prefixLength++) {
            for (String suffix : new String[]{"%4%41", "%%%41", "%z%41", "%%", "%4%", "%%4", "%41%", "%%%%%%%%%%"}) {
                args.add(Arguments.of(prefixLength, suffix, EnumSet.noneOf(DecoderQuirk.class)));
                args.add(Arguments.of(prefixLength, suffix, EnumSet.of(DecoderQuirk.REFUSE_SHORT_PERCENT_DECODE)));
                args.add(Arguments.of(prefixLength, suffix, EnumSet.of(DecoderQuirk.REFUSE_NON_HEX_PERCENT_DECODE)));
            }
        }
        return args.stream();
    }

    /**
     * Invalid escapes right at the read-back chunk boundaries must be classified (short vs. non-hex) the same way as
     * in the in-memory path, which matters when only one of the {@code REFUSE_*_PERCENT_DECODE} quirks is enabled.
     */
    @ParameterizedTest
    @MethodSource
    void escapeAtDecodeChunkBoundaryWithQuirks(int prefixLength, String suffix, Set<DecoderQuirk> quirks)
            throws IOException {
        byte[] prefix = new byte[prefixLength];
        Arrays.fill(prefix, (byte) 'x');
        byte[] body = concat("a=".getBytes(StandardCharsets.US_ASCII), prefix,
                suffix.getBytes(StandardCharsets.US_ASCII), "&b=c".getBytes(StandardCharsets.US_ASCII));

        HttpPostStandardRequestDecoder memory = HttpPostRequestDecoder.builder()
                .dataFactory(new DefaultHttpDataFactory(false))
                .enableQuirks(quirks.toArray(new DecoderQuirk[0]))
                .buildStandard(REQUEST);
        NoMaterializeFactory factory = new NoMaterializeFactory();
        HttpPostStandardRequestDecoder disk = HttpPostRequestDecoder.builder()
                .dataFactory(factory)
                .enableQuirks(quirks.toArray(new DecoderQuirk[0]))
                .buildStandard(REQUEST);
        try {
            Exception memoryException = offer(memory, body, 0, body.length, true);
            Exception diskException = offer(disk, body, 0, body.length, true);
            if (memoryException != null || diskException != null) {
                assertNotNull(memoryException, () -> "disk failed: " + diskException);
                assertNotNull(diskException, () -> "memory failed: " + memoryException);
                assertEquals(memoryException.getClass(), diskException.getClass());
                assertEquals(memoryException.getMessage(), diskException.getMessage());
            } else {
                Attribute m = (Attribute) memory.getBodyHttpData("a");
                Attribute d = (Attribute) disk.getBodyHttpData("a");
                assertArrayEquals(m.get(), Files.readAllBytes(d.getFile().toPath()));
            }
        } finally {
            memory.destroy();
            disk.destroy();
        }
        factory.assertAllReleased();
    }

    @Test
    void tooManyFieldsAfterDiskDecode() {
        byte[] value = new byte[20_000];
        Arrays.fill(value, (byte) 'x');
        byte[] body = concat("a=".getBytes(StandardCharsets.US_ASCII), value,
                "&b=".getBytes(StandardCharsets.US_ASCII), value);

        NoMaterializeFactory factory = new NoMaterializeFactory();
        HttpPostStandardRequestDecoder decoder = builder(factory, false).maxFields(1).buildStandard(REQUEST);
        try {
            assertThrows(TooManyFormFieldsException.class,
                    () -> offerChunked(decoder, body, 4096));
            // the partial data exposed after the failure must still be usable
            InterfaceHttpData partial = decoder.currentPartialHttpData();
            assertNotNull(partial);
            assertEquals("b", partial.getName());
            assertEquals(1, partial.refCnt());
        } finally {
            decoder.destroy();
        }
        factory.assertAllReleased();
    }

    @Test
    void maxLimitStillApplies() {
        byte[] prefix = new byte[20_000];
        Arrays.fill(prefix, (byte) 'x');
        byte[] body = concat("a=".getBytes(StandardCharsets.US_ASCII), prefix);

        NoMaterializeFactory factory = new NoMaterializeFactory();
        factory.setMaxLimit(10_000);
        HttpPostStandardRequestDecoder decoder = builder(factory, true).buildStandard(REQUEST);
        try {
            HttpPostRequestDecoder.ErrorDataDecoderException e = assertThrows(
                    HttpPostRequestDecoder.ErrorDataDecoderException.class,
                    () -> offerChunked(decoder, body, 4096));
            assertInstanceOf(IOException.class, e.getCause());
        } finally {
            decoder.destroy();
        }
        factory.assertAllReleased();
    }

    static Stream<Path> comparisonInputs() throws IOException, URISyntaxException {
        URL url = UrlEncodedDiskAttributeTest.class.getResource("UrlEncodedComparisonTestInputs/compare");
        List<Path> paths = new ArrayList<>();
        try (Stream<Path> list = Files.list(Paths.get(url.toURI()))) {
            list.sorted().forEach(paths::add);
        }
        return paths.stream();
    }

    /**
     * Run the legacy comparison corpus (which is checked against the legacy decoder using a memory factory) with
     * disk-backed factories, and make sure the read-back decoding path produces the same results and errors as the
     * in-memory decoding path.
     */
    @ParameterizedTest
    @MethodSource("comparisonInputs")
    void diskMatchesMemory(Path input) throws IOException {
        byte[] bytes = Files.readAllBytes(input);
        for (boolean quirks : new boolean[]{true, false}) {
            compareWithMemory(bytes, new DefaultHttpDataFactory(true), quirks);
            compareWithMemory(bytes, new DefaultHttpDataFactory(2), quirks);
        }
    }

    private static void compareWithMemory(byte[] bytes, HttpDataFactory diskFactory, boolean quirks)
            throws IOException {
        HttpPostStandardRequestDecoder memory = builder(new DefaultHttpDataFactory(false), quirks)
                .maxFields(-1).undecodedLimit(-1).buildStandard(REQUEST);
        HttpPostStandardRequestDecoder disk = builder(diskFactory, quirks)
                .maxFields(-1).undecodedLimit(-1).buildStandard(REQUEST);
        try {
            ByteSplitter.ChunkIterator itr = AbstractFuzzTest.FUZZ_SPLITTER.splitIterator(bytes);
            while (itr.hasNext()) {
                itr.proceed();
                boolean last = !itr.hasNext();
                Exception memoryException = offer(memory, bytes, itr.start(), itr.length(), last);
                Exception diskException = offer(disk, bytes, itr.start(), itr.length(), last);
                if (memoryException != null || diskException != null) {
                    assertNotNull(memoryException);
                    assertNotNull(diskException);
                    assertEquals(memoryException.getClass(), diskException.getClass());
                    assertEquals(memoryException.getMessage(), diskException.getMessage());
                    break;
                }
                assertEquals(memory.bodyListHttpData.size(), disk.bodyListHttpData.size());
                for (int i = 0; i < memory.bodyListHttpData.size(); i++) {
                    HttpData m = (HttpData) memory.bodyListHttpData.get(i);
                    HttpData d = (HttpData) disk.bodyListHttpData.get(i);
                    assertEquals(m.getName(), d.getName());
                    if (m.length() != 0 || d.length() != 0) {
                        // keys without '=' are stored via setValue(""), which (like netty 4) does not mark disk
                        // attributes as completed
                        assertEquals(m.isCompleted(), d.isCompleted());
                    }
                    assertArrayEquals(m.get(), d.get());
                }
            }
        } finally {
            memory.destroy();
            disk.destroy();
        }
    }

    private static Exception offer(HttpPostStandardRequestDecoder decoder, byte[] bytes, int start, int length,
                                   boolean last) {
        ByteBuf buf = Unpooled.copiedBuffer(bytes, start, length);
        HttpContent content = last ? new DefaultLastHttpContent(buf) : new DefaultHttpContent(buf);
        try {
            decoder.offer(content);
            return null;
        } catch (Exception e) {
            return e;
        } finally {
            content.release();
        }
    }

    private static HttpPostRequestDecoder.Builder builder(HttpDataFactory factory, boolean quirks) {
        HttpPostRequestDecoder.Builder builder = HttpPostRequestDecoder.builder().dataFactory(factory);
        if (quirks) {
            builder.enableAllQuirks();
        }
        return builder;
    }

    private static void offerChunked(InterfaceHttpPostRequestDecoder decoder, byte[] body, int chunkSize) {
        for (int i = 0; i < body.length; i += chunkSize) {
            int end = Math.min(body.length, i + chunkSize);
            ByteBuf buf = Unpooled.copiedBuffer(body, i, end - i);
            HttpContent content = end == body.length ? new DefaultLastHttpContent(buf) : new DefaultHttpContent(buf);
            try {
                decoder.offer(content);
            } finally {
                content.release();
            }
        }
    }

    /**
     * Percent-encode the given bytes, randomly choosing between literal bytes, escapes with mixed case, and {@code +}.
     */
    private static byte[] encode(byte[] raw, Random random) {
        ByteBuf out = Unpooled.buffer(raw.length * 3);
        for (byte b : raw) {
            boolean safe = (b >= 'a' && b <= 'z') || (b >= 'A' && b <= 'Z') || (b >= '0' && b <= '9');
            if (safe && random.nextBoolean()) {
                out.writeByte(b);
            } else if (b == ' ' && random.nextBoolean()) {
                out.writeByte('+');
            } else {
                out.writeByte('%');
                out.writeByte(hexDigit((b >> 4) & 0xf, random));
                out.writeByte(hexDigit(b & 0xf, random));
            }
        }
        byte[] bytes = new byte[out.readableBytes()];
        out.readBytes(bytes);
        out.release();
        return bytes;
    }

    private static byte hexDigit(int value, Random random) {
        if (value >= 10 && random.nextBoolean()) {
            return HEX[value + 6];
        }
        return HEX[value];
    }

    private static byte[] concat(byte[]... parts) {
        int length = 0;
        for (byte[] part : parts) {
            length += part.length;
        }
        byte[] result = new byte[length];
        int offset = 0;
        for (byte[] part : parts) {
            System.arraycopy(part, 0, result, offset, part.length);
            offset += part.length;
        }
        return result;
    }

    /**
     * Factory that creates disk attributes which fail if their whole content is loaded onto the heap.
     */
    private static final class NoMaterializeFactory extends DefaultHttpDataFactory {
        private final List<HttpData> created = new ArrayList<>();
        private final List<HttpData> toClean = new ArrayList<>();
        private long maxSize = DefaultHttpDataFactory.MAXSIZE;

        NoMaterializeFactory() {
            super(true);
        }

        @Override
        public void setMaxLimit(long maxSize) {
            super.setMaxLimit(maxSize);
            this.maxSize = maxSize;
        }

        @Override
        public Attribute createAttribute(HttpRequest request, String name) {
            Attribute attribute = new NoMaterializeAttribute(name, StandardCharsets.UTF_8);
            attribute.setMaxSize(maxSize);
            created.add(attribute);
            toClean.add(attribute);
            return attribute;
        }

        @Override
        public void removeHttpDataFromClean(HttpRequest request, InterfaceHttpData data) {
            // identity check, like DefaultHttpDataFactory
            toClean.removeIf(d -> d == data);
        }

        @Override
        public void cleanRequestHttpData(HttpRequest request) {
            for (HttpData data : toClean) {
                if (data.refCnt() > 0) {
                    data.release();
                }
            }
            toClean.clear();
        }

        void assertAllReleased() {
            for (HttpData data : created) {
                assertEquals(0, data.refCnt(), data.getName());
            }
        }
    }

    private static final class NoMaterializeAttribute extends DiskAttribute {
        NoMaterializeAttribute(String name, Charset charset) {
            super(name, charset);
        }

        @Override
        public ByteBuf getByteBuf() {
            throw new AssertionError("Attribute content must not be materialized on the heap");
        }

        @Override
        public byte[] get() {
            throw new AssertionError("Attribute content must not be materialized on the heap");
        }

        @Override
        public String getString(Charset encoding) {
            throw new AssertionError("Attribute content must not be materialized on the heap");
        }

        @Override
        public String getValue() {
            throw new AssertionError("Attribute content must not be materialized on the heap");
        }
    }
}
