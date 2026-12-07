package io.github.dvchinx.countersign.springai.annotation;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Repeatable;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Binds a policy from configuration to this {@code @Tool} method (ADR 0019).
 *
 * <pre>{@code
 * @Tool(name = "payments_transfer", description = "Transfer money between accounts")
 * @ToolPolicy(id = "transfers-need-approval")
 * public TransferResult transfer(String from, String to, BigDecimal amount) { ... }
 * }</pre>
 *
 * <pre>{@code
 * countersign:
 *   policies:
 *     - id: transfers-need-approval
 *       when: "#args['amount'] > 1000"
 *       decision: require-approval
 * }</pre>
 *
 * <p>A policy's {@code tools} globs name tools by the text the model sees, which the tool's code owns: rename the tool,
 * or add one next to it, and the policy silently stops covering it. This annotation puts the link next to the code
 * instead. The tool joins the policy's targets, as if its name were in {@code tools}, and follows the method through
 * renames. The policy keeps everything else from configuration (condition, decision, reason, priority and mode), so
 * operators still change what it does without a release. A policy named by this annotation may have no {@code tools}
 * at all.
 *
 * <p>The id can name a configured policy ({@code countersign.policies}) or a {@code Policy} bean. Startup fails,
 * naming the method and the id, when the id matches no policy, when it names a policy from {@link RequiresApproval},
 * or when the method is not a {@code @Tool}: a binding that silently does nothing would leave the tool less protected
 * than its developer thinks. To keep a policy but stop it from blocking, set its {@code mode} to {@code monitor}.
 *
 * <p>Repeat it to bind several policies. The Countersign starter finds it at startup by scanning the application's
 * packages, as for {@link RequiresApproval}, so it works for tool objects that are not Spring beans. An application
 * that builds its own {@code PolicyEngine} applies the bindings with {@link ToolPolicyBindings}.
 *
 * <p>This annotation does not define what the policy does. For a rule that must live in code, use a {@code Policy}
 * bean, or {@link RequiresApproval} for an approval that configuration must never skip.
 */
@Target(ElementType.METHOD)
@Retention(RetentionPolicy.RUNTIME)
@Documented
@Repeatable(ToolPolicy.List.class)
public @interface ToolPolicy {

    /**
     * The id of the policy this tool joins, as written under {@code countersign.policies} or given to a {@code Policy}
     * bean.
     *
     * @return the policy id
     */
    String id();

    /**
     * Holds repeated {@link ToolPolicy} annotations. Written by the compiler; use {@code @ToolPolicy} several times
     * instead.
     */
    @Target(ElementType.METHOD)
    @Retention(RetentionPolicy.RUNTIME)
    @Documented
    @interface List {

        /**
         * The repeated annotations.
         *
         * @return the annotations, in declaration order
         */
        ToolPolicy[] value();
    }
}
