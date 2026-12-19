package com.sharkat.aiagent.focusbuddy.agent;

import com.alibaba.cloud.ai.autoconfigure.dashscope.DashScopeChatProperties;
import com.alibaba.cloud.ai.autoconfigure.dashscope.DashScopeConnectionProperties;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sharkat.aiagent.focusbuddy.support.LoopbackModelRateLimitFixture;
import com.sharkat.aiagent.focusbuddy.model.AppUser;
import com.sharkat.aiagent.focusbuddy.model.UserStatus;
import com.sharkat.aiagent.focusbuddy.service.TaskSuggestionConfiguration;
import com.sharkat.aiagent.focusbuddy.service.TaskSuggestionService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.metadata.ChatGenerationMetadata;
import org.springframework.ai.chat.metadata.ChatResponseMetadata;
import org.springframework.ai.chat.metadata.DefaultUsage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

import java.net.SocketTimeoutException;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.*;

import static com.sharkat.aiagent.focusbuddy.agent.QwenScheduleModel.Status.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

@ExtendWith(OutputCaptureExtension.class)
class QwenScheduleModelTest {
    private final ChatModel chat = mock(ChatModel.class);
    private final QwenCallTransport transport = new QwenCallTransport(new ObjectMapper(), LoopbackModelRateLimitFixture.allow());
    private final ExecutorService workers = new ThreadPoolExecutor(1, 1, 0, TimeUnit.MILLISECONDS,
            new SynchronousQueue<>(), new ThreadPoolExecutor.AbortPolicy());

    @AfterEach
    void stopWorker() {
        workers.shutdownNow();
        transport.close();
    }

    @Test
    void distinguishesDisabledAndMissingKeyWithoutCallingModel() {
        var connection = new DashScopeConnectionProperties();
        connection.setApiKey("not-configured");
        var settings = new DashScopeChatProperties();
        assertThat(new QwenScheduleModel(connection, settings, workers, false, transport).generate("input", "disabled").status())
                .isEqualTo(AI_DISABLED);
        assertThat(new QwenScheduleModel(connection, settings, workers, true, transport).generate("input", "missing").status())
                .isEqualTo(API_KEY_MISSING);
        verifyNoInteractions(chat);
    }

    @Test
    void logsAvailableMetadataWithoutRecordingPayloads(CapturedOutput logs) {
        when(chat.call(any(Prompt.class))).thenReturn(new ChatResponse(
                List.of(new Generation(new AssistantMessage("private-model-output"),
                        ChatGenerationMetadata.builder().finishReason("stop").build())),
                ChatResponseMetadata.builder().usage(new DefaultUsage(12, 5, 17)).build()));

        String requestId = UUID.randomUUID().toString();
        var result = model(Duration.ofSeconds(2)).generate("private-model-prompt", requestId);

        assertThat(result.status()).isEqualTo(RESPONSE_RECEIVED);
        assertThat(result.providerOutcome()).isEqualTo(ModelCallLog.ProviderOutcome.NOT_SENT);
        assertThat(result.started()).isTrue();
        assertThat(logs.getAll()).containsPattern("requestId=" + requestId + " .*status=RESPONSE_RECEIVED elapsedMs=\\d+"
                        + " finishReason=stop outputChars=20 toolCalls=0 promptTokens=12 completionTokens=5 totalTokens=17")
                .doesNotContain("private-model-prompt", "private-model-output");
        verify(chat, times(1)).call(any(Prompt.class));
    }

    @Test
    void separatesProviderFailureAndInvalidResponse(CapturedOutput logs) {
        when(chat.call(any(Prompt.class))).thenThrow(new IllegalStateException("private-cookie"));
        String failedRequest = UUID.randomUUID().toString();
        assertThat(model(Duration.ofSeconds(2)).generate("input", failedRequest).status()).isEqualTo(MODEL_REQUEST_FAILED);
        assertThat(logs.getAll()).containsPattern("requestId=" + failedRequest + " .*status=MODEL_REQUEST_FAILED .*"
                + "finishReason=unavailable .*totalTokens=unavailable .*exceptionType=IllegalStateException")
                .doesNotContain("private-cookie");

        doReturn(new ChatResponse(List.of(new Generation(new AssistantMessage("partial"),
                ChatGenerationMetadata.builder().finishReason("length").build())))).when(chat).call(any(Prompt.class));
        String invalidRequest = UUID.randomUUID().toString();
        QwenScheduleModel.Result invalid;
        try (var responseWorker = Executors.newSingleThreadExecutor()) {
            invalid = new QwenScheduleModel(chat, responseWorker, Duration.ofSeconds(2)).generate("input", invalidRequest);
        }
        assertThat(invalid.status()).isEqualTo(MODEL_RESPONSE_INVALID);
        assertThat(invalid.output()).isNull();
        assertThat(logs.getAll()).containsPattern("requestId=" + invalidRequest + " .*status=MODEL_RESPONSE_INVALID .*finishReason=length");
        verify(chat, times(2)).call(any(Prompt.class));
    }

