/*
 * Copyright 2023 The edap Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at:
 *
 *    http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package io.edap.http.server.test.tls;

import io.edap.Edap;
import io.edap.http.HttpHandler;
import io.edap.http.header.ContentTypeHeader;
import io.edap.http.server.HttpServerBuilder;
import io.edap.http.server.tls.TlsConfig;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManagerFactory;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.KeyStore;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * <b>ALPN 权威性</b>测试 —— 唯一能区分「协议由 ALPN 决定」与「协议靠嗅探」的用例。
 *
 * <p>做法：握手时用 ALPN <b>只</b>协商 {@code http/1.1}，握手成功后却发 h2 连接前言
 * （{@code "PRI * HTTP/2.0\r\n\r\nSM\r\n\r\n"}）。</p>
 * <ul>
 *   <li>协议由 ALPN 决定（正确）⇒ 服务端按 HTTP/1.1 处理这段垃圾，<b>不会</b>回 h2 帧；</li>
 *   <li>协议靠嗅探（错误）⇒ 服务端看到 {@code "PRI"} 就当成 h2，回一个 h2 SETTINGS 帧。</li>
 * </ul>
 *
 * <p>★ RFC 9113 §3.4：ALPN 协商结果与应用层协议必须一致。客户端「说一套做一套」时，
 * 服务端以 ALPN 为准才是对的。</p>
 */
public class TlsAlpnAuthorityTest {

    private static final String KEYSTORE_PASSWORD = "edap-test";

    /** HTTP/2 连接前言（24 字节） */
    private static final byte[] H2_PREFACE =
            "PRI * HTTP/2.0\r\n\r\nSM\r\n\r\n".getBytes(StandardCharsets.US_ASCII);

    /** h2 SETTINGS 帧的类型字节（帧头第 4 字节） */
    private static final int H2_FRAME_TYPE_SETTINGS = 0x04;

    private int tlsPort;
    private Edap edap;

    @BeforeEach
    void startServer() throws Exception {
        tlsPort = freePort();
        HttpHandler hello = (req, resp) -> {
            resp.contentType(ContentTypeHeader.from("text/plain; charset=UTF-8"));
            resp.write("hello");
        };
        HttpServerBuilder builder = new HttpServerBuilder()
                .get("/hello", hello)
                .listenTls(tlsPort)
                .tls(TlsConfig.builder()
                        .keyStore(keyStorePath().toString(), KEYSTORE_PASSWORD)
                        .keyStoreType("PKCS12")
                        .build());
        edap = new Edap();
        builder.buildAll().forEach(edap::addServer);
        edap.run();
        awaitListening(tlsPort);
    }

    @AfterEach
    void stopServer() {
        if (edap != null) {
            edap.stop();
        }
    }

    /**
     * ★ 协商成 http/1.1 却发 h2 前言 ⇒ 服务端<b>不得</b>按 h2 处理。
     */
    @Test
    public void alpnHttp11MustNotBeOverriddenByH2Preface() throws Exception {
        try (SSLSocket socket = connect("http/1.1")) {
            assertEquals("http/1.1", socket.getApplicationProtocol(),
                    "ALPN 应当协商成 http/1.1");
            OutputStream out = socket.getOutputStream();
            out.write(H2_PREFACE);
            out.flush();

            byte[] resp = readSome(socket, 3000);
            assertFalse(isHttp2Settings(resp),
                    "ALPN 协商成 http/1.1 时，服务端不得把 h2 前言当 HTTP/2 处理"
                            + "（回了一个 h2 SETTINGS 帧，说明还在靠嗅探）");
        }
    }

