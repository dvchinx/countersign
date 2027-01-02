package io.github.dvchinx.countersign.autoconfigure.guide;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.dvchinx.countersign.audit.jdbc.JdbcAuditSink;
import io.github.dvchinx.countersign.core.model.Checkpoint;
import io.github.dvchinx.countersign.core.model.Decision;
import io.github.dvchinx.countersign.core.model.EvaluationResult;
import io.github.dvchinx.countersign.core.model.JsonObject;
import io.github.dvchinx.countersign.core.model.Receipt;
import io.github.dvchinx.countersign.core.model.ToolInvocation;
import io.github.dvchinx.countersign.core.receipt.ArgumentsHmac;
import io.github.dvchinx.countersign.core.receipt.CheckpointJson;
import io.github.dvchinx.countersign.core.receipt.Ed25519ReceiptSigner;
import io.github.dvchinx.countersign.core.receipt.ReceiptChain;
import io.github.dvchinx.countersign.core.receipt.ReceiptVerifier;
import io.github.dvchinx.countersign.core.receipt.VerificationResult.Problem;
import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * Keeps {@code docs/guides/verifying-receipts.md} true: its Java is the code in this package, and each kind of tampering
 * it describes is done to a real table and reported as the guide says.
 */
class VerifyingReceiptsGuideTest {

    private static final Path GUIDE = Path.of("..", "docs", "guides", "verifying-receipts.md");
    private static final Path SOURCES =
            Path.of("src", "test", "java", "io", "github", "dvchinx", "countersign", "autoconfigure", "guide");
    private static final String HMAC_KEY = Base64.getEncoder().encodeToString(new byte[32]);
    private static final String STREAM = "bank-1";

    private static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:17-alpine");
    private static JdbcTemplate sql;
    private static JdbcAuditSink store;

    private final KeyPair keys = newKeys();
    private final ReceiptChain chain = ReceiptChain.start(
            STREAM, new Ed25519ReceiptSigner(keys.getPrivate()), ArgumentsHmac.fromBase64(HMAC_KEY), Clock.systemUTC());
    private final List<Checkpoint> checkpoints = new ArrayList<>();

    @BeforeAll
    static void createStore() {
        POSTGRES.start();
        DriverManagerDataSource dataSource =
                new DriverManagerDataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
        JdbcAuditSink.createSchema(dataSource);
        sql = new JdbcTemplate(dataSource);
        // What someone with owner rights on the table can do, and the signatures have to reveal.
        sql.execute("ALTER TABLE countersign_receipt DISABLE TRIGGER USER");
        store = new JdbcAuditSink(dataSource);
    }

    @BeforeEach
    void recordFiveCallsAndACheckpoint() {
        sql.update("DELETE FROM countersign_receipt");
        for (int i = 1; i <= 5; i++) {
            store.append(chain.append(
                    ToolInvocation.of(
                            "payments_transfer",
                            JsonObject.builder()
                                    .put("to", "ACME")
                                    .put("amount", new BigDecimal(i * 1000))
                                    .build()),
                    EvaluationResult.matched("transfers", Decision.allow())));
        }
        checkpoints.add(chain.checkpoint());
    }