    @Test
    void distinguishesPoolRejectionFromTimeoutAndCancelsTheWait(CapturedOutput logs) throws Exception {
        var inWorker = new CountDownLatch(1);
        var interrupted = new CountDownLatch(1);
        when(chat.call(any(Prompt.class))).thenAnswer(call -> {
            inWorker.countDown();
            try {
                new CountDownLatch(1).await();
                return null;
            } catch (InterruptedException failure) {
                interrupted.countDown();
                throw failure;
            }
        });
        String timeoutRequest = UUID.randomUUID().toString();
        String busyRequest = UUID.randomUUID().toString();
        try (var callers = Executors.newSingleThreadExecutor()) {
            var pending = callers.submit(() -> model(Duration.ofSeconds(2)).generate("input", timeoutRequest));
            assertThat(inWorker.await(2, TimeUnit.SECONDS)).isTrue();
            var rejected = model(Duration.ofSeconds(2)).generate("input", busyRequest);
            assertThat(rejected.status()).isEqualTo(MODEL_BUSY);
            assertThat(rejected.providerOutcome()).isEqualTo(ModelCallLog.ProviderOutcome.NOT_SENT);
            assertThat(rejected.started()).isFalse();
            assertThat(pending.get(4, TimeUnit.SECONDS).status()).isEqualTo(MODEL_TIMEOUT);
            assertThat(interrupted.await(2, TimeUnit.SECONDS)).isTrue();
        }
        assertThat(logs.getAll()).containsPattern("requestId=" + busyRequest + " .*status=MODEL_BUSY .*modelCallStarted=false")
                .containsPattern("requestId=" + timeoutRequest + " .*status=MODEL_TIMEOUT .*modelCallStarted=true");
        verify(chat, times(1)).call(any(Prompt.class));
    }

    @Test
    void sharedTaskSuggestionWorkersRejectScheduleWithoutCallingChat(CapturedOutput logs) throws Exception {
        var occupied = new CountDownLatch(2);
        var release = new CountDownLatch(1);
        var shared = new TaskSuggestionConfiguration().taskSuggestionWorkers();
        var suggestion = new TaskSuggestionService(() -> new AppUser(1, "Fixture", UserStatus.ACTIVE), input -> {
            occupied.countDown();
            try {
                if (!release.await(5, TimeUnit.SECONDS)) throw new IllegalStateException("Fixture deadline");
            } catch (InterruptedException failure) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(failure);
            }
            return """
                    {"title":"Review","steps":["Open","Read"],"stepEstimatedMinutes":[5,10],"suggestedFirstStep":"Open",
                     "suggestedTimeboxSeconds":300,"reason":"Small start","evidenceRecordIds":[]}
                    """;
        }, new ObjectMapper(), shared, Duration.ofSeconds(6));
        try (var callers = Executors.newFixedThreadPool(2)) {
            var first = callers.submit(() -> suggestion.suggest("Review notes"));
            var second = callers.submit(() -> suggestion.suggest("Review slides"));
            try {
                assertThat(occupied.await(4, TimeUnit.SECONDS)).isTrue();
                String requestId = UUID.randomUUID().toString();
                var result = new QwenScheduleModel(chat, shared, Duration.ofSeconds(2)).generate("fixture", requestId);
                assertThat(result.status()).isEqualTo(MODEL_BUSY);
                assertThat(result.started()).isFalse();
                assertThat(logs.getAll()).containsPattern("requestId=" + requestId + " .*status=MODEL_BUSY .*modelCallStarted=false");
                verify(chat, never()).call(any(Prompt.class));
            } finally {
                release.countDown();
            }
            assertThat(first.get(5, TimeUnit.SECONDS).title()).isEqualTo("Review");
            assertThat(second.get(5, TimeUnit.SECONDS).title()).isEqualTo("Review");
        } finally {
            shared.shutdownNow();
        }
    }

    @Test
    void classifiesEmptyResponseWithoutRetry(CapturedOutput logs) {
        when(chat.call(any(Prompt.class))).thenReturn(new ChatResponse(List.of()));
        String requestId = UUID.randomUUID().toString();
        var result = model(Duration.ofSeconds(2)).generate("fixture", requestId);
        assertThat(result.status()).isEqualTo(MODEL_RESPONSE_INVALID);
        assertThat(result.output()).isNull();
        assertThat(logs.getAll()).containsPattern("requestId=" + requestId + " .*status=MODEL_RESPONSE_INVALID .*modelCallStarted=true");
        verify(chat, times(1)).call(any(Prompt.class));
    }

    @Test
    void providerTransportTimeoutIsAlsoClassifiedAsTimeout() {
        when(chat.call(any(Prompt.class))).thenThrow(new IllegalStateException(new SocketTimeoutException()));
        assertThat(model(Duration.ofSeconds(2)).generate("input", UUID.randomUUID().toString()).status()).isEqualTo(MODEL_TIMEOUT);
        verify(chat, times(1)).call(any(Prompt.class));
    }

    private QwenScheduleModel model(Duration timeout) {
        return new QwenScheduleModel(chat, workers, timeout);
    }
}
