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
import io.edap.http.server.tls.TlsContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.KeyStore;
import java.security.cert.CertificateFactory;
import java.time.Duration;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * <b>PEM 证书</b>路线的端到端测试。
 *
 * <p>覆盖的是「CA 签发证书的原生交付形态」：{@code fullchain.cer}（leaf + CA）
 * + {@code www.example.com.key}（私钥）两个文件直接喂给框架，<b>不经过 keystore 转换</b>。</p>
 *
 * <p>测试证书由 {@code scripts/gen-dev-pem.sh} 生成（自签 CA + leaf，SAN 含
 * {@code localhost} / {@code 127.0.0.1}）—— 只用于测试，不是任何真实凭据。</p>
 */
public class PemTlsEndToEndTest {

    private static final String BODY = "hello edap pem";

    private Edap edap;

    @AfterEach
    void stopServer() {
        if (edap != null) {
            edap.stop();
        }
    }

    /**
     * PEM 证书链 + PKCS#8 私钥 ⇒ HTTP/2 over TLS 正常返回。
     */
    @Test
    public void pemChainAndPkcs8KeyServeHttp2() throws Exception {
        HttpResponse<String> response = serve(resource("/edap-test-cert-chain.pem"),
                resource("/edap-test-key.pem"));
        assertEquals(200, response.statusCode(), "状态码不对");
        assertEquals(BODY, response.body(), "响应体不对");
        assertEquals(HttpClient.Version.HTTP_2, response.version(),
                "应当通过 ALPN 协商成 HTTP/2，实际是 " + response.version());
    }

    /**
     * PKCS#1 私钥（OpenSSL 1.x 的默认输出）也要能用 —— 内部转成 PKCS#8。
     */
    @Test
    public void pkcs1PrivateKeyIsAccepted() throws Exception {
        HttpResponse<String> response = serve(resource("/edap-test-cert-chain.pem"),
                resource("/edap-test-key-pkcs1.pem"));
        assertEquals(200, response.statusCode(), "状态码不对");
        assertEquals(BODY, response.body(), "响应体不对");
    }

    /**
     * SEC1 格式的 EC 私钥（{@code -----BEGIN EC PRIVATE KEY-----}）——
     * 报错必须<b>给出可执行的修复命令</b>，而不是一句「私钥格式错误」。
     */
    @Test
    public void sec1EcKeyIsRejectedWithActionableMessage() throws Exception {
        Path key = tempFile("-----BEGIN EC PRIVATE KEY-----\nZm9v\n-----END EC PRIVATE KEY-----\n");
        IllegalStateException e = assertThrows(IllegalStateException.class,
                () -> TlsContext.create(TlsConfig.builder()
                        .certificate(resource("/edap-test-cert-chain.pem").toString())
                        .privateKey(key.toString())
                        .build()));
        assertTrue(e.getMessage().contains("openssl pkcs8 -topk8 -nocrypt"),
                "报错信息里应给出转换命令，实际: " + e.getMessage());
    }

    /**
     * 加密的 PKCS#8 私钥 —— JDK 内置 SunJSSE 解不了，同样要给可执行的修复命令。
     */
    @Test
    public void encryptedPkcs8IsRejectedWithActionableMessage() throws Exception {
        Path key = tempFile("-----BEGIN ENCRYPTED PRIVATE KEY-----\nZm9v\n-----END ENCRYPTED PRIVATE KEY-----\n");
        IllegalStateException e = assertThrows(IllegalStateException.class,
                () -> TlsContext.create(TlsConfig.builder()
                        .certificate(resource("/edap-test-cert-chain.pem").toString())
                        .privateKey(key.toString())
                        .build()));
        assertTrue(e.getMessage().contains("openssl pkcs8 -topk8 -nocrypt"),
                "报错信息里应给出解密命令，实际: " + e.getMessage());
    }

    /**
     * 证书文件不存在 ⇒ fail-fast（不静默降级成明文）。
     */
    @Test
    public void missingCertificateFileFailsFast() {
        IllegalStateException e = assertThrows(IllegalStateException.class,
                () -> TlsContext.create(TlsConfig.builder()
                        .certificate("/no/such/fullchain.cer")
                        .privateKey(resource("/edap-test-key.pem").toString())
                        .build()));
        assertTrue(e.getMessage().contains("fullchain.cer"),
                "报错信息里应带上出问题的证书路径，实际: " + e.getMessage());
    }

    // ------------------------------------------------------------------

    /**
     * 用给定的 PEM 证书链 + 私钥起一个 TLS server，发一个 HTTP/2 请求。
     */
    private HttpResponse<String> serve(Path cert, Path key) throws Exception {
        int port = freePort();
        HttpHandler hello = (req, resp) -> {
            resp.contentType(ContentTypeHeader.from("text/plain; charset=UTF-8"));
            resp.write(BODY);
        };
        HttpServerBuilder builder = new HttpServerBuilder()
                .get("/hello", hello)
                .listenTls(port)
                .tls(TlsConfig.builder()
                        .certificate(cert.toString())
                        .privateKey(key.toString())
                        .build());

        edap = new Edap();
        builder.buildAll().forEach(edap::addServer);
        edap.run();
        awaitListening(port);

        HttpClient client = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_2)
                .sslContext(trustingCa())
                .connectTimeout(Duration.ofSeconds(5))
                .build();
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create("https://localhost:" + port + "/hello"))
                .timeout(Duration.ofSeconds(10))
                .GET()
                .build();
        return client.send(request, HttpResponse.BodyHandlers.ofString());
    }

    /**
     * 客户端信任测试 CA（{@code edap-test-ca.pem}）。
     */
    private static SSLContext trustingCa() throws Exception {
        KeyStore keyStore = KeyStore.getInstance("PKCS12");
        keyStore.load(null, null);
        CertificateFactory cf = CertificateFactory.getInstance("X.509");
        try (InputStream in = Files.newInputStream(resource("/edap-test-ca.pem"))) {
            keyStore.setCertificateEntry("ca", cf.generateCertificate(in));
        }
        TrustManagerFactory tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        tmf.init(keyStore);
        SSLContext ctx = SSLContext.getInstance("TLS");
        ctx.init(null, tmf.getTrustManagers(), null);
        return ctx;
    }

    private static Path resource(String name) throws Exception {
        java.net.URL url = PemTlsEndToEndTest.class.getResource(name);
        assertNotNull(url, "测试资源不在 classpath 上: " + name);
        return Paths.get(url.toURI());
    }

    private static Path tempFile(String content) throws Exception {
        Path p = Files.createTempFile("edap-pem-test", ".key");
        Files.write(p, content.getBytes(StandardCharsets.US_ASCII));
        p.toFile().deleteOnExit();
        return p;
    }

    private static int freePort() throws Exception {
        try (java.net.ServerSocket probe = new java.net.ServerSocket(0)) {
            return probe.getLocalPort();
        }
    }

    private static void awaitListening(int port) throws Exception {
        long deadline = System.currentTimeMillis() + 5000;
        while (System.currentTimeMillis() < deadline) {
            try (java.net.Socket s = new java.net.Socket()) {
                s.connect(new java.net.InetSocketAddress("127.0.0.1", port), 200);
                return;
            } catch (Exception e) {
                Thread.sleep(20);
            }
        }
        throw new IllegalStateException("端口 " + port + " 未在 5s 内开始监听");
    }
}
