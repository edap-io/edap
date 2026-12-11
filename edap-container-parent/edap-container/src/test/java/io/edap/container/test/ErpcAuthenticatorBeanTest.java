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
import io.edap.erpc.ErpcAuthResult;
import io.edap.erpc.ErpcAuthenticator;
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

import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;

/**
 * 容器侧的<b>连接级鉴权器 Bean 装配</b>测试。
 *
 * <p>验的是 {@code AppContext} 的两条动作：</p>
 * <ol>
 *   <li>应用启动（{@code start()}）时，把应用 bean 里的 {@link ErpcAuthenticator}
 *       装到<b>进程级共享</b>的 eRPC Server 上；</li>
 *   <li>应用停止（{@code stop()}）时，把它<b>摘掉</b>。</li>
 * </ol>
 *
 * <p>★ <b>鉴权器与拦截器的模型不同</b>：拦截器是「装一堆」，鉴权器是
 * <b>一个槽位</b>（{@code ErpcServer#setAuthenticator}）⇒ 多个 app 各带一个时
 * <b>先装的生效</b>、后装的<b>不覆盖</b>（覆盖会让先启动的 app 突然失去鉴权策略）。
 * 这两条规则都在这里钉住。</p>
 *
 * <p>脚手架与 {@link ServerInterceptorBeanTest} 同一套（空 jar + 空 DeployMetaData
 * ⇒ 没有路由、没有业务 bean），验的只是「bean → Server 鉴权器槽位」这一段接线。</p>
 */
public class ErpcAuthenticatorBeanTest {

    /**
     * 应用 bean —— 一个总是通过的鉴权器。
     */
    public static class AllowAllAuthenticator implements ErpcAuthenticator {
        @Override
        public ErpcAuthResult authenticate(String credential) {
            return ErpcAuthResult.ok("app1");
        }
    }

    /**
     * 另一个 app 的鉴权器。
     */
    public static class OtherAuthenticator implements ErpcAuthenticator {
        @Override
        public ErpcAuthResult authenticate(String credential) {
            return ErpcAuthResult.ok("app2");
        }
    }

    // ------------------------------------------------------------------
    // 用例
    // ------------------------------------------------------------------

    /**
     * ★ 应用启动 ⇒ 鉴权器 bean 装到进程级共享的 eRPC Server 上；
     * 应用停止 ⇒ 从 Server 上摘掉。
     */
    @Test
    public void authenticatorBeanIsInstalledOnStartAndRemovedOnStop(@TempDir Path tmp) throws Throwable {
        Container container = newContainer();

        AppContext ctx = newAppContext(container, tmp);
        registerAuthenticatorBean(ctx, "authenticator", AllowAllAuthenticator.class);

        assertNull(container.erpcServer().getAuthenticator(), "启动前 eRPC Server 上不该有鉴权器");

        ctx.start();
        AllowAllAuthenticator bean;
        try {
            bean = (AllowAllAuthenticator) ctx.beans().getBean("authenticator");
            assertSame(bean, container.erpcServer().getAuthenticator(),
                "鉴权器 bean 必须装到进程级共享的 eRPC Server 上");
        } finally {
            ctx.stop();
        }

        // ★ 停掉以后必须摘 —— 槽位里留着已随 appCL 销毁的 bean，
        //   下次别的 app 装鉴权器就会撞上「槽位已被占」。
        assertNull(container.erpcServer().getAuthenticator(),
            "stop 之后 eRPC Server 上不该还挂着本 app 的鉴权器");
    }

    /**
     * ★ <b>槽位被别的 app 占了 ⇒ 本 app 的不覆盖</b>。
     *
     * <p>覆盖会让先启动的 app 突然失去鉴权策略 ⇒ 宁可不生效。</p>
     */
    @Test
    public void authenticatorSlotIsNotOverwritten(@TempDir Path tmp) throws Throwable {
        Container container = newContainer();
        // 别的 app 先装了（直接编程式装到共享 Server 上，模拟另一个 ctx）
        OtherAuthenticator otherApp = new OtherAuthenticator();
        container.erpcServer().setAuthenticator(otherApp);

        AppContext ctx = newAppContext(container, tmp);
        registerAuthenticatorBean(ctx, "authenticator", AllowAllAuthenticator.class);
        ctx.start();
        try {
            assertSame(otherApp, container.erpcServer().getAuthenticator(),
                "先装的鉴权器不能被后装的顶掉");
        } finally {
            ctx.stop();
        }

        // ★ 本 app stop 时不能把别的 app 的鉴权器摘掉
        assertSame(otherApp, container.erpcServer().getAuthenticator(),
            "本 app stop 之后，别的 app 的鉴权器必须还在");
    }

    // ------------------------------------------------------------------
    // 脚手架
    // ------------------------------------------------------------------

    /**
     * 造一个 Container：带 ERPC Server 实例，但<b>不 listen</b>（不占端口）。
     */
    private static Container newContainer() throws Exception {
        Container container = new Container(new File("ignored"), EnumSet.of(Capability.GRPC, Capability.ERPC));
        io.edap.Edap edap = new io.edap.Edap();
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
        EdapAppClassLoader appCL = new EdapAppClassLoader(jar, ErpcAuthenticatorBeanTest.class.getClassLoader());
        return new AppContext(container, "app1", "v1", appCL, new DeployMetaData());
    }

    /**
     * 把鉴权器注册成 bean（等价于应用里写一个 {@code @MicroServiceBean} 的实现类）。
     */
    private static void registerAuthenticatorBean(AppContext ctx, String name, Class<?> type) {
        BeanDef def = new BeanDef(name, type, Scope.SINGLETON,
                List.of(), List.of(), null, null, 0);
        ctx.beans().register(def);
    }

    /**
     * 造一个空 jar —— AppContext 只需要一个能打开的 jar。
     */
    private static File emptyJar(File target) throws IOException {
        try (OutputStream out = Files.newOutputStream(target.toPath());
             JarOutputStream jar = new JarOutputStream(out)) {
            // 空 jar：只要是合法 zip（中央目录 + EOCD）就能被 NestedJarFile 打开
        }
        return target;
    }

    /**
     * 设一个私有字段 —— 与 {@link ServerInterceptorBeanTest} 同一手法。
     */
    private static void setField(Object target, String name, Object value) throws Exception {
        Field f = target.getClass().getDeclaredField(name);
        f.setAccessible(true);
        f.set(target, value);
    }

    /**
     * 调一个私有方法 —— 与 {@link ServerInterceptorBeanTest} 同一手法。
     */
    private static void invokePrivate(Object target, String name) throws Exception {
        Method m = target.getClass().getDeclaredMethod(name);
        m.setAccessible(true);
        m.invoke(target);
    }
}
