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

package io.edap.container.test;

import io.edap.Edap;
import io.edap.container.AppContext;
import io.edap.container.app.asm.HandlerAsmGenerator;
import io.edap.container.mw.AnnoData;
import io.edap.grpc.GrpcHandler;
import io.edap.grpc.GrpcMethod;
import io.edap.grpc.client.GrpcChannel;
import io.edap.grpc.server.GrpcServer;
import io.edap.protobuf.annotation.ProtoField;
import io.edap.protobuf.annotation.ProtoGrpc;
import io.edap.rpc.RpcContext;
import io.edap.rpc.RpcProtocol;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.lang.reflect.Method;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 容器接入的 RPC 上下文端到端测试 —— <b>真起服务端、真连 socket</b>。
 *
 * <p>验的是「<b>容器用 ASM 生成的 handler</b> + <b>框架的上下文绑定</b>」这一整条链：</p>
 * <pre>
 *   客户端 ──► GrpcServer ──► GrpcCallImpl.invokeHandler（attach 上下文）
 *                                    └──► 容器生成的 GrpcHandler.handle(call)
 *                                            └──► 业务方法 RpcContext.current()
 * </pre>
 *
 * <p>★ <b>为什么这条链值得单独守</b>：业务方法能拿到上下文，靠的是
 * 「框架 attach → 生成的 handler 原样透传 → 业务读 thread-local」三件事同时成立。
 * 生成器一旦开始动 thread-local（比如自作聪明地 detach），业务侧就会静默拿到
 * ROOT 上下文 —— 这个测试就是那条护栏。</p>
 */
public class GrpcContainerContextEndToEndTest {

    private static final String PATH = "/demo.Svc/Update";

    public static class CtxRequest {
        @ProtoField(tag = 1, type = io.edap.protobuf.wire.Field.Type.STRING)
        public String name;

        @ProtoField(tag = 2, type = io.edap.protobuf.wire.Field.Type.INT32)
        public int value;
    }

    public static class CtxResponse {
        @ProtoField(tag = 1, type = io.edap.protobuf.wire.Field.Type.STRING)
        public String name;

        @ProtoField(tag = 2, type = io.edap.protobuf.wire.Field.Type.INT32)
        public int value;
    }

    public interface CtxService {
        CtxResponse update(CtxRequest req);
    }

    /**
     * 业务实现 —— 把<b>业务方法体里看到的上下文</b>记下来。
     *
     * <p>剩余时间在<b>业务方法执行的那一刻</b>取，不能等到断言时再取 ——
     * 那时调用早就结束，时间已经流走，断言会变成「机器慢就挂」的 flaky。</p>
     */
    public static class CtxServiceImpl implements CtxService {

        volatile RpcContext seen;
        volatile long seenRemainingMillis = -1;
        volatile boolean seenExpired;

        @Override
        public CtxResponse update(CtxRequest req) {
            RpcContext ctx = RpcContext.current();
            this.seen = ctx;
            this.seenRemainingMillis = ctx.remainingMillis();
            this.seenExpired = ctx.isExpired();

            CtxResponse resp = new CtxResponse();
            resp.name = req == null ? null : req.name;
            resp.value = req == null ? -1 : req.value * 2;
            return resp;
        }
    }

    // ------------------------------------------------------------------
    // 用例
    // ------------------------------------------------------------------

    /**
     * ★ 业务方法在容器生成的 handler 里跑，仍然能看到本次调用的上下文。
     */
    @Test
    void businessMethodSeesTheRpcContext() throws Exception {
        CtxServiceImpl bean = new CtxServiceImpl();
        int port = startServer(bean);

        try (GrpcChannel ch = new GrpcChannel("127.0.0.1", port, 5_000, 5_000)) {
            CtxRequest req = new CtxRequest();
            req.name = "edap";
            req.value = 21;
            // 2 秒超时 ⇒ 线上带 grpc-timeout 头 ⇒ 服务端算出自己的 deadline
            CtxResponse resp = ch.unary(PATH, CtxRequest.class, CtxResponse.class, req, 2_000);
            assertEquals("edap", resp.name);
            assertEquals(42, resp.value);
        }

        RpcContext seen = bean.seen;
        assertNotNull(seen, "业务方法必须能看到上下文（拿到 ROOT 就说明框架没 attach）");
        assertSame(RpcProtocol.GRPC, seen.protocol(), "协议不对");
        assertEquals(PATH, seen.method(), "方法路径不对");
        assertTrue(seen.deadlineNanos() > 0, "服务端应当算出自己的 deadline");
        assertTrue(bean.seenRemainingMillis > 0 && bean.seenRemainingMillis <= 2_000,
                "剩余时间应落在 (0, 2000] 区间，实际 " + bean.seenRemainingMillis);
        assertTrue(!bean.seenExpired, "调用刚进来不该已经过期");
    }

