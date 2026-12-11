package io.edap.protobuf.test.builder;

import io.edap.protobuf.builder.JavaBuildOption;
import io.edap.protobuf.builder.JavaBuilder;
import io.edap.protobuf.wire.Proto;
import io.edap.protobuf.wire.Service;
import io.edap.protobuf.wire.parser.ProtoParser;
import org.junit.jupiter.api.Test;

import java.util.HashMap;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 服务接口代码生成的测试：覆盖 gRPC 注解（{@code @ProtoService.serviceName}、
 * {@code @ProtoGrpc}）以及流式方法的签名生成。
 */
public class ServiceCodeGenTest {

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

    private String buildServiceCode() throws Exception {
        ProtoParser parser = new ProtoParser(PROTO);
        Proto proto = parser.parse();
        proto.setName("review.proto");
        Service service = proto.getServices().get(0);

        JavaBuildOption buildOps = new JavaBuildOption();
        buildOps.setJavaPackage("io.edap.test.grpc");
        buildOps.setIsMultipleFiles(true);
        buildOps.setOuterClassName("");
        buildOps.setChainOper(true);

        JavaBuilder builder = new JavaBuilder(new HashMap<>());
        return builder.buildService(service, 1, buildOps, new HashMap<>(), proto,
                new HashMap<>(), new HashMap<>());
    }

    @Test
    public void testServiceNameInProtoService() throws Exception {
        String code = buildServiceCode();
        assertTrue(code.contains("@ProtoService(protoFile = \"review.proto\", "
                + "serviceName = \"io.edap.test.grpc.ReviewService\")"), code);
    }

    @Test
    public void testUnaryGrpcAnnotation() throws Exception {
        String code = buildServiceCode();
        assertTrue(code.contains("@ProtoGrpc(type = ProtoGrpc.MethodType.UNARY, "
                + "req = ReviewRequest.class, resp = ReviewResponse.class, "
                + "path = \"/io.edap.test.grpc.ReviewService/GetReview\")"), code);
        assertTrue(code.contains("ReviewResponse getReview(ReviewRequest reviewRequest);"), code);
    }

    @Test
    public void testServerStreamGrpcAnnotation() throws Exception {
        String code = buildServiceCode();
        assertTrue(code.contains("@ProtoGrpc(type = ProtoGrpc.MethodType.SERVER_STREAM, "
                + "req = ReviewRequest.class, resp = ReviewResponse.class, "
                + "path = \"/io.edap.test.grpc.ReviewService/ListReviews\")"), code);
        assertTrue(code.contains("void listReviews(ReviewRequest reviewRequest, "
                + "StreamObserver<ReviewResponse> responseObserver);"), code);
    }

    @Test
    public void testClientStreamGrpcAnnotation() throws Exception {
        String code = buildServiceCode();
        assertTrue(code.contains("@ProtoGrpc(type = ProtoGrpc.MethodType.CLIENT_STREAM, "
                + "req = ReviewRequest.class, resp = ReviewResponse.class, "
                + "path = \"/io.edap.test.grpc.ReviewService/CollectReviews\")"), code);
        assertTrue(code.contains("StreamObserver<ReviewRequest> collectReviews("
                + "StreamObserver<ReviewResponse> responseObserver);"), code);
    }

    @Test
    public void testBidirectionalGrpcAnnotation() throws Exception {
        String code = buildServiceCode();
        assertTrue(code.contains("@ProtoGrpc(type = ProtoGrpc.MethodType.BIDIRECTIONAL, "
                + "req = ReviewRequest.class, resp = ReviewResponse.class, "
                + "path = \"/io.edap.test.grpc.ReviewService/Chat\")"), code);
        assertTrue(code.contains("StreamObserver<ReviewRequest> chat("
                + "StreamObserver<ReviewResponse> responseObserver);"), code);
    }

    @Test
    public void testImports() throws Exception {
        String code = buildServiceCode();
        assertTrue(code.contains("import io.edap.rpc.StreamObserver;"), code);
        assertTrue(code.contains("import io.edap.protobuf.annotation.ProtoGrpc;"), code);
        assertTrue(code.contains("import io.edap.test.grpc.ReviewRequest;"), code);
        assertTrue(code.contains("import io.edap.test.grpc.ReviewResponse;"), code);
    }
}
