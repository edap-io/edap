/*
 * Copyright (c) 2019 louis.lu
 *
 *    Licensed under the Apache License, Version 2.0 (the "License");
 *    you may not use this file except in compliance with the License.
 *    You may obtain a copy of the License at
 *
 *        http://www.apache.org/licenses/LICENSE-2.0
 *
 *    Unless required by applicable law or agreed to in writing, software
 *    distributed under the License is distributed on an "AS IS" BASIS,
 *    WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *    See the License for the specific language governing permissions and
 *    limitations under the License.
 */

package io.edap.http.core.test.rangedecoder;

import io.edap.buffer.FastBuf;
import io.edap.http.HttpBody;
import io.edap.http.rangedecoder.ChunkedBodyDecoder;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * chunked 请求体解码器的测试。
 *
 * <p>覆盖：单 chunk、多 chunk、跨 read 切断（size 行 / 数据 / CRLF / trailer）、
 * trailer、扩展 size 行、空 body、超限。</p>
 */
public class ChunkedBodyDecoderTest {

    private static final int MAX = 1024 * 1024;

    @Test
    public void 单个chunk一次读完() {
        ChunkedBodyDecoder decoder = new ChunkedBodyDecoder();
        FastBuf buf = buf("5\r\nhello\r\n0\r\n\r\n");

        assertTrue(decoder.decode(buf, MAX));
        assertFalse(decoder.isTooLarge());
        assertEquals(5, decoder.size());
        assertArrayEquals("hello".getBytes(StandardCharsets.UTF_8), decoder.toBody().toByteArray());
    }

    @Test
    public void 多个chunk拼成一个body() {
        ChunkedBodyDecoder decoder = new ChunkedBodyDecoder();
        FastBuf buf = buf("5\r\nhello\r\n6\r\n world\r\n0\r\n\r\n");

        assertTrue(decoder.decode(buf, MAX));
        assertEquals(11, decoder.size());
        assertArrayEquals("hello world".getBytes(StandardCharsets.UTF_8), decoder.toBody().toByteArray());
    }

    @Test
    public void 十六进制大小按字节算() {
        ChunkedBodyDecoder decoder = new ChunkedBodyDecoder();
        byte[] payload = new byte[0x1f];
        for (int i = 0; i < payload.length; i++) {
            payload[i] = (byte) i;
        }
        FastBuf buf = buf("1f\r\n" + new String(payload, StandardCharsets.ISO_8859_1) + "\r\n0\r\n\r\n");

        assertTrue(decoder.decode(buf, MAX));
        assertEquals(0x1f, decoder.size());
        assertArrayEquals(payload, decoder.toBody().toByteArray());
    }

    @Test
    public void size行带扩展字段照样能解析() {
        ChunkedBodyDecoder decoder = new ChunkedBodyDecoder();
        FastBuf buf = buf("5;foo=bar\r\nhello\r\n0\r\n\r\n");

        assertTrue(decoder.decode(buf, MAX));
        assertArrayEquals("hello".getBytes(StandardCharsets.UTF_8), decoder.toBody().toByteArray());
    }

    @Test
    public void 空body() {
        ChunkedBodyDecoder decoder = new ChunkedBodyDecoder();
        FastBuf buf = buf("0\r\n\r\n");

        assertTrue(decoder.decode(buf, MAX));
        assertEquals(0, decoder.size());
        assertEquals(0, decoder.toBody().length());
    }

    @Test
    public void 带trailer() {
        ChunkedBodyDecoder decoder = new ChunkedBodyDecoder();
        FastBuf buf = buf("5\r\nhello\r\n0\r\nX-Checksum: abc\r\n\r\n");

        assertTrue(decoder.decode(buf, MAX));
        assertArrayEquals("hello".getBytes(StandardCharsets.UTF_8), decoder.toBody().toByteArray());
    }

