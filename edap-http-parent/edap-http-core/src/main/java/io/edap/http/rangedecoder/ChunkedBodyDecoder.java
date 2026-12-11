/*
 * Copyright 2023 The edap Project
 *
 * The Netty Project licenses this file to you under the Apache License,
 * version 2.0 (the "License"); you may not use this file except in compliance
 * with the License. You may obtain a copy of the License at:
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS, WITHOUT
 * WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied. See the
 * License for the specific language governing permissions and limitations
 * under the License.
 */

package io.edap.http.rangedecoder;

import io.edap.buffer.FastBuf;
import io.edap.http.HttpBody;
import io.edap.http.body.DirectBufferHttpBody;
import io.edap.http.body.HeapHttpBody;

import java.nio.ByteBuffer;

/**
 * chunked 传输编码的请求体解码器（RFC 9112 §7.1）。
 *
 * <p><b>为什么需要它</b>：HTTP/1.1 的请求体长度只有两种表达方式 —— {@code Content-Length}
 * 或 {@code Transfer-Encoding: chunked}。前者 edap 已经支持；后者此前<b>完全没有实现</b>：
 * {@link BodyDecoder} 读到 {@code contentLength < 0} 时只把 {@code Transfer-Encoding}
 * 头读进一个局部变量就结束了，从不调用 {@code setFinished(true)} ⇒ 请求永远不会被派发，
 * 连接一直挂着。这是 git 大包 push 挂死的根因（git 对超过 {@code http.postBuffer}
 * 的 pack 会拆成两个请求，第二个用 chunked）。</p>
 *
 * <p><b>状态机</b>：</p>
 * <pre>
 *   SIZE      ── 读 chunk-size 行（十六进制，可带 ";" 扩展） ──┐
 *     │ size == 0                                                 │
 *     ▼                                                           │
 *   DATA      ── 读 size 字节的 chunk 数据 ──────────────────────┤
 *     ▼                                                           │
 *   DATA_CRLF ── 读 chunk 数据后的 CRLF ─────────────────────────┤
 *     └──────────────────────────────────────────────────────────┘
 *   TRAILER   ── 读 trailer 头（空行结束）
 * </pre>
 *
 * <p><b>跨 read 的状态</b>：本类实例挂在 {@link io.edap.http.HttpNioSession} 上（每个连接一个），
 * 状态、已收字节数、行缓冲都在实例里。socket read 之间 {@code FastBuf} 会被复用，
 * 所以<b>凡是没读完整的字节都必须当场消费掉并搬到实例自己的缓冲里</b> ——
 * 否则下一次 read 时数据已经没了。</p>
 *
 * <p><b>大小上限</b>：超过 {@code maxBodyBytes} 时不再累积，直接置
 * {@link #isTooLarge()} 并结束解码 —— 由上层回 413 并关闭连接。</p>
 *
 * <p>本类<b>不是线程安全的</b>：一个连接一个实例，只在该连接的 IO 线程上使用。</p>
 */
public class ChunkedBodyDecoder {

    /**
     * size 行 / trailer 行的长度上限。超过即判定为畸形请求。
     *
     * <p>RFC 9112 §7.1.1 没有给 chunk-size 行的长度上限，但它是 16 位十六进制数，
     * 加上 ";" 扩展也不会超过几十字节；trailer 头理论上可以长一点，给 128 字节足够。</p>
     */
    private static final int MAX_LINE = 128;

    /**
     * 累积缓冲的初始容量。chunked 的总长度事先未知，只能按需增长。
     */
    private static final int INITIAL_CAPACITY = 8192;

    private enum State {
        /** 读 chunk-size 行。 */
        SIZE,
        /** 读 chunk 数据。 */
        DATA,
        /** 读 chunk 数据后的 CRLF。 */
        DATA_CRLF,
        /** 读 trailer 头（空行结束整个 body）。 */
        TRAILER,
        /** 已结束。 */
        DONE
    }

    private State state = State.SIZE;

    /**
     * 当前 chunk 还剩多少字节没读。
     */
    private int chunkRemaining;