    private static KeyPair newKeys() {
        try {
            return KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private String report() {
        return report(new ReceiptVerifier(keys.getPublic()));
    }

    private String report(ReceiptVerifier verifier) {
        return String.join("\n", VerifyReceipts.verifyAll(store, verifier, checkpoints));
    }

    private static String failed(Problem problem, int sequence) {
        return "FAILED " + STREAM + ": " + problem + " at sequence " + sequence;
    }

    @Test
    void showsOnlyCodeThatCompiles() throws IOException {
        String sources;
        try (var files = Files.list(SOURCES)) {
            sources = files.map(VerifyingReceiptsGuideTest::read).collect(Collectors.joining("\n"));
        }
        List<String> snippets = Pattern.compile("```java\n(.*?)```", Pattern.DOTALL)
                .matcher(read(GUIDE))
                .results()
                .map(match -> match.group(1))
                .toList();

        assertThat(snippets)
                .hasSize(2)
                .allSatisfy(snippet -> assertThat(lines(sources)).contains(lines(snippet)));
    }

    /** The text without indentation, because a snippet in the guide starts at the left margin. */
    private static String lines(String code) {
        return Arrays.stream(code.split("\n")).map(String::strip).collect(Collectors.joining("\n"));
    }

    private static String read(Path path) {
        try {
            return Files.readString(path);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    @Test
    void explainsEveryProblem() {
        assertThat(read(GUIDE))
                .contains(Arrays.stream(Problem.values())
                        .map(problem -> "| `" + problem + "` |")
                        .toList());
    }

    @Test
    void passesAnUntouchedStream() {
        assertThat(report()).isEqualTo("OK " + STREAM + ": 5 receipts, 5 covered by checkpoints");
    }

    @Test
    void readsCheckpointsFromTheApplicationLog(@TempDir Path directory) throws IOException {
        Path log = Files.writeString(
                directory.resolve("app.log"),
                "2027-01-02T10:00:00Z INFO Started Bank\n2027-01-02T10:01:00Z INFO 1 --- [main] checkpoint : "
                        + "Countersign checkpoint " + CheckpointJson.write(checkpoints.getFirst()) + "\n");

        assertThat(VerifyReceipts.readCheckpoints(log)).isEqualTo(checkpoints);
    }

    @Test
    void reportsAnEditedReceipt() {
        sql.update("UPDATE countersign_receipt SET principal = 'mallory' WHERE sequence_number = 3");

        assertThat(report()).isEqualTo(failed(Problem.HASH_MISMATCH, 3));
    }

    @Test
    void reportsAnEditedLink() {
        sql.update("UPDATE countersign_receipt SET previous_hash = hash WHERE sequence_number = 3");

        assertThat(report()).isEqualTo(failed(Problem.CHAIN_BROKEN, 3));
    }

    @Test
    void reportsAReceiptDeletedFromTheMiddleAtTheNextOne() {
        sql.update("DELETE FROM countersign_receipt WHERE sequence_number = 3");

        assertThat(report()).isEqualTo(failed(Problem.SEQUENCE_GAP, 4));
    }

    @Test
    void reportsDeletedLastReceiptsOnlyWithACheckpoint() {
        sql.update("DELETE FROM countersign_receipt WHERE sequence_number > 3");

        assertThat(report()).isEqualTo(failed(Problem.TRUNCATED, 5));

        checkpoints.clear();
        assertThat(report()).isEqualTo("OK " + STREAM + ": 3 receipts, 0 covered by checkpoints");
    }

    @Test
    void reportsADeletedStream() {
        sql.update("DELETE FROM countersign_receipt");

        assertThat(report()).isEqualTo(failed(Problem.TRUNCATED, 5));
    }

    @Test
    void reportsAKeyThatIsNotTrusted() {
        assertThat(report(new ReceiptVerifier(newKeys().getPublic()))).isEqualTo(failed(Problem.BAD_SIGNATURE, 1));
    }

    @Test
    void reportsAForgedCheckpoint() {
        Checkpoint real = checkpoints.removeFirst();
        checkpoints.add(new Checkpoint(STREAM, 9, real.hash(), real.timestamp(), real.signature()));

        assertThat(report()).isEqualTo(failed(Problem.BAD_CHECKPOINT_SIGNATURE, 9));
    }

    @Test
    void reportsAStreamRewrittenWithTheSigningKey() {
        ReceiptChain forged = ReceiptChain.start(
                STREAM,
                new Ed25519ReceiptSigner(keys.getPrivate()),
                ArgumentsHmac.fromBase64(HMAC_KEY),
                Clock.systemUTC());
        sql.update("DELETE FROM countersign_receipt");
        for (int i = 1; i <= 5; i++) {
            store.append(forged.append(
                    ToolInvocation.of("accounts_balance", JsonObject.empty()),
                    EvaluationResult.matched("balances", Decision.allow())));
        }

        assertThat(report()).isEqualTo(failed(Problem.CHECKPOINT_MISMATCH, 5));
    }

    @Test
    void reportsARowThatIsNotAReceipt() {
        sql.update("UPDATE countersign_receipt SET decision = 'MAYBE' WHERE sequence_number = 3");

        assertThat(report()).startsWith("FAILED " + STREAM + ": ").contains("bank-1#3 is not a valid receipt");
    }

    @Test
    void confirmsSuspectedArguments() {
        Receipt receipt = store.stream(STREAM).getFirst();
        String argsHmacKey = HMAC_KEY;

        JsonObject suspected = JsonObject.builder()
                .put("to", "ACME")
                .put("amount", new BigDecimal("1000.00"))
                .build();
        boolean same = ArgumentsHmac.fromBase64(argsHmacKey).hex(suspected).equals(receipt.argsHmac());

        assertThat(same).isTrue();
    }
}
