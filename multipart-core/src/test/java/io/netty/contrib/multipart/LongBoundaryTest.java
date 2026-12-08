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
package io.netty.contrib.multipart;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.handler.codec.http.HttpConstants;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Arrays;
import java.util.Random;

class LongBoundaryTest {
    @Test
    public void boundaryLengthLimit() {
        PostBodyDecoder.builder().forMultipartBoundary("a".repeat(70)).close();
        Assertions.assertThrows(FormDecoderException.class,
                () -> PostBodyDecoder.builder().forMultipartBoundary("a".repeat(71)));
        PostBodyDecoder.builder().enableQuirks(DecoderQuirk.ALLOW_LONG_BOUNDARY)
                .forMultipartBoundary("a".repeat(71)).close();
        PostBodyDecoder.builder().enableAllQuirks().forMultipartBoundary("a".repeat(10000)).close();
    }

    @Test
    public void mixedBoundaryLengthLimit() {
        String input = "--a\r\n" +
                "content-disposition: form-data; name=\"mix\"\r\n" +
                "content-type: multipart/mixed; boundary=" + "b".repeat(71) + "\r\n" +
                "\r\n";
        try (PostBodyDecoder decoder = PostBodyDecoder.builder().forMultipartBoundary("a")) {
            decoder.add(Unpooled.copiedBuffer(input, StandardCharsets.UTF_8));
            Assertions.assertEquals(PostBodyDecoder.Event.BEGIN_FIELD, decoder.next());
            Assertions.assertEquals(PostBodyDecoder.Event.HEADER, decoder.next());
            Assertions.assertThrows(FormDecoderException.class, decoder::next);
        }
    }

    @Test
    public void adversarialPreamble() {
        // the preamble search used to be O(n*m) for this input. With these sizes, that would take minutes.
        String boundary = "-".repeat(20000) + "x";
        byte[] preamble = new byte[4 * 1024 * 1024];
        Arrays.fill(preamble, (byte) '-');
        Assertions.assertTimeoutPreemptively(Duration.ofSeconds(10), () -> {
            try (PostBodyDecoder decoder = PostBodyDecoder.builder()
                    .enableQuirks(DecoderQuirk.ALLOW_LONG_BOUNDARY)
                    .undecodedLimit(-1)
                    .forMultipartBoundary(boundary)) {
                decoder.add(Unpooled.buffer(preamble.length).writeBytes(preamble));
                Assertions.assertNull(decoder.next());
                decoder.add(Unpooled.copiedBuffer("\r\n--" + boundary + "\r\n", StandardCharsets.UTF_8));
                Assertions.assertEquals(PostBodyDecoder.Event.BEGIN_FIELD, decoder.next());
            }
        });
    }

    @Test
    public void findDelimiterMatchesNaive() {
        Random random = new Random(0);
        byte[] alphabet = {'-', '-', '-', 'x', '\r', '\n'};
        for (int iteration = 0; iteration < 200000; iteration++) {
            byte[] delimiter = randomBytes(random, alphabet, 1 + random.nextInt(6));
            byte[] data = randomBytes(random, alphabet, random.nextInt(30));
            int readerIndex = random.nextInt(3);
            ByteBuf buffer = Unpooled.buffer(readerIndex + data.length);
            buffer.writeZero(readerIndex);
            buffer.writeBytes(data);
            buffer.readerIndex(readerIndex);
            int index = readerIndex + random.nextInt(data.length + 2);
            boolean precededByLineBreak = random.nextBoolean();
            int expected = naiveFindDelimiter(buffer, index, delimiter, precededByLineBreak);
            int actual = HttpPostBodyUtil.findDelimiter(buffer, index, delimiter, precededByLineBreak);
            Assertions.assertEquals(expected, actual, () -> "data=" + escape(data) + " delimiter=" + escape(delimiter) +
                    " readerIndex=" + readerIndex + " index=" + index + " precededByLineBreak=" + precededByLineBreak);
        }
    }

    private static byte[] randomBytes(Random random, byte[] alphabet, int length) {
        byte[] bytes = new byte[length];
        for (int i = 0; i < length; i++) {
            bytes[i] = alphabet[random.nextInt(alphabet.length)];
        }
        return bytes;
    }

    private static String escape(byte[] bytes) {
        return new String(bytes, StandardCharsets.ISO_8859_1).replace("\r", "\\r").replace("\n", "\\n");
    }

    /**
     * The previous (quadratic) implementation of {@link HttpPostBodyUtil#findDelimiter}, for comparison.
     */
    private static int naiveFindDelimiter(ByteBuf buffer, int index, byte[] delimiter, boolean precededByLineBreak) {
        final int delimiterLength = delimiter.length;
        final int readerIndex = buffer.readerIndex();
        final int writerIndex = buffer.writerIndex();
        int toRead = writerIndex - index;
        int newOffset = index;
        boolean delimiterNotFound = true;
        while (delimiterNotFound && delimiterLength <= toRead) {
            int posDelimiter = buffer.bytesBefore(newOffset, toRead, delimiter[0]);
            if (posDelimiter < 0) {
                return -1;
            }
            newOffset += posDelimiter;
            toRead -= posDelimiter;
            if (toRead >= delimiterLength) {
                delimiterNotFound = false;
                for (int i = 0; i < delimiterLength; i++) {
                    if (buffer.getByte(newOffset + i) != delimiter[i]) {
                        newOffset++;
                        toRead--;
                        delimiterNotFound = true;
                        break;
                    }
                }
            }
            if (!delimiterNotFound) {
                if (precededByLineBreak && newOffset > readerIndex) {
                    if (buffer.getByte(newOffset - 1) == HttpConstants.LF) {
                        newOffset--;
                        if (newOffset > readerIndex && buffer.getByte(newOffset - 1) == HttpConstants.CR) {
                            newOffset--;
                        }
                    } else {
                        newOffset++;
                        toRead--;
                        delimiterNotFound = true;
                        continue;
                    }
                }
                return newOffset - readerIndex;
            }
        }
        return -1;
    }
}
