/*
 * Copyright 2020 The edap Project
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

package io.edap.data.jdbc.jdbc.test;

import io.edap.data.jdbc.DaoOption;
import io.edap.data.jdbc.JdbcEntityDaoGenerator;
import io.edap.data.jdbc.jdbc.test.entity.DemoIntId;
import io.edap.util.internal.GeneratorClassInfo;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.util.ASMifier;
import org.objectweb.asm.util.TraceClassVisitor;

import java.io.PrintWriter;

/**
 * 调试工具：把生成出来的 Dao 实现类的字节码 dump 出来。
 *
 * <p>直接用生成器产出字节码 —— 之前这里引用的是一个签入仓库的「生成物」类，
 * 那份类一旦和生成器不同步，测试就会跑到旧代码上去（而且会遮蔽运行期生成的类）。</p>
 *
 * @date : 2019/12/25
 */
public class Asm {
    public static void main(String[] args) {
        int flags = ClassReader.SKIP_DEBUG;

        MethodVisitor mv;

        System.out.println("short Max=" + Short.MAX_VALUE);

        GeneratorClassInfo gci = new JdbcEntityDaoGenerator(DemoIntId.class, new DaoOption()).getClassInfo();
        ClassReader cr = new ClassReader(gci.clazzBytes);
        cr.accept(new TraceClassVisitor(null, new ASMifier(), new PrintWriter(
                System.out)), flags);
    }
}