    /**
     * 已解码的 body 字节总数。
     */
    private long written;

    /**
     * body 累积缓冲（堆外）。chunked 的总长度事先未知，不能像 Content-Length 那样定长分配。
     */
    private ByteBuffer accum;

    /**
     * 行缓冲 —— size 行与 trailer 行共用。跨 read 累积。
     */
    private final byte[] line = new byte[MAX_LINE];
    private int lineLen;

    /**
     * DATA_CRLF 状态已消费的字节数（0/1/2）。
     */
    private int crlfSeen;

    /**
     * body 是否因超过大小上限而被放弃。
     */
    private boolean tooLarge;

    /**
     * @return body 是否因超过上限而被放弃
     */
    public boolean isTooLarge() {
        return tooLarge;
    }

    /**
     * @return 已解码的 body 字节数
     */
    public long size() {
        return written;
    }

    /**
     * 消费 {@code buf} 里尽可能多的 chunked 字节。
     *
     * <p><b>契约</b>：本方法会消费掉 {@code buf} 中属于 body 的全部字节；
     * 只有在 body 完整结束（最后一个 chunk 及其 trailer 读完）时才可能剩下字节 ——
     * 那些字节属于流水线上的下一个请求。</p>
     *
     * @param buf        本次 socket read 的缓冲
     * @param maxBodyBytes body 大小上限（字节）；超过即放弃并置 {@link #isTooLarge()}
     * @return true 表示 body 已收齐（或因超限/畸形而结束）；false 表示还需要更多数据
     */
    public boolean decode(FastBuf buf, int maxBodyBytes) {
        while (true) {
            switch (state) {
                case SIZE: {
                    int len = readLine(buf);
                    if (len == NEED_MORE) {
                        return false;
                    }
                    if (len == BAD_LINE) {
                        state = State.DONE;
                        return true;
                    }
                    long size = parseChunkSize(line, len);
                    if (size < 0) {
                        // 畸形：size 缺失或非十六进制
                        state = State.DONE;
                        return true;
                    }
                    if (size == 0) {
                        // 最后一个 chunk —— 后面跟 trailer 段
                        lineLen = 0;
                        state = State.TRAILER;
                        continue;
                    }
                    if (size > Integer.MAX_VALUE) {
                        // 单个 chunk 就超过 int 上限 —— 必然超限
                        tooLarge = true;
                        state = State.DONE;
                        return true;
                    }
                    chunkRemaining = (int) size;
                    state = State.DATA;
                    continue;
                }
                case DATA: {
                    int avail = buf.remain();
                    if (avail == 0) {
                        return false;
                    }
                    int n = Math.min(chunkRemaining, avail);
                    if (written + n > maxBodyBytes) {
                        tooLarge = true;
                        state = State.DONE;
                        return true;
                    }
                    ensureCapacity(n);
                    // ★ 必须精确取 n 字节：FastBuf.get(ByteBuffer) 会一直读到
                    //   min(剩余, dst.remaining())，会把 chunk 之后的 CRLF、下一个
                    //   chunk 的 size 行一起吞进来。用定长切片精确取。
                    long start = buf.rpos();
                    accum.position((int) written);
                    accum.put(buf.byteBufferSlice(start, n));
                    written += n;
                    chunkRemaining -= n;
                    buf.rpos(start + n);
                    if (chunkRemaining == 0) {
                        crlfSeen = 0;
                        state = State.DATA_CRLF;
                    }
                    continue;
                }
                case DATA_CRLF: {
                    while (crlfSeen < 2 && buf.remain() > 0) {
                        byte b = buf.get();
                        if ((crlfSeen == 0 && b != '\r') || (crlfSeen == 1 && b != '\n')) {
                            state = State.DONE;
                            return true;
                        }
                        crlfSeen++;
                    }
                    if (crlfSeen < 2) {
                        return false;
                    }
                    crlfSeen = 0;
                    lineLen = 0;
                    state = State.SIZE;
                    continue;
                }
                case TRAILER: {
                    int len = readLine(buf);
                    if (len == NEED_MORE) {
                        return false;
                    }
                    if (len == BAD_LINE) {
                        state = State.DONE;
                        return true;
                    }
                    if (len == 0) {
                        // 空行 —— trailer 段结束，body 收齐
                        state = State.DONE;
                        return true;
                    }
                    // trailer 头的内容不关心，跳过
                    lineLen = 0;
                    continue;
                }
                case DONE:
                default:
                    return true;
            }
        }
    }

