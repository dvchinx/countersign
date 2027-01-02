package io.github.dvchinx.countersign.autoconfigure;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.dvchinx.countersign.core.model.Decision;
import io.github.dvchinx.countersign.core.model.EvaluationResult;
import io.github.dvchinx.countersign.core.model.EvaluationResult.Basis;
import io.github.dvchinx.countersign.core.model.JsonArray;
import io.github.dvchinx.countersign.core.model.JsonObject;
import io.github.dvchinx.countersign.core.model.JsonString;
import io.github.dvchinx.countersign.core.model.JsonValue;
import io.github.dvchinx.countersign.core.model.ToolInvocation;
import io.github.dvchinx.countersign.core.policy.InvalidPolicyException;
import io.github.dvchinx.countersign.core.policy.PolicyEngine;
import io.github.dvchinx.countersign.springai.spel.SpelCondition;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.regex.MatchResult;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.core.io.ByteArrayResource;

/**
 * Runs the cookbook of {@code docs/guides/policy-conditions.md} exactly as written: each YAML is read from the guide,
 * so an example that stops working fails here. Also checks what the guide says about SpEL's less obvious rules.
 */
class PolicyConditionsGuideTest {

    private static final String GUIDE = read(Path.of("..", "docs", "guides", "policy-conditions.md"));
    private static final JsonObject NO_ARGS = JsonObject.empty();