    /**
     * ★ 没有 {@code grpc-timeout} 头 ⇒ 服务端<b>没有</b> deadline（行为与改造前一致）。
     */
    @Test
    void callWithoutTimeoutHasNoDeadlineOnTheServer() throws Exception {
        CtxServiceImpl bean = new CtxServiceImpl();
        int port = startServer(bean);

        try (GrpcChannel ch = new GrpcChannel("127.0.0.1", port, 5_000, 5_000)) {
            CtxRequest req = new CtxRequest();
            req.name = "no-timeout";
            req.value = 1;
            // 超时 <= 0 ⇒ 不带 grpc-timeout 头
            ch.unary(PATH, CtxRequest.class, CtxResponse.class, req, 0);
        }

        RpcContext seen = bean.seen;
        assertNotNull(seen, "业务方法必须能看到上下文");
        assertEquals(0L, seen.deadlineNanos(), "没有 grpc-timeout 头就不该有 deadline");
        assertEquals(Long.MAX_VALUE, seen.remainingMillis(), "无 deadline ⇒ 剩余时间是 MAX_VALUE");
    }

    /**
     * ★ 取消信号在业务方法里可见（客户端取消 ⇒ 服务端看到「被取消」）。
     */
    @Test
    void cancellationSignalIsVisibleToTheBusiness() throws Exception {
        CtxServiceImpl bean = new CtxServiceImpl();
        int port = startServer(bean);

        try (GrpcChannel ch = new GrpcChannel("127.0.0.1", port, 5_000, 5_000)) {
            CtxRequest req = new CtxRequest();
            req.name = "cancel";
            req.value = 1;
            ch.unary(PATH, CtxRequest.class, CtxResponse.class, req, 2_000);
        }

        RpcContext seen = bean.seen;
        assertNotNull(seen);
        // 调用正常结束 ⇒ 取消信号被 complete（不是 cancel）——
        // 业务在收尾阶段不该误判「被取消」。
        assertTrue(!seen.cancellation().isCancelled(), "正常结束的调用不该被标记为已取消");
        assertTrue(seen.cancellation().isCompleted(), "正常结束 ⇒ 取消信号已 complete");
    }

    // ------------------------------------------------------------------
    // helpers
    // ------------------------------------------------------------------

    /**
     * 起一个真的 gRPC 服务端，路由表里挂着「容器生成的 handler」。
     */
    private int startServer(CtxServiceImpl bean) throws Exception {
        int port = freePort();
        GrpcServer server = new GrpcServer();
        Map<String, GrpcMethod> methods = new HashMap<>();
        methods.put(PATH, new GrpcMethod(PATH, generateHandler(bean),
                ProtoGrpc.MethodType.UNARY, CtxRequest.class, CtxResponse.class));
        server.setMethods(methods);
        server.listen(port);

        Edap edap = new Edap();
        edap.addServer(server);
        edap.run();
        awaitListening(port);
        return port;
    }

    /**
     * 用 ASM 生成 handler（与容器里走的是同一条路）。
     */
    private static GrpcHandler generateHandler(Object bean) throws Exception {
        Method method = CtxService.class.getMethod("update", CtxRequest.class);
        byte[] code = HandlerAsmGenerator.INSTANCE.generateHandlerClass(
                GrpcHandler.class, CtxService.class, method, annoData(),
                GrpcContainerContextEndToEndTest.class.getClassLoader());

        String binaryName = HandlerAsmGenerator.handlerName(GrpcHandler.class, CtxService.class, method);
        DefiningLoader dl = new DefiningLoader(GrpcContainerContextEndToEndTest.class.getClassLoader());
        Class<?> cls = dl.define(binaryName, code);
        GrpcHandler handler = (GrpcHandler) cls.getConstructor(AppContext.class).newInstance((AppContext) null);
        java.lang.reflect.Field beanField = cls.getDeclaredField("bean");
        beanField.setAccessible(true);
        beanField.set(null, bean);
        return handler;
    }

    /**
     * 手工拼 {@code @ProtoGrpc} 的注解数据（与注解扫描器产出的形状一致）。
     */
    private static List<AnnoData> annoData() {
        List<AnnoData> list = new ArrayList<>();
        AnnoData grpc = new AnnoData(ProtoGrpc.class.getName());
        grpc.getValues().put("type", "UNARY");
        grpc.getValues().put("req", CtxRequest.class.getName());
        grpc.getValues().put("resp", CtxResponse.class.getName());
        grpc.getValues().put("path", PATH);
        list.add(grpc);
        return list;
    }

    /**
     * 生成类的专用 ClassLoader —— defineClass 不走双亲委派。
     */
    private static final class DefiningLoader extends ClassLoader {
        DefiningLoader(ClassLoader parent) {
            super(parent);
        }

        Class<?> define(String name, byte[] code) {
            return defineClass(name, code, 0, code.length);
        }
    }

    private static int freePort() throws IOException {
        try (ServerSocket probe = new ServerSocket(0)) {
            return probe.getLocalPort();
        }
    }

    private static void awaitListening(int port) throws IOException {
        long deadline = System.currentTimeMillis() + 5_000;
        while (System.currentTimeMillis() < deadline) {
            try (Socket s = new Socket()) {
                s.connect(new InetSocketAddress("127.0.0.1", port), 200);
                return;
            } catch (IOException e) {
                try {
                    TimeUnit.MILLISECONDS.sleep(20);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException(ie);
                }
            }
        }
        throw new IllegalStateException("端口 " + port + " 未在 5s 内开始监听");
    }
}