    /**
     * 把已解码的 body 包装成 {@link HttpBody}。
     *
     * <p>必须在 {@link #decode} 返回 true 之后调用。</p>
     */
    public HttpBody toBody() {
        if (accum == null || written == 0) {
            return new HeapHttpBody(new byte[0]);
        }
        accum.position(0);
        accum.limit((int) written);
        return new DirectBufferHttpBody(accum);
    }

    /**
     * 丢弃已累积的缓冲（超限时用，避免占着内存）。
     */
    public void discard() {
        accum = null;
        written = 0;
    }

    /**
     * readLine 的返回码：还需要更多数据。
     */
    private static final int NEED_MORE = -1;

    /**
     * readLine 的返回码：行太长，畸形。
     */
    private static final int BAD_LINE = -2;

    /**
     * 读一行（以 LF 结尾，尾部 CR 去掉）。
     *
     * <p><b>关键</b>：无论本方法是读完一行还是数据不够，都必须把已经从缓冲里读走的字节
     * <b>消费掉</b>（推进 rpos）—— socket read 之间 {@code FastBuf} 会被复用，
     * 没消费掉的部分就丢了。行内容缓存在 {@link #line} 里跨 read 累积。</p>
     *
     * @return 行的长度（不含 CR/LF）；{@link #NEED_MORE} 表示数据不够；
     *         {@link #BAD_LINE} 表示行太长
     */
    private int readLine(FastBuf buf) {
        long p = buf.rpos();
        long limit = buf.limit();
        while (p < limit) {
            byte b = buf.get(p);
            p++;
            if (b == '\n') {
                buf.rpos(p);
                int len = lineLen;
                if (len > 0 && line[len - 1] == '\r') {
                    len--;
                }
                lineLen = len;
                return len;
            }
            if (lineLen >= MAX_LINE) {
                buf.rpos(p);
                return BAD_LINE;
            }
            line[lineLen++] = b;
        }
        // 数据不够：已读走的部分搬进 line 缓冲，缓冲里的字节消费掉
        buf.rpos(p);
        return NEED_MORE;
    }

    /**
     * 解析 chunk-size 行（RFC 9112 §7.1）：十六进制数，可带 ";" 扩展。
     *
     * @return chunk 大小；-1 表示畸形
     */
    private static long parseChunkSize(byte[] src, int len) {
        if (len == 0) {
            return -1;
        }
        long size = 0;
        int i = 0;
        for (; i < len; i++) {
            byte b = src[i];
            if (b == ';') {
                break;
            }
            int digit;
            if (b >= '0' && b <= '9') {
                digit = b - '0';
            } else if (b >= 'a' && b <= 'f') {
                digit = b - 'a' + 10;
            } else if (b >= 'A' && b <= 'F') {
                digit = b - 'A' + 10;
            } else {
                return -1;
            }
            size = (size << 4) | digit;
            if (size > Integer.MAX_VALUE) {
                return size;
            }
        }
        if (i == 0) {
            // 没有十六进制数字
            return -1;
        }
        return size;
    }

    /**
     * 确保累积缓冲至少还能再装 {@code need} 字节。容量不够时按 2 倍扩容并搬移旧数据。
     */
    private void ensureCapacity(int need) {
        int required = (int) written + need;
        if (accum == null) {
            accum = ByteBuffer.allocateDirect(Math.max(required, INITIAL_CAPACITY));
            return;
        }
        if (accum.capacity() < required) {
            int newCapacity = Math.max(accum.capacity() * 2, required);
            ByteBuffer bigger = ByteBuffer.allocateDirect(newCapacity);
            accum.flip();
            bigger.put(accum);
            accum = bigger;
        }
    }
}
