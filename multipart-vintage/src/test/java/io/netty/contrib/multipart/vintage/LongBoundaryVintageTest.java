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

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.contrib.multipart.FormDecoderException;
import io.netty.handler.codec.http.DefaultFullHttpRequest;
import io.netty.handler.codec.http.FullHttpRequest;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpHeaderValues;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpVersion;
import io.netty.handler.codec.http.multipart.DefaultHttpDataFactory;
import io.netty.handler.codec.http.multipart.HttpDataFactory;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.time.Duration;

class LongBoundaryVintageTest {
    private static FullHttpRequest adversarialRequest(String boundary) {
        // a long preamble consisting of the same byte as most of the boundary. The old preamble search was O(n*m)
        // for this input, which would take minutes with these sizes.
        ByteBuf body = Unpooled.buffer();
        for (int i = 0; i < 4 * 1024 * 1024; i++) {
            body.writeByte('-');
        }
        body.writeCharSequence("\r\n--" + boundary + "\r\n" +
                "content-disposition: form-data; name=\"foo\"\r\n" +
                "\r\n" +
                "bar\r\n" +
                "--" + boundary + "--\r\n", StandardCharsets.US_ASCII);
        FullHttpRequest request = new DefaultFullHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.POST, "/", body);
        request.headers().add(HttpHeaderNames.CONTENT_TYPE,
                HttpHeaderValues.MULTIPART_FORM_DATA + "; boundary=" + boundary);
        return request;
    }

    @Test
    void legacyConstructorAcceptsLongBoundaryInLinearTime() {
        String boundary = "-".repeat(20000) + "x";
        HttpDataFactory dataFactory = new DefaultHttpDataFactory(false);
        FullHttpRequest request = adversarialRequest(boundary);
        try {
            Assertions.assertTimeoutPreemptively(Duration.ofSeconds(10), () -> {
                HttpPostRequestDecoder decoder = new HttpPostRequestDecoder(dataFactory, request);
                try {
                    Assertions.assertEquals(1, decoder.getBodyHttpDatas().size());
                    Assertions.assertEquals("foo", decoder.getBodyHttpDatas().get(0).getName());
                } finally {
                    decoder.destroy();
                }
            });
        } finally {
            request.release();
            dataFactory.cleanAllHttpData();
        }
    }

    @Test
    void builderRejectsLongBoundary() {
        HttpDataFactory dataFactory = new DefaultHttpDataFactory(false);
        FullHttpRequest request = adversarialRequest("-".repeat(71));
        try {
            Assertions.assertThrows(FormDecoderException.class,
                    () -> HttpPostRequestDecoder.builder().dataFactory(dataFactory).build(request));
        } finally {
            request.release();
            dataFactory.cleanAllHttpData();
        }
    }
}