    /**
     * 对照组：协商成 h2 时，服务端<b>就是</b>按 HTTP/2 处理（回 h2 SETTINGS 帧）。
     *
     * <p>这条保证上一条不是「因为服务端压根不理 h2」而误判为绿。</p>
     */
    @Test
    public void alpnH2IsHonoured() throws Exception {
        try (SSLSocket socket = connect("h2")) {
            assertEquals("h2", socket.getApplicationProtocol(), "ALPN 应当协商成 h2");
            OutputStream out = socket.getOutputStream();
            out.write(H2_PREFACE);
            out.flush();

            byte[] resp = readSome(socket, 3000);
            assertTrue(isHttp2Settings(resp),
                    "ALPN 协商成 h2 时，服务端应当回 h2 SETTINGS 帧，实际读到: " + hex(resp));
        }
    }

    // ------------------------------------------------------------------

    private SSLSocket connect(String alpn) throws Exception {
        SSLContext ctx = trustingContext();
        SSLSocket socket = (SSLSocket) ctx.getSocketFactory().createSocket();
        socket.connect(new InetSocketAddress("127.0.0.1", tlsPort), 3000);
        SSLParameters params = socket.getSSLParameters();
        params.setApplicationProtocols(new String[]{alpn});
        socket.setSSLParameters(params);
        socket.startHandshake();
        socket.setSoTimeout(3000);
        return socket;
    }

    /**
     * 读一点数据出来（读不到就返回空数组）。
     */
    private static byte[] readSome(Socket socket, int timeoutMs) throws IOException {
        socket.setSoTimeout(timeoutMs);
        byte[] buf = new byte[64];
        try (InputStream in = socket.getInputStream()) {
            int n = in.read(buf);
            if (n <= 0) {
                return new byte[0];
            }
            byte[] r = new byte[n];
            System.arraycopy(buf, 0, r, 0, n);
            return r;
        } catch (java.net.SocketTimeoutException e) {
            return new byte[0];
        }
    }

    /**
     * 读到的字节是不是一个 h2 帧（帧头前两字节是长度的高位，恒为 0；第 4 字节是帧类型）。
     *
     * <p>只看「是不是 h2 帧」而不比对整帧头 —— 服务端发的 SETTINGS 帧带参数
     * （长度 0x12），逐字节比对整帧头会误判。</p>
     */
    private static boolean isHttp2Settings(byte[] data) {
        return data.length >= 4
                && data[0] == 0
                && data[1] == 0
                && data[3] == H2_FRAME_TYPE_SETTINGS;
    }

    private static String hex(byte[] data) {
        StringBuilder sb = new StringBuilder();
        for (byte b : data) {
            sb.append(String.format("%02x", b));
        }
        return sb.toString();
    }

    private static SSLContext trustingContext() throws Exception {
        KeyStore keyStore = KeyStore.getInstance("PKCS12");
        try (InputStream in = TlsAlpnAuthorityTest.class.getResourceAsStream("/edap-test-keystore.p12")) {
            assertNotNull(in, "测试 keystore 不在 classpath 上");
            keyStore.load(in, KEYSTORE_PASSWORD.toCharArray());
        }
        TrustManagerFactory tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        tmf.init(keyStore);
        SSLContext ctx = SSLContext.getInstance("TLS");
        ctx.init(null, tmf.getTrustManagers(), null);
        return ctx;
    }

    private static Path keyStorePath() throws Exception {
        return Paths.get(TlsAlpnAuthorityTest.class.getResource("/edap-test-keystore.p12").toURI());
    }

    private static int freePort() throws IOException {
        try (ServerSocket probe = new ServerSocket(0)) {
            return probe.getLocalPort();
        }
    }

    private static void awaitListening(int port) throws Exception {
        long deadline = System.currentTimeMillis() + 5000;
        while (System.currentTimeMillis() < deadline) {
            try (Socket s = new Socket()) {
                s.connect(new InetSocketAddress("127.0.0.1", port), 200);
                return;
            } catch (IOException e) {
                TimeUnit.MILLISECONDS.sleep(20);
            }
        }
        throw new IllegalStateException("端口 " + port + " 未在 5s 内开始监听");
    }
}