    private static String read(Path path) {
        try {
            return Files.readString(path);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** The YAML block under a cookbook heading. */
    private static String recipe(String heading) {
        int section = GUIDE.indexOf("\n### " + heading + "\n");
        assertThat(section).as("heading '%s'", heading).isNotNegative();
        int start = GUIDE.indexOf("```yaml\n", section) + "```yaml\n".length();
        return GUIDE.substring(start, GUIDE.indexOf("```", start));
    }

    private static Recipe load(String heading) {
        return new Recipe(recipe(heading));
    }

    /** The policies of one recipe, loaded by the starter as an application would. */
    private record Recipe(String yaml) {

        EvaluationResult evaluate(String tool, JsonObject args, @Nullable String principal) {
            EvaluationResult[] result = new EvaluationResult[1];
            new ApplicationContextRunner()
                    .withInitializer(context -> {
                        try {
                            new YamlPropertySourceLoader()
                                    .load("recipe", new ByteArrayResource(yaml.getBytes()))
                                    .forEach(context.getEnvironment().getPropertySources()::addFirst);
                        } catch (IOException e) {
                            throw new UncheckedIOException(e);
                        }
                    })
                    .withConfiguration(AutoConfigurations.of(CountersignAutoConfiguration.class))
                    .run(context -> result[0] = context.getBean(PolicyEngine.class)
                            .evaluate(new ToolInvocation("inv-1", tool, args, principal, null, Instant.now())));
            return result[0];
        }

        Decision.Type decide(String tool, JsonObject args) {
            return evaluate(tool, args, null).decision().type();
        }
    }

    private static JsonObject amount(String amount) {
        return JsonObject.builder().put("amount", new BigDecimal(amount)).build();
    }

    private static JsonObject text(String name, String value) {
        return JsonObject.builder().put(name, value).build();
    }

    private static JsonObject recipients(String... addresses) {
        return JsonObject.builder()
                .put(
                        "recipients",
                        new JsonArray(Stream.of(addresses)
                                .<JsonValue>map(JsonString::of)
                                .toList()))
                .build();
    }

    private static boolean matches(String expression, JsonObject args) {
        return SpelCondition.parse(expression).matches(ToolInvocation.of("any_tool", args));
    }

    @Test
    void testsEveryRecipe() {
        String cookbook = GUIDE.substring(GUIDE.indexOf("\n## Cookbook\n"));

        List<String> headings = Pattern.compile("(?m)^### (.+)$")
                .matcher(cookbook)
                .results()
                .map((MatchResult match) -> match.group(1))
                .toList();

        assertThat(headings)
                .containsExactly(
                        "Allow small amounts, ask for the rest",
                        "Block destructive SQL",
                        "Only some people",
                        "Refuse a call that leaves out an argument",
                        "Only email your own domain",
                        "Check every item of a list",
                        "Read inside an object",
                        "Choose tools with a glob, and use a condition for the exception");
    }

    @Test
    void allowsSmallAmountsAndAsksForTheRest() {
        Recipe recipe = load("Allow small amounts, ask for the rest");

        assertThat(recipe.decide("payments_transfer", amount("1000"))).isEqualTo(Decision.Type.ALLOW);
        assertThat(recipe.decide("payments_transfer", amount("1000.01"))).isEqualTo(Decision.Type.REQUIRE_APPROVAL);
        assertThat(recipe.decide("payments_transfer", amount("-5"))).isEqualTo(Decision.Type.REQUIRE_APPROVAL);
        assertThat(recipe.decide("payments_transfer", NO_ARGS)).isEqualTo(Decision.Type.REQUIRE_APPROVAL);

        EvaluationResult amountAsText = recipe.evaluate("payments_transfer", text("amount", "5000"), null);
        assertThat(amountAsText.decision().type()).isEqualTo(Decision.Type.DENY);
        assertThat(amountAsText.basis()).isEqualTo(Basis.EVALUATION_FAILED);
    }

    @Test
    void blocksDestructiveSqlOnAnyLine() {
        Recipe recipe = load("Block destructive SQL");

        assertThat(recipe.decide("db_query", text("query", "SELECT *\nFROM accounts")))
                .isEqualTo(Decision.Type.ALLOW);
        assertThat(recipe.decide("db_query", text("query", "drop table accounts")))
                .isEqualTo(Decision.Type.DENY);
        assertThat(recipe.evaluate("db_query", text("query", "SELECT 1;\nDROP\nTABLE accounts"), null)
                        .policyId())
                .isEqualTo("no-destructive-sql");
        assertThat(recipe.decide("db_query", NO_ARGS)).isEqualTo(Decision.Type.DENY);
    }

    @Test
    void allowsOnlySomePeople() {
        Recipe recipe = load("Only some people");

        assertThat(recipe.evaluate("payments_refund", NO_ARGS, "bob").decision().type())
                .isEqualTo(Decision.Type.ALLOW);
        assertThat(recipe.evaluate("payments_refund", NO_ARGS, "mallory").basis())
                .isEqualTo(Basis.DEFAULT_DECISION);
        assertThat(recipe.evaluate("payments_refund", NO_ARGS, null).basis()).isEqualTo(Basis.DEFAULT_DECISION);
    }

    @Test
    void refusesACallThatLeavesOutAnArgument() {
        Recipe recipe = load("Refuse a call that leaves out an argument");

        assertThat(recipe.decide("reports_export", text("account", "A-1"))).isEqualTo(Decision.Type.ALLOW);
        assertThat(recipe.decide("reports_export", text("account", "  "))).isEqualTo(Decision.Type.DENY);
        assertThat(recipe.evaluate("reports_export", NO_ARGS, null).decision())
                .isEqualTo(Decision.deny("Say which account to export"));
    }

    @Test
    void emailsOnlyTheOwnDomain() {
        Recipe recipe = load("Only email your own domain");

        assertThat(recipe.decide("mail_send", text("to", "Ana.P@Example.com"))).isEqualTo(Decision.Type.ALLOW);
        for (String outside : List.of(
                "ana@evil.test", "someone@evil.test,ana@example.com", "ana@example.com.evil.test", "ana@exampleXcom")) {
            assertThat(recipe.decide("mail_send", text("to", outside)))
                    .as(outside)
                    .isEqualTo(Decision.Type.REQUIRE_APPROVAL);
        }
        assertThat(recipe.decide("mail_send", NO_ARGS)).isEqualTo(Decision.Type.REQUIRE_APPROVAL);
    }

    @Test
    void checksEveryItemOfAList() {
        Recipe recipe = load("Check every item of a list");

        assertThat(recipe.decide("mail_send_many", recipients("ana@example.com", "bo@example.com")))
                .isEqualTo(Decision.Type.ALLOW);
        assertThat(recipe.decide("mail_send_many", recipients("ana@example.com", "x@evil.test")))
                .isEqualTo(Decision.Type.DENY);
        assertThat(recipe.decide("mail_send_many", recipients())).isEqualTo(Decision.Type.DENY);
        assertThat(recipe.decide("mail_send_many", NO_ARGS)).isEqualTo(Decision.Type.DENY);
    }

    @Test
    void readsInsideAnObject() {
        Recipe recipe = load("Read inside an object");

        assertThat(recipe.decide(
                        "orders_ship",
                        JsonObject.builder()
                                .put("address", text("country", "CO"))
                                .build()))
                .isEqualTo(Decision.Type.ALLOW);
        assertThat(recipe.evaluate("orders_ship", NO_ARGS, null).basis()).isEqualTo(Basis.DEFAULT_DECISION);
    }

    @Test
    void usesAConditionForTheExceptionToAGlob() {
        Recipe recipe = load("Choose tools with a glob, and use a condition for the exception");

        assertThat(recipe.decide("files_read", NO_ARGS)).isEqualTo(Decision.Type.ALLOW);
        assertThat(recipe.decide("files_delete", NO_ARGS)).isEqualTo(Decision.Type.REQUIRE_APPROVAL);
    }

    @Test
    void treatsMissingArgumentsAsTheGuideSays() {
        assertThat(matches("#args['amount'] == null", NO_ARGS)).isTrue();
        assertThat(matches("#args['amount'] > 1000", NO_ARGS)).isFalse();
        assertThat(matches("#args['amount'] <= 1000", NO_ARGS)).isTrue();
        assertThat(matches("#args['amount'] != null and #args['amount'] <= 1000", NO_ARGS))
                .isFalse();
        assertThat(matches("#args['customer']?.['country'] == 'CO'", NO_ARGS)).isFalse();
        assertThat(matches("#principle == null", NO_ARGS)).isTrue();
        for (String failing : List.of(
                "#args['amount'] matches '[0-9]+'", "#args['customer']['country'] == 'CO'", "#principal matches 'a'")) {
            assertThatThrownBy(() -> matches(failing, NO_ARGS)).as(failing).isInstanceOf(RuntimeException.class);
        }
    }

    @Test
    void readsNumbersAndTextAsTheGuideSays() {
        assertThat(matches("#args['amount'] > 1000.50", amount("1000.51"))).isTrue();
        assertThat(matches("#args['amount'] > 3000000000L", amount("3000000001")))
                .isTrue();
        assertThatThrownBy(() -> SpelCondition.parse("#args['amount'] > 3000000000"))
                .isInstanceOf(InvalidPolicyException.class);
        assertThatThrownBy(() -> matches("#args.amount > 1", amount("5"))).isInstanceOf(RuntimeException.class);
        assertThat(matches("#args['amount'] == 5000", text("amount", "5000"))).isFalse();
        assertThatThrownBy(() -> matches("#args['amount'] > 1000", text("amount", "5000")))
                .isInstanceOf(RuntimeException.class);

        JsonObject twoLines = text("query", "DROP\nTABLE accounts");
        assertThat(matches("#args['query'] matches '(?i).*\\bdrop\\b.*'", twoLines))
                .isFalse();
        assertThat(matches("#args['query'] matches '(?is).*\\bdrop\\b.*'", twoLines))
                .isTrue();
        assertThat(matches("#args['path'] matches '(?s)/public/.*'", text("path", "/public/a.txt")))
                .isTrue();
        assertThat(matches("#args['currency'] matches '(?i)eur'", text("currency", "EUR")))
                .isTrue();
    }
}
