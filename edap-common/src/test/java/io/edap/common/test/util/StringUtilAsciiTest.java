/*
 * Copyright 2026 The edap Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package io.edap.common.test.util;

import io.edap.util.StringUtil;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link StringUtil#getLatin1Bytes} + {@link StringUtil#hasHighBytes} 的语义锁定。
 *
 * <p>这两个方法是 protobuf 写入侧「纯 ASCII 字符串零分配直写」快路径的基础：
 * <ul>
 *   <li>{@code getLatin1Bytes(s)}：取 String 内部的 Latin1 字节数组（<b>只读</b>）；</li>
 *   <li>{@code hasHighBytes(b, off, len)}：判断这段字节里有没有 ≥ 0x80 的字节
 *       —— 用 JDK 内部的 SIMD intrinsic（{@code StringCoding.hasNegatives}）实现。</li>
 * </ul>
 *
 * <p>调用方（protobuf 的 {@code AbstractWriter.writeString0}）的判据是：
 * <b>内部字节里没有高位字节 ⇒ 该串是纯 ASCII ⇒ 它的 UTF-8 字节与内部字节完全相同</b>。</p>
 */
public class StringUtilAsciiTest {

    /**
     * 构造一个 <b>coder 一定是 LATIN1</b> 且含有 0x80~0xFF 字符的 String。
     */
    private static String latin1(int... bytes) {
        byte[] bs = new byte[bytes.length];
        for (int i = 0; i < bytes.length; i++) {
            bs[i] = (byte) bytes[i];
        }
        return new String(bs, StandardCharsets.ISO_8859_1);
    }

    /**
     * 纯 ASCII ⇒ 内部字节与 UTF-8 字节完全相同，且没有高位字节。
     */
    @Test
    void testAsciiLatin1Bytes() {
        String v = "hello, protobuf!";
        byte[] internal = StringUtil.getLatin1Bytes(v);
        assertNotNull(internal, "纯 ASCII 串必然是 Latin1 编码 ⇒ 必须能取到内部字节");
        assertEquals(v.length(), internal.length, "Latin1 串：内部字节数 == 字符数");
        assertArrayEquals(v.getBytes(StandardCharsets.UTF_8), internal,
                "纯 ASCII 串：内部字节 == UTF-8 字节");
        assertFalse(StringUtil.hasHighBytes(internal, 0, internal.length),
                "纯 ASCII 串：不能有高位字节");
    }

    /**
     * ★ Latin1 的高位字符（0x80~0xFF）—— 内部字节<b>不是</b>合法 UTF-8，
     *   必须由 {@link #hasHighBytes} 识别出来，让调用方回退到 JDK 的 UTF-8 编码。
     */
    @Test
    void testLatin1HighByteDetected() {
        // "café" —— 'é' = U+00E9 = Latin1 字节 0xE9
        String v = latin1('c', 'a', 'f', 0xE9);
        byte[] internal = StringUtil.getLatin1Bytes(v);
        assertNotNull(internal, "含 0x80~0xFF 的串仍是 Latin1 编码");
        assertEquals(4, internal.length);
        assertEquals((byte) 0xE9, internal[3]);
        assertTrue(StringUtil.hasHighBytes(internal, 0, internal.length),
                "0xE9 是高位字节 ⇒ 必须判定为「有高位字节」");
        // ★ 与 UTF-8 字节不同 —— 这正是不能裸拷内部数组的原因
        assertFalse(java.util.Arrays.equals(v.getBytes(StandardCharsets.UTF_8), internal),
                "Latin1 高位字符的 UTF-8 编码与内部字节不同（'é' ⇒ 0xC3 0xA9）");
    }

    /**
     * UTF-16 coder 的串（中文）⇒ 取不到「Latin1 字节」（必须返回 null，
     * 否则调用方会把 2 字节/字符的内部数组当成 Latin1 裸拷，写出乱码）。
     */
    @Test
    void testUtf16HasNoLatin1Bytes() {
        assertNull(StringUtil.getLatin1Bytes("中文内容"), "UTF-16 编码的串没有 Latin1 字节");
        assertNull(StringUtil.getLatin1Bytes("🐶头"), "代理对 ⇒ UTF-16 编码");
    }

    /**
     * 空串与 null。
     */
    @Test
    void testEmptyAndNull() {
        assertNull(StringUtil.getLatin1Bytes(null));
        byte[] empty = StringUtil.getLatin1Bytes("");
        assertNotNull(empty);
        assertEquals(0, empty.length);
        assertFalse(StringUtil.hasHighBytes(empty, 0, 0));
    }

    /**
     * ★ {@link StringUtil#hasHighBytes} 的<b>偏移参数</b>必须生效
     * （调用方传的是「整段内部数组」，但语义上必须支持任意区间）。
     */
    @Test
    void testHasHighBytesWithOffset() {
        byte[] bs = {0x61, 0x62, (byte) 0xE9, 0x64};
        assertTrue(StringUtil.hasHighBytes(bs, 0, 4), "区间里有 0xE9");
        assertFalse(StringUtil.hasHighBytes(bs, 0, 2), "前两个字节是 ASCII");
        assertFalse(StringUtil.hasHighBytes(bs, 3, 1), "最后一个字节是 ASCII");
        assertTrue(StringUtil.hasHighBytes(bs, 2, 2), "从 0xE9 开始");
    }
}