    /**
     * size 行被切断到两次 read 里 —— 跨 read 的行缓冲必须能接上。
     */
    @Test
    public void size行跨read切开() {
        ChunkedBodyDecoder decoder = new ChunkedBodyDecoder();
        FastBuf buf = new FastBuf(MAX);

        buf.write("5\r".getBytes(StandardCharsets.ISO_8859_1));
        assertFalse(decoder.decode(buf, MAX), "size 行没读完就不该完成");

        buf.write("\nhello\r\n0\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1));
        assertTrue(decoder.decode(buf, MAX));
        assertArrayEquals("hello".getBytes(StandardCharsets.UTF_8), decoder.toBody().toByteArray());
    }

    /**
     * chunk 数据跨 read 切开 —— 数据必须完整累积，不能丢也不能重。
     */
    @Test
    public void chunk数据跨read切开() {
        ChunkedBodyDecoder decoder = new ChunkedBodyDecoder();
        FastBuf buf = new FastBuf(MAX);

        buf.write("f\r\n0123456789".getBytes(StandardCharsets.ISO_8859_1));
        assertFalse(decoder.decode(buf, MAX), "chunk 数据没收齐就不该完成");
        assertEquals(10, decoder.size());

        buf.write("abcde\r\n0\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1));
        assertTrue(decoder.decode(buf, MAX));
        assertEquals(15, decoder.size());
        assertArrayEquals("0123456789abcde".getBytes(StandardCharsets.UTF_8), decoder.toBody().toByteArray());
    }

    /**
     * chunk 数据后的 CRLF 跨 read 切开。
     */
    @Test
    public void 数据后的crlf跨read切开() {
        ChunkedBodyDecoder decoder = new ChunkedBodyDecoder();
        FastBuf buf = new FastBuf(MAX);

        buf.write("5\r\nhello\r".getBytes(StandardCharsets.ISO_8859_1));
        assertFalse(decoder.decode(buf, MAX));

        buf.write("\n0\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1));
        assertTrue(decoder.decode(buf, MAX));
        assertArrayEquals("hello".getBytes(StandardCharsets.UTF_8), decoder.toBody().toByteArray());
    }

    /**
     * trailer 段跨 read 切开。
     */
    @Test
    public void trailer跨read切开() {
        ChunkedBodyDecoder decoder = new ChunkedBodyDecoder();
        FastBuf buf = new FastBuf(MAX);

        buf.write("5\r\nhello\r\n0\r\n".getBytes(StandardCharsets.ISO_8859_1));
        assertFalse(decoder.decode(buf, MAX), "trailer 还没结束就不该完成");

        buf.write("\r\n".getBytes(StandardCharsets.ISO_8859_1));
        assertTrue(decoder.decode(buf, MAX));
        assertArrayEquals("hello".getBytes(StandardCharsets.UTF_8), decoder.toBody().toByteArray());
    }

    /**
     * 超过大小上限 → 标记 tooLarge 并结束，不再累积。
     */
    @Test
    public void 超过上限标记tooLarge() {
        ChunkedBodyDecoder decoder = new ChunkedBodyDecoder();
        FastBuf buf = buf("10\r\n0123456789\r\n0\r\n\r\n");

        assertTrue(decoder.decode(buf, 5));
        assertTrue(decoder.isTooLarge());
        assertEquals(0, decoder.size(), "超限后不再累积");
    }

    /**
     * 正好等于上限不算超限。
     */
    @Test
    public void 正好等于上限不算超限() {
        ChunkedBodyDecoder decoder = new ChunkedBodyDecoder();
        FastBuf buf = buf("5\r\nhello\r\n0\r\n\r\n");

        assertTrue(decoder.decode(buf, 5));
        assertFalse(decoder.isTooLarge());
        assertEquals(5, decoder.size());
    }

    /**
     * 累积缓冲扩容后旧数据不能丢。
     */
    @Test
    public void 累积缓冲扩容后数据不丢() {
        ChunkedBodyDecoder decoder = new ChunkedBodyDecoder();
        FastBuf buf = new FastBuf(1024 * 1024);
        byte[] payload = new byte[40 * 1024];
        for (int i = 0; i < payload.length; i++) {
            payload[i] = (byte) (i & 0xff);
        }
        buf.write(("" + Integer.toHexString(payload.length) + "\r\n").getBytes(StandardCharsets.ISO_8859_1));
        buf.write(payload);
        buf.write("\r\n0\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1));

        assertTrue(decoder.decode(buf, MAX));
        assertEquals(payload.length, decoder.size());
        assertArrayEquals(payload, decoder.toBody().toByteArray());
    }

    /**
     * body 结束后缓冲里剩下的字节属于流水线上的下一个请求 —— 不能被吃掉。
     */
    @Test
    public void body结束后剩余字节不被吃掉() {
        ChunkedBodyDecoder decoder = new ChunkedBodyDecoder();
        FastBuf buf = buf("5\r\nhello\r\n0\r\n\r\nGET /x HTTP/1.1\r\n");

        assertTrue(decoder.decode(buf, MAX));
        assertTrue(buf.remain() > 0, "下一个请求的字节必须留在缓冲里");
        HttpBody body = decoder.toBody();
        assertArrayEquals("hello".getBytes(StandardCharsets.UTF_8), body.toByteArray());
    }

    private static FastBuf buf(String content) {
        FastBuf buf = new FastBuf(MAX);
        buf.write(content.getBytes(StandardCharsets.ISO_8859_1));
        return buf;
    }
}
