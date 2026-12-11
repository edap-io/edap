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

import io.edap.container.AppContext;
import io.edap.container.BeanDef;
import io.edap.container.Capability;
import io.edap.container.Container;
import io.edap.container.EdapAppClassLoader;
import io.edap.container.mw.DeployMetaData;
import io.edap.erpc.ErpcServerInterceptor;
import io.edap.erpc.ErpcRequest;
import io.edap.erpc.ErpcResponse;
import io.edap.grpc.GrpcCall;
import io.edap.grpc.GrpcServerInterceptor;
import io.edap.microservice.Scope;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.EnumSet;
import java.util.List;
import java.util.jar.JarOutputStream;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 容器侧的<b>服务端拦截器 Bean 装配</b>测试。
 *
 * <p>验的是 {@code AppContext} 的两条动作：</p>
 * <ol>
 *   <li>应用启动（{@code start()}）时，把应用 bean 里的
 *       {@link GrpcServerInterceptor} / {@link ErpcServerInterceptor}
 *       装到<b>进程级共享</b>的 gRPC / eRPC Server 上；</li>
 *   <li>应用停止（{@code stop()}）时，把它们<b>摘掉</b>。</li>
 * </ol>
 *
 * <p>★ <b>第 2 条是安全不变量，不是清理洁癖</b>：gRPC / eRPC Server 在一个 Container 里
 * 只有<b>一个</b>实例（所有 app 共用端口）⇒ 不摘的话，本 app 已关闭（appCL 已关、bean 已销毁）
 * 的拦截器会继续挂在 Server 上，<b>处理别的 app 的请求</b> —— 拿着已死的 ClassLoader 去
 * 反序列化业务 DTO，症状是难以定位的 {@code ClassNotFoundException} / 静默不生效。</p>
 *
 * <p><b>为什么不用 {@code Container.deploy(ear)} 走全流程</b>：那需要真实 EAR 包与
 * 完整的 proto 元数据，而这个测试要验的只是「bean → Server 拦截器列表」这一段接线。
 * 这里手工造一个<b>空</b>的 AppContext（空 jar + 空 DeployMetaData ⇒ 没有路由、
 * 没有业务 bean），把拦截器 bean 塞进去，其余流程与生产一致。</p>
 *
 * <p><b>为什么不用 {@code Container.attach(edap)}</b>：attach 会真的 listen 端口
 * （gRPC 9091 / eRPC 固定端口），同模块其它测试已经占着 eRPC 那个端口 ⇒ 这里改为
 * 直接把 {@code GrpcServer} / {@code ErpcServer} 实例塞进 Container（不 listen），
 * 验的是同一段接线逻辑，不引入端口争用。</p>
 */
public class ServerInterceptorBeanTest {

    /**
     * 应用 bean —— 同时实现 gRPC / eRPC 两个服务端拦截器接口。
     *
     * <p>★ <b>同时实现两个</b>是故意的：容器是<b>分别</b>往两个 Server 上装的，
     * 只实现一个就漏掉「装错 Server」这类 bug。</p>
     */
    public static class AuditInterceptor implements GrpcServerInterceptor, ErpcServerInterceptor {

        @Override
        public void beforeCall(GrpcCall call) {
        }

        @Override
        public void beforeCall(ErpcRequest request) {
        }
    }

    // ------------------------------------------------------------------
    // 用例
    // ------------------------------------------------------------------

    /**
     * ★ 应用启动 ⇒ 拦截器 bean 装到<b>两个</b>进程级共享 Server 上；
     * 应用停止 ⇒ 从两个 Server 上摘掉。
     */
    @Test
    public void interceptorBeanIsInstalledOnStartAndRemovedOnStop(@TempDir Path tmp) throws Throwable {
        Container container = newContainer();

        AppContext ctx = newAppContext(container, tmp);
        registerInterceptorBean(ctx);

        // ---- 启动前：两个 Server 上都还没有拦截器 ----
        assertTrue(container.grpcServer().interceptors().isEmpty(), "启动前 gRPC Server 上不该有拦截器");
        assertTrue(container.erpcServer().interceptors().isEmpty(), "启动前 eRPC Server 上不该有拦截器");

        ctx.start();
        AuditInterceptor bean;
        try {
            bean = (AuditInterceptor) ctx.beans().getBean("auditInterceptor");

            assertSame(bean, container.grpcServer().interceptors().get(0),
                    "拦截器 bean 必须装到进程级共享的 gRPC Server 上");
            assertSame(bean, container.erpcServer().interceptors().get(0),
                    "拦截器 bean 必须装到进程级共享的 eRPC Server 上");
        } finally {
            ctx.stop();
        }

        // ---- 停止后：必须摘掉 ----
        // ★ bean 实例在 stop 里已被销毁（beans.destroyAllSingletons）⇒ 用 stop 前
        //   抓住的那个引用来断言「Server 上不再挂着它」。
        assertFalse(container.grpcServer().interceptors().contains(bean),
                "stop 之后 gRPC Server 上不该还挂着本 app 的拦截器");
        assertFalse(container.erpcServer().interceptors().contains(bean),
                "stop 之后 eRPC Server 上不该还挂着本 app 的拦截器");
    }

