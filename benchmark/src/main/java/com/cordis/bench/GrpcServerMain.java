package com.cordis.bench;

import com.cordis.demo.proto.DemoProto;
import com.cordis.demo.proto.DeviceServiceGrpc;
import io.grpc.Server;
import io.grpc.ServerBuilder;
import io.grpc.stub.StreamObserver;

import java.nio.file.Files;
import java.nio.file.Path;

/**
 * 独立进程 gRPC Mock 后端，用于「真实跨进程网络压测视角」。
 * 将监听端口写入 --port-file 供压测客户端读取；后端只返回固定 RESP 风格的 protobuf 响应，
 * 确保瓶颈落在被测 Java 侧而非后端。
 *
 * <pre>
 * java -cp ... com.cordis.bench.GrpcServerMain 0 /tmp/bench-grpc.port
 * </pre>
 */
public final class GrpcServerMain {

    private GrpcServerMain() {
    }

    public static void main(String[] args) throws Exception {
        int requestedPort = args.length > 0 ? Integer.parseInt(args[0]) : 0;
        Path portFile = args.length > 1 ? Path.of(args[1]) : null;
        Server server = ServerBuilder.forPort(requestedPort)
                .addService(new DeviceServiceGrpc.DeviceServiceImplBase() {
                    @Override
                    public void query(DemoProto.QueryRequest req,
                                      StreamObserver<DemoProto.QueryResponse> obs) {
                        obs.onNext(DemoProto.QueryResponse.newBuilder()
                                .setStatus("ok:" + req.getDeviceName()).build());
                        obs.onCompleted();
                    }

                    @Override
                    public void control(DemoProto.ControlRequest req,
                                        StreamObserver<DemoProto.ControlResponse> obs) {
                        obs.onNext(DemoProto.ControlResponse.newBuilder().setSuccess(true).build());
                        obs.onCompleted();
                    }
                }).build().start();
        if (portFile != null) {
            if (portFile.getParent() != null) {
                Files.createDirectories(portFile.getParent());
            }
            Files.writeString(portFile, String.valueOf(server.getPort()));
        }
        System.out.println("GRPC_SERVER_READY port=" + server.getPort());
        Runtime.getRuntime().addShutdownHook(new Thread(server::shutdownNow));
        server.awaitTermination();
    }
}
