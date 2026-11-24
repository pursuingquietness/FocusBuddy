package com.sharkat.aiagent.focusbuddy.agent;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelOption;
import io.netty.channel.ChannelOutboundHandlerAdapter;
import io.netty.channel.ChannelPromise;
import io.netty.handler.codec.http.HttpRequest;
import io.netty.resolver.dns.DnsAddressResolverGroup;
import io.netty.util.ReferenceCountUtil;
import org.springframework.core.ResolvableType;
import org.springframework.http.HttpMethod;
import org.springframework.http.ReactiveHttpInputMessage;
import org.springframework.http.client.ClientHttpResponse;
import org.springframework.http.client.ReactorClientHttpRequestFactory;
import org.springframework.http.client.reactive.ReactorClientHttpConnector;
import org.springframework.http.codec.ServerSentEventHttpMessageReader;
import org.springframework.web.client.ResponseErrorHandler;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientResponseException;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.reactive.function.client.WebClientResponseException;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.netty.http.client.HttpClient;
import reactor.netty.resources.ConnectionProvider;
import reactor.netty.resources.LoopResources;
import reactor.netty.transport.NameResolverProvider;

import java.io.IOException;
import java.net.URI;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

/** Private transport for the three FocusBuddy Qwen entry points. */
public final class QwenCallTransport implements AutoCloseable {
    private static final ThreadLocal<ModelCallLog> SYNC_CALL = new ThreadLocal<>();
    private static final Duration SHUTDOWN = Duration.ofSeconds(5);
    private final ConnectionProvider pool = ConnectionProvider.builder("focusbuddy-qwen")
            .maxConnections(4)
            .pendingAcquireMaxCount(4)
            .pendingAcquireTimeout(Duration.ofSeconds(5))
            .build();
    private final LoopResources loops = LoopResources.create("focusbuddy-qwen-io", 2, true);
    // An explicit resolver avoids the transport's shared resolver cache retaining these private loops.
    private final DnsAddressResolverGroup resolver = NameResolverProvider.builder().build().newNameResolverGroup(loops, false);
    private final HttpClient sync;
    private final HttpClient stream;
    private final ObjectMapper json;

    public QwenCallTransport(ObjectMapper json) {
        this(json, Duration.ofSeconds(5), Duration.ofSeconds(20));
    }

    QwenCallTransport(ObjectMapper json, Duration connectTimeout, Duration readIdleTimeout) {
        this.json = json;
        sync = configure(HttpClient.create(pool), connectTimeout, readIdleTimeout);
        stream = configure(HttpClient.newConnection(), connectTimeout, readIdleTimeout);
    }

    private HttpClient configure(HttpClient client, Duration connectTimeout, Duration readIdleTimeout) {
        return client.resolver(resolver)
                .runOn(loops, false)
                .option(ChannelOption.CONNECT_TIMEOUT_MILLIS, Math.toIntExact(connectTimeout.toMillis()))
                .responseTimeout(readIdleTimeout)
                .disableRetry(true);
    }

    static <T> T callSynchronously(ModelCallLog call, Supplier<T> work) {
        ModelCallLog previous = SYNC_CALL.get();
        SYNC_CALL.set(call);
        try {
            return work.get();
        } finally {
            if (previous == null) SYNC_CALL.remove();
            else SYNC_CALL.set(previous);
        }
    }

    RestClient.Builder restClient() {
        return RestClient.builder().requestFactory((uri, method) -> {
            // Resolve on the caller thread. The transport callbacks capture the exchange explicitly.
            HttpClient bound = observe(sync, SYNC_CALL.get());
            return new ReactorClientHttpRequestFactory(bound).createRequest(uri, method);
        });
    }