    /**
     * ★ 摘的是<b>本 app 装上去的那一个</b>，不是「把 Server 上的全清了」。
     *
     * <p>Server 是进程级共享的 ⇒ 别的 app 装的拦截器不能被本 app 的 stop 误伤。</p>
     */
    @Test
    public void stopDoesNotRemoveInterceptorsOfOtherApps(@TempDir Path tmp) throws Throwable {
        Container container = newContainer();

        // 别的 app 装的拦截器（直接编程式装到共享 Server 上，模拟另一个 ctx）
        GrpcServerInterceptor otherApp = new GrpcServerInterceptor() {
        };
        container.grpcServer().addInterceptor(otherApp);

        AppContext ctx = newAppContext(container, tmp);
        registerInterceptorBean(ctx);
        ctx.start();
        try {
            assertTrue(container.grpcServer().interceptors().contains(otherApp),
                    "别的 app 的拦截器不该被本 app 顶掉");
        } finally {
            ctx.stop();
        }

        assertTrue(container.grpcServer().interceptors().contains(otherApp),
                "本 app stop 之后，别的 app 的拦截器必须还在");
    }

    // ------------------------------------------------------------------
    // 脚手架
    // ------------------------------------------------------------------

    /**
     * 造一个 Container：带 GRPC / ERPC 两个 Server 实例，但<b>不 listen</b>（不占端口）。
     *
     * <p>{@code attach()} 会 listen 端口 + 建框架级 Bean 容器；这里只借用后者的初始化
     * （{@code initContainerBeans()}），端口那部分换成不 listen 的 Server 实例。</p>
     */
    private static Container newContainer() throws Exception {
        Container container = new Container(new File("ignored"), EnumSet.of(Capability.GRPC, Capability.ERPC));
        io.edap.Edap edap = new io.edap.Edap();
        // attach 之前 env / edap 是 null —— AppContext 构造与 initContainerBeans 都要用
        setField(container, "edap", edap);
        setField(container, "env", edap.getProps().child("container"));
        setField(container, "grpcServer", new io.edap.grpc.server.GrpcServer());
        setField(container, "erpcServer", new io.edap.erpc.server.ErpcServer());
        invokePrivate(container, "initContainerBeans");
        return container;
    }

    /**
     * 造一个「空」AppContext：空 jar + 空 DeployMetaData ⇒ 没有路由、没有业务 bean。
     */
    private static AppContext newAppContext(Container container, Path tmp) throws Exception {
        File jar = emptyJar(tmp.resolve("empty-app.jar").toFile());
        EdapAppClassLoader appCL = new EdapAppClassLoader(jar, ServerInterceptorBeanTest.class.getClassLoader());
        return new AppContext(container, "app1", "v1", appCL, new DeployMetaData());
    }

    /**
     * 把拦截器注册成 bean（等价于应用里写一个 {@code @MicroServiceBean} 的实现类）。
     */
    private static void registerInterceptorBean(AppContext ctx) {
        BeanDef def = new BeanDef("auditInterceptor", AuditInterceptor.class, Scope.SINGLETON,
                List.of(), List.of(), null, null, 0);
        ctx.beans().register(def);
    }

    /**
     * 造一个空 jar —— AppContext 只需要一个能打开的 jar（扫描逻辑读的是 DeployMetaData，
     * 不读 jar 内容）。
     */
    private static File emptyJar(File target) throws IOException {
        try (OutputStream out = Files.newOutputStream(target.toPath());
             JarOutputStream jar = new JarOutputStream(out)) {
            // 空 jar：只要是合法 zip（中央目录 + EOCD）就能被 NestedJarFile 打开
        }
        return target;
    }

    /**
     * 设一个私有字段 —— 与 {@code ErpcRoutingTest} 同一手法（那里设的是 Container.registry）。
     */
    private static void setField(Object target, String name, Object value) throws Exception {
        Field f = target.getClass().getDeclaredField(name);
        f.setAccessible(true);
        f.set(target, value);
    }

    /**
     * 调一个私有方法 —— 与 {@code ErpcRoutingTest} 调 {@code rebuildErpcMapping} 同一手法。
     */
    private static void invokePrivate(Object target, String name) throws Exception {
        Method m = target.getClass().getDeclaredMethod(name);
        m.setAccessible(true);
        m.invoke(target);
    }
}
