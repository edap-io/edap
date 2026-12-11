package io.edap.protobuf.test.builder;

import io.edap.protobuf.builder.JavaBuildOption;
import io.edap.protobuf.codegen.IfaceGenerator;
import io.edap.protobuf.wire.Proto;
import io.edap.protobuf.wire.parser.ProtoParser;
import org.junit.jupiter.api.Test;

import javax.tools.JavaCompiler;
import javax.tools.ToolProvider;
import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 生成代码的可编译性测试。
 *
 * <p>四种调用形态生成的签名分别是
 * {@code Resp m(Req)}、{@code void m(Req, StreamObserver<Resp>)}、
 * {@code StreamObserver<Req> m(StreamObserver<Resp>)}（客户端流式与双向流式同形），
 * 依赖 {@code io.edap.rpc.StreamObserver}；本测试把生成出来的源码真正编译一遍，
 * 确保四种调用形态的生成结果都能通过 javac。
 */
public class GeneratedSourceCompileTest {

    private static final String PROTO = "syntax = \"proto3\";\n"
            + "package io.edap.test.grpc;\n"
            + "option java_package = \"io.edap.test.grpc\";\n"
            + "\n"
            + "message ReviewRequest {\n"
            + "    string id = 1;\n"
            + "}\n"
            + "\n"
            + "message ReviewResponse {\n"
            + "    string content = 1;\n"
            + "}\n"
            + "\n"
            + "service ReviewService {\n"
            + "    rpc GetReview(ReviewRequest) returns (ReviewResponse);\n"
            + "    rpc ListReviews(ReviewRequest) returns (stream ReviewResponse);\n"
            + "    rpc CollectReviews(stream ReviewRequest) returns (ReviewResponse);\n"
            + "    rpc Chat(stream ReviewRequest) returns (stream ReviewResponse);\n"
            + "}\n";

    @Test
    public void testGeneratedSourceCompiles() throws Exception {
        Path srcPath = Files.createTempDirectory("edap-grpc-codegen");
        try {
            ProtoParser parser = new ProtoParser(PROTO);
            Proto proto = parser.parse();
            proto.setName("review.proto");

            JavaBuildOption buildOption = new JavaBuildOption();
            buildOption.setChainOper(true);
            buildOption.setEdapRpc(false);

            IfaceGenerator generator = new IfaceGenerator(srcPath.toFile(),
                    Collections.singletonList(proto), new java.util.HashMap<>());
            generator.setBuildOption(buildOption);
            generator.generate();

            List<File> sources;
            try (Stream<Path> walk = Files.walk(srcPath)) {
                sources = walk.filter(p -> p.toString().endsWith(".java"))
                        .map(Path::toFile)
                        .collect(Collectors.toList());
            }
            assertTrue(sources.size() >= 3, "生成的源文件数=" + sources.size());

            JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
            assertNotNull(compiler, "需要 JDK（不是 JRE）才能编译生成的源码");
            Path outPath = Files.createTempDirectory("edap-grpc-codegen-out");
            List<String> args = new ArrayList<>();
            args.add("-d");
            args.add(outPath.toString());
            args.add("-classpath");
            args.add(System.getProperty("java.class.path"));
            for (File source : sources) {
                args.add(source.getAbsolutePath());
            }
            int result = compiler.run(null, null, System.err, args.toArray(new String[0]));
            assertTrue(result == 0, "生成的源码编译失败");
        } finally {
            deleteRecursive(srcPath.toFile());
        }
    }

    private void deleteRecursive(File file) {
        File[] children = file.listFiles();
        if (children != null) {
            for (File child : children) {
                deleteRecursive(child);
            }
        }
        //noinspection ResultOfMethodCallIgnored
        file.delete();
    }
}
