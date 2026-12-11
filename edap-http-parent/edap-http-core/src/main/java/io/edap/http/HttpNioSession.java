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

package io.edap.http;

import io.edap.NioServerSession;
import io.edap.buffer.FastBuf;
import io.edap.nio.ParseResult;
import io.edap.nio.codec.BytesDataRange;
import io.edap.http.codec.HttpFastBufDataRange;
import io.edap.http.rangedecoder.ChunkedBodyDecoder;
import io.edap.log.Logger;
import io.edap.log.LoggerManager;
import io.edap.util.ByteData;

import java.io.IOException;
import java.nio.ByteBuffer;

/**
 * @author: louis.lu
 * @date : 2019-07-17 15:42
 */
public abstract class HttpNioSession extends NioServerSession<HttpRequest> {

    static Logger LOG = LoggerManager.getLogger(HttpNioSession.class);

    private HttpRequest              request;
    private ParseResult<HttpRequest> parseResult;
    private HttpDecoder.State        decodeState;
    private HttpFastBufDataRange     dataRange;
    private BytesDataRange           bytesDataRange;
    private ByteData                 tmpData;
    /**
     * BodyDecoder 跨多次 socket read 累积 body 时使用的堆外 ByteBuffer。
     * 按 Content-Length 一次性分配，复用至 body 收齐后清空。
     */
    private ByteBuffer               bodyAccumBuf;
    private int                      bodyAccumWritten;

    /**
     * chunked 请求体的解码器（每个连接一个，跨 read 保存状态）。
     * 没有 chunked 请求时为 null。
     */
    private ChunkedBodyDecoder       chunkedDecoder;

    /**
     * 请求体大小上限（字节）。超过即拒绝（413）。
     */
    private int                      maxBodyBytes = DEFAULT_MAX_BODY_BYTES;

    /**
     * 本次请求的 body 是否因超过 {@link #maxBodyBytes} 而被放弃。
     * 由 {@link io.edap.http.rangedecoder.BodyDecoder} 置位，
     * 由 {@code HttpServerNioSession.handle} 消费（回 413 + 断连）。
     */
    private boolean                  bodyTooLarge;

    /**
     * 请求体大小上限的默认值 —— 256MB。
     *
     * <p>git push 一个 50MB 的 pack 会先发 {@code Content-Length: 4} 的空请求，
     * 再用 chunked 发整个 pack，所以上限必须容得下大 pack。</p>
     */
    public static final int          DEFAULT_MAX_BODY_BYTES = 256 * 1024 * 1024;

    public HttpNioSession() {

    }

    public void reset() {

    }

    public abstract void handle(HttpRequest request) throws IOException;

    public HttpRequest getRequest() {
        return request;
    }

    public void setRequest(HttpRequest request) {
        this.request = request;
    }

    public HttpDecoder.State getDecodeState() {
        return decodeState;
    }

    public void setDecodeState(HttpDecoder.State decodeState) {
        this.decodeState = decodeState;
    }

    public HttpFastBufDataRange getDataRange() {
        return dataRange;
    }

    public void setDataRange(HttpFastBufDataRange dataRange) {
        this.dataRange = dataRange;
    }

    public ByteData getTmpData() {
        if (tmpData == null) {
            tmpData = new ByteData();
        }
        return tmpData;
    }

    public void setTmpData(ByteData tmpData) {
        this.tmpData = tmpData;
    }

    /**
     * 获取（或按需懒分配）body 累积用的堆外 ByteBuffer。已存在且容量足够时
     * 只 flip 到"待写入"状态（position=bodyAccumWritten，limit=capacity），
     * 不重置 bodyAccumWritten —— 跨多次 decode 调用必须保留已写字节数。
     *
     * @param capacity 期望容量（=Content-Length）
     * @return 处于"待写入"状态的 ByteBuffer（position=bodyAccumWritten，
     *         limit=capacity）
     */
    public ByteBuffer getOrCreateBodyAccum(int capacity) {
        if (bodyAccumBuf == null || bodyAccumBuf.capacity() < capacity) {
            bodyAccumBuf = ByteBuffer.allocateDirect(capacity);
            bodyAccumWritten = 0;
        } else {
            // 已存在的累加 buffer：position 复位到已写入字节数，limit 设为容量，
            // 让下一段 read 从 bodyAccumWritten 处继续写
            bodyAccumBuf.position(bodyAccumWritten);
            bodyAccumBuf.limit(bodyAccumBuf.capacity());
        }
        return bodyAccumBuf;
    }

    /**
     * 把当前累积 buffer 的 position 复位到 position=0、limit=length，并把内部计数归零，
     * 准备作为 HttpBody 暴露出去。
     */
    public ByteBuffer flipBodyAccumToRead() {
        ByteBuffer b = bodyAccumBuf;
        if (b == null) {
            return null;
        }
        b.position(0);
        b.limit(bodyAccumWritten);
        return b;
    }

    /**
     * body 累积完毕后清空，释放累积 buffer。
     */
    public void clearBodyAccum() {
        bodyAccumBuf = null;
        bodyAccumWritten = 0;
    }

    public int getBodyAccumWritten() {
        return bodyAccumWritten;
    }

    public void accumulateBodyWritten(int n) {
        bodyAccumWritten += n;
    }

    /**
     * 取（或懒创建）本连接的 chunked 解码器。
     *
     * <p>每个连接一个实例：chunked 的解析状态（已读到第几个 chunk、行缓冲、累积字节数）
     * 必须跨 socket read 存活，而 read 之间 {@code FastBuf} 会被复用。</p>
     */
    public ChunkedBodyDecoder getOrCreateChunkedDecoder() {
        if (chunkedDecoder == null) {
            chunkedDecoder = new ChunkedBodyDecoder();
        }
        return chunkedDecoder;
    }

    /**
     * 丢掉本连接的 chunked 解码器（body 收齐或请求结束后调用）。
     */
    public void clearChunkedDecoder() {
        chunkedDecoder = null;
    }

    /**
     * @return 请求体大小上限（字节）
     */
    public int getMaxBodyBytes() {
        return maxBodyBytes;
    }

    /**
     * 设置请求体大小上限（字节）。小于等于 0 表示不限制。
     */
    public void setMaxBodyBytes(int maxBodyBytes) {
        this.maxBodyBytes = maxBodyBytes;
    }

    /**
     * @return 本次请求的 body 是否因超过上限而被放弃
     */
    public boolean isBodyTooLarge() {
        return bodyTooLarge;
    }

    /**
     * 标记本次请求的 body 超过上限。
     */
    public void setBodyTooLarge(boolean bodyTooLarge) {
        this.bodyTooLarge = bodyTooLarge;
    }

    public ParseResult<HttpRequest> getParseResult() {
        return parseResult;
    }

    public void setParseResult(ParseResult<HttpRequest> parseResult) {
        this.parseResult = parseResult;
    }

    public BytesDataRange getBytesDataRange() {
        return bytesDataRange;
    }

    public void setBytesDataRange(BytesDataRange bytesDataRange) {
        this.bytesDataRange = bytesDataRange;
    }


}