    WebClient.Builder webClient() {
        return WebClient.builder()
                .clientConnector((method, uri, request) -> Mono.deferContextual(context ->
                        new ReactorClientHttpConnector(observe(stream, context.getOrDefault(ModelCallLog.class, null)))
                                .connect(method, uri, request)))
                .codecs(codecs -> codecs.customCodecs().registerWithDefaultConfig(new ObservedEvents(json)))
                .filter((request, next) -> next.exchange(request).flatMap(response -> {
                    if (!response.statusCode().isError()) return Mono.just(response);
                    int status = response.statusCode().value();
                    return response.releaseBody().then(Mono.error(
                            new WebClientResponseException("Qwen HTTP error", status, "", null, null, null)));
                }));
    }

    static ResponseErrorHandler sanitizedHttpErrors() {
        return new ResponseErrorHandler() {
            @Override
            public boolean hasError(ClientHttpResponse response) throws IOException {
                return response.getStatusCode().isError();
            }

            @Override
            public void handleError(URI uri, HttpMethod method, ClientHttpResponse response) throws IOException {
                throw new RestClientResponseException("Qwen HTTP error", response.getStatusCode().value(),
                        "", null, null, null);
            }
        };
    }

    private static HttpClient observe(HttpClient client, ModelCallLog call) {
        if (call == null) return client;
        int logicalAttempt = call.beginLogicalAttempt();
        var active = new AtomicReference<ModelCallLog.HttpAttempt>();
        return client.doOnRequest((request, connection) -> {
            var attempt = call.beginHttpAttempt(logicalAttempt, connection);
            active.set(attempt);
            connection.addHandlerLast("focusbuddy-qwen-write", new ChannelOutboundHandlerAdapter() {
                @Override
                public void write(ChannelHandlerContext context, Object message, ChannelPromise promise) {
                    if (message instanceof HttpRequest) {
                        context.pipeline().remove(this);
                        if (!attempt.startWriting()) {
                            ReferenceCountUtil.release(message);
                            promise.tryFailure(new CancellationException());
                            return;
                        }
                    }
                    context.write(message, promise);
                }
            });
        }).doAfterRequest((request, connection) -> active.get().sent())
                .doOnResponse((response, connection) -> active.get().response(response.status().code()))
                .doAfterResponseSuccess((response, connection) -> active.get().responseFinished())
                .doOnError((request, failure) -> markAttemptFailed(active.get()),
                        (response, failure) -> markAttemptFailed(active.get()));
    }

    private static void markAttemptFailed(ModelCallLog.HttpAttempt attempt) {
        if (attempt != null) attempt.failed();
    }

    @Override
    public void close() {
        try {
            pool.disposeLater().block(SHUTDOWN);
        } finally {
            try {
                resolver.close();
            } finally {
                loops.disposeLater(Duration.ZERO, SHUTDOWN).block(SHUTDOWN.plusSeconds(1));
            }
        }
    }

    private static final class ObservedEvents extends ServerSentEventHttpMessageReader {
        private final ObjectMapper json;

        private ObservedEvents(ObjectMapper json) { this.json = json; }

        @Override
        public Flux<Object> read(ResolvableType type, ReactiveHttpInputMessage message, Map<String, Object> hints) {
            return super.read(type, message, hints).transformDeferredContextual((events, context) -> {
                ModelCallLog call = context.getOrDefault(ModelCallLog.class, null);
                return call == null ? events : events.doOnNext(event -> observeFrame(call, event));
            });
        }

        private void observeFrame(ModelCallLog call, Object event) {
            if (!(event instanceof String data) || data.isBlank() || "[DONE]".equals(data.trim())) return;
            try {
                var usage = json.readTree(data).path("usage");
                call.providerFrame(token(usage, "input_tokens"), token(usage, "output_tokens"),
                        token(usage, "total_tokens"));
            } catch (JsonProcessingException invalid) {
                // The SDK still receives the original event and owns response validation.
                call.providerFrame(null, null, null);
            }
        }

        private static Integer token(JsonNode usage, String name) {
            var node = usage.path(name);
            return node.isIntegralNumber() && node.canConvertToInt() && node.intValue() >= 0 ? node.intValue() : null;
        }
    }
}
