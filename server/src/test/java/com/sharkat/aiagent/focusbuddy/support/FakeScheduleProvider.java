package com.sharkat.aiagent.focusbuddy.support;

import com.alibaba.cloud.ai.autoconfigure.dashscope.DashScopeChatProperties;
import com.alibaba.cloud.ai.autoconfigure.dashscope.DashScopeConnectionProperties;
import com.alibaba.cloud.ai.dashscope.chat.DashScopeChatOptions;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sharkat.aiagent.focusbuddy.agent.QwenCallTransport;
import com.sharkat.aiagent.focusbuddy.agent.QwenScheduleModel;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

public final class FakeScheduleProvider implements AutoCloseable {
    private final AtomicInteger requests = new AtomicInteger();
    private final HttpServer server;
    private final QwenCallTransport transport;
    private final ExecutorService modelWorker = Executors.newSingleThreadExecutor();
    private final QwenScheduleModel model;
    private volatile int status = 200;

    public FakeScheduleProvider(ObjectMapper json, String completion) throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            try (exchange) {
                json.readTree(exchange.getRequestBody());
                requests.incrementAndGet();
                var body = json.writeValueAsBytes(Map.of("request_id", "fake", "output", Map.of("choices", List.of(Map.of(
                        "finish_reason", "stop", "message", Map.of("role", "assistant", "content", completion)))),
                        "usage", Map.of("input_tokens", 19, "output_tokens", 7, "total_tokens", 26)));
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(status, body.length);
                exchange.getResponseBody().write(body);
            }
        });
        String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
        var connection = new DashScopeConnectionProperties();
        connection.setBaseUrl(baseUrl);
        connection.setApiKey("fake-schedule-key");
        var chat = new DashScopeChatProperties();
        chat.setBaseUrl(baseUrl);
        chat.setOptions(DashScopeChatOptions.builder().withModel("schedule-fixture")
                .withMultiModel(false).withEnableThinking(false).build());
        transport = new QwenCallTransport(json, LoopbackModelRateLimitFixture.allow());
        model = new QwenScheduleModel(connection, chat, modelWorker, true, transport);
        server.start();
    }

    public int requests() { return requests.get(); }

    public void status(int status) { this.status = status; }

    public QwenScheduleModel.Result generate(String input, String traceId) {
        return model.generate(input, traceId);
    }

    @Override
    public void close() {
        server.stop(0);
        modelWorker.shutdownNow();
        transport.close();
    }
}
