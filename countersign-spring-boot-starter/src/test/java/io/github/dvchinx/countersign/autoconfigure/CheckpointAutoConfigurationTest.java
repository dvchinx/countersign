package io.github.dvchinx.countersign.autoconfigure;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import io.github.dvchinx.countersign.core.audit.InMemoryAuditSink;
import io.github.dvchinx.countersign.core.model.Checkpoint;
import io.github.dvchinx.countersign.core.model.Receipt;
import io.github.dvchinx.countersign.core.receipt.ReceiptChain;
import io.github.dvchinx.countersign.core.receipt.ReceiptException;
import io.github.dvchinx.countersign.core.receipt.ReceiptVerifier;
import io.github.dvchinx.countersign.core.receipt.VerificationResult;
import io.github.dvchinx.countersign.core.spi.CheckpointSink;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.model.chat.client.autoconfigure.ChatClientAutoConfiguration;
import org.springframework.ai.model.tool.autoconfigure.ToolCallingAutoConfiguration;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.ApplicationContext;

/** Signed checkpoints published by the starter (ADR 0017). */
@ExtendWith(OutputCaptureExtension.class)
class CheckpointAutoConfigurationTest {

    private static final KeyPair KEYS = generateKeys();

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(
                    ToolCallingAutoConfiguration.class,
                    ChatClientAutoConfiguration.class,
                    CountersignAutoConfiguration.class))
            .withPropertyValues(
                    "countersign.receipts.signing-key="
                            + Base64.getEncoder()
                                    .encodeToString(KEYS.getPrivate().getEncoded()),
                    "countersign.policies[0].id=reads",
                    "countersign.policies[0].tools=db_*",
                    "countersign.policies[0].decision=allow")
            .withBean(ChatModel.class, () -> new ScriptedChatModel("db_query", "{\"query\":\"SELECT 1\"}"));

    /** Keeps every checkpoint it is given, as a witness would. */
    static final class RecordingSink implements CheckpointSink {

        final List<Checkpoint> checkpoints = new CopyOnWriteArrayList<>();
        final AtomicBoolean down = new AtomicBoolean(false);

        @Override
        public void publish(Checkpoint checkpoint) {
            if (down.get()) {
                throw new IllegalStateException("witness unreachable");
            }
            checkpoints.add(checkpoint);
        }
    }

    private static void callTool(ApplicationContext context, DemoTools tools) {
        context.getBean(ChatClient.Builder.class)
                .build()
                .prompt("query")
                .tools(tools)
                .call()
                .content();
    }

    @Test
    void publishesTheStreamsStartAndItsHeadAtShutdownSoTheStoredStreamVerifiesAgainstThem() {
        RecordingSink sink = new RecordingSink();
        AtomicReference<String> streamId = new AtomicReference<>();
        List<Receipt> stored = new ArrayList<>();

        runner.withBean(CheckpointSink.class, () -> sink).run(context -> {
            await().until(() -> !sink.checkpoints.isEmpty());
            callTool(context, new DemoTools());
            streamId.set(context.getBean(ReceiptChain.class).streamId());
            stored.addAll(context.getBean(InMemoryAuditSink.class).receipts());
        });

        assertThat(sink.checkpoints).extracting(Checkpoint::sequence).containsExactly(0L, 1L);
        ReceiptVerifier verifier = new ReceiptVerifier(KEYS.getPublic());
        assertThat(verifier.verify(streamId.get(), stored, sink.checkpoints))
                .isEqualTo(new VerificationResult.Valid(1));
        // Deleting the stream from the audit store is detected against the witness.
        assertThat(verifier.verify(streamId.get(), List.of(), sink.checkpoints))
                .isEqualTo(new VerificationResult.Invalid(0, 1, VerificationResult.Problem.TRUNCATED));
    }

    @Test
    void publishesAtEveryIntervalOnlyWhenTheStreamHasMoved() {
        RecordingSink sink = new RecordingSink();

        runner.withBean(CheckpointSink.class, () -> sink)
                .withPropertyValues("countersign.receipts.checkpoints.interval=20ms")
                .run(context -> {
                    await().until(() -> !sink.checkpoints.isEmpty());
                    Thread.sleep(200);
                    assertThat(sink.checkpoints).hasSize(1);

                    callTool(context, new DemoTools());

                    await().atMost(Duration.ofSeconds(5)).until(() -> sink.checkpoints.size() == 2);
                    assertThat(sink.checkpoints.get(1).sequence()).isEqualTo(1);
                });

        // The head did not move after the last checkpoint, so stopping adds none.
        assertThat(sink.checkpoints).hasSize(2);
    }

    @Test
    void logsCheckpointsByDefaultAndSaysSoAtStartup(CapturedOutput output) {
        runner.run(context -> {
            assertThat(context).hasSingleBean(CheckpointPublisher.class);
            await().until(() -> output.getAll().contains("Countersign checkpoint {"));
            assertThat(output)
                    .contains("checkpoints every PT1M to LoggingCheckpointSink")
                    .contains("\"sequence\":0,\"signature\":\"")
                    .contains("\"type\":\"checkpoint\"}");
        });
    }

    @Test
    void canBeTurnedOffWithAWarning(CapturedOutput output) {
        runner.withPropertyValues("countersign.receipts.checkpoints.enabled=false")
                .run(context -> {
                    assertThat(context).doesNotHaveBean(CheckpointPublisher.class);
                    assertThat(output)
                            .contains("checkpoints off")
                            .contains("Countersign checkpoints are off")
                            .doesNotContain("Countersign checkpoint {");
                });
    }

    @Test
    void refusesToStartWithAnIntervalThatIsNotPositive() {
        runner.withPropertyValues("countersign.receipts.checkpoints.interval=0s")
                .run(context -> {
                    assertThat(context).hasFailed();
                    assertThat(context.getStartupFailure())
                            .rootCause()
                            .isInstanceOf(ReceiptException.class)
                            .hasMessageContaining(
                                    "countersign.receipts.checkpoints.interval must be a positive duration");
                });
    }

    @Test
    void keepsGuardingToolCallsWhileTheWitnessIsDownAndRetriesLater(CapturedOutput output) {
        RecordingSink sink = new RecordingSink();
        sink.down.set(true);
        DemoTools tools = new DemoTools();

        runner.withConfiguration(AutoConfigurations.of(CountersignObservabilityAutoConfiguration.class))
                .withBean(MeterRegistry.class, SimpleMeterRegistry::new)
                .withBean(CheckpointSink.class, () -> sink)
                .withPropertyValues("countersign.receipts.checkpoints.interval=20ms")
                .run(context -> {
                    MeterRegistry registry = context.getBean(MeterRegistry.class);
                    await().until(() -> failed(registry) > 0);

                    callTool(context, tools);
                    assertThat(tools.queries).isEqualTo(1);
                    assertThat(output).contains("Countersign could not publish a checkpoint of receipt stream");

                    sink.down.set(false);
                    await().atMost(Duration.ofSeconds(5)).until(() -> !sink.checkpoints.isEmpty());
                    // The stream's head is published, not the start that failed: it covers the start too.
                    assertThat(sink.checkpoints.getFirst().sequence()).isEqualTo(1);
                    assertThat(registry.counter(CheckpointMetrics.CHECKPOINTS, "outcome", "published")
                                    .count())
                            .isEqualTo(1);
                });
    }

    private static double failed(MeterRegistry registry) {
        return registry.counter(CheckpointMetrics.CHECKPOINTS, "outcome", "failed")
                .count();
    }

    private static KeyPair generateKeys() {
        try {
            return KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }
}
