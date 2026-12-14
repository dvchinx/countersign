package io.github.dvchinx.countersign.autoconfigure;

import io.github.dvchinx.countersign.core.audit.InMemoryAuditSink;
import io.github.dvchinx.countersign.core.guard.ToolCallGuard;
import io.github.dvchinx.countersign.core.model.Decision;
import io.github.dvchinx.countersign.core.policy.EnforcementMode;
import io.github.dvchinx.countersign.core.policy.Policy;
import io.github.dvchinx.countersign.core.policy.PolicyEngine;
import io.github.dvchinx.countersign.core.receipt.ArgumentsHmac;
import io.github.dvchinx.countersign.core.receipt.ReceiptChain;
import io.github.dvchinx.countersign.core.receipt.ReceiptException;
import io.github.dvchinx.countersign.core.redaction.RedactionRule;
import io.github.dvchinx.countersign.core.spi.ApprovalGateway;
import io.github.dvchinx.countersign.core.spi.AuditSink;
import io.github.dvchinx.countersign.core.spi.CheckpointSink;
import io.github.dvchinx.countersign.core.spi.DecisionListener;
import io.github.dvchinx.countersign.core.spi.PrincipalResolver;
import io.github.dvchinx.countersign.core.spi.ReceiptSigner;
import io.github.dvchinx.countersign.core.spi.Redactor;
import io.github.dvchinx.countersign.springai.annotation.ToolPolicyBindings;
import io.github.dvchinx.countersign.springai.internal.CountersignToolCallingBeanPostProcessor;
import io.github.dvchinx.countersign.springai.security.SpringSecurityPrincipalResolver;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ThreadLocalRandom;
import java.util.stream.Stream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ListableBeanFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.AutoConfigurationPackages;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBooleanProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.security.core.context.SecurityContextHolderStrategy;

/**
 * Auto-configuration for Countersign: builds the policy engine from {@code countersign.policies}, sets up signed
 * receipts and the audit sink, and guards every tool call made through Spring AI.
 *
 * <p>Every bean backs off when the application defines its own of the same type, so any part can be replaced: a
 * persistent {@link AuditSink}, a KMS-backed {@link ReceiptSigner}, a {@link CheckpointSink} that keeps checkpoints
 * out of the audit store's reach, or a {@link PolicyEngine} built in code.
 * {@link Policy} beans are added to the configured policies, {@link RedactionRule} beans to the configured redaction
 * rules, {@link Redactor} beans can be named in {@code countersign.redactions[n].redactors} by their bean name, and every
 * {@link DecisionListener} bean hears about each decision.
 *
 * <p>Tool methods in the application's packages are scanned at startup: {@code @RequiresApproval} adds a mandatory
 * policy, and {@code @ToolPolicy} adds the tool to the configured policy or {@link Policy} bean it names (ADR 0019).
 * A {@link PolicyEngine} of the application's own must apply those bindings with {@link ToolPolicyBindings#apply}, or
 * startup fails: a binding that silently does nothing would leave its tool less protected than its developer thinks.
 *
 * <p>When Spring Security is on the classpath, the signed-in user becomes the principal of every tool call that does
 * not carry one in its tool context ({@link SpringSecurityPrincipalResolver}); a {@link PrincipalResolver} bean of the
 * application's own replaces it.
 *
 * <p>With {@code countersign.enabled=false} nothing is guarded, and a warning says so at startup.
 */
@AutoConfiguration
public class CountersignAutoConfiguration {

    private static final Logger LOG = LoggerFactory.getLogger(CountersignAutoConfiguration.class);

    /** The beans that guard tool calls. */
    @Configuration(proxyBeanMethods = false)
    @ConditionalOnBooleanProperty(name = "countersign.enabled", matchIfMissing = true)
    @EnableConfigurationProperties(CountersignProperties.class)
    static class Enabled {

        @Bean
        static CountersignToolCallingBeanPostProcessor countersignToolCallingBeanPostProcessor(
                ObjectProvider<ToolCallGuard> guard) {
            return new CountersignToolCallingBeanPostProcessor(guard);
        }

        /**
         * {@code @RequiresApproval} and {@code @ToolPolicy} on tool methods, found in the application's packages and
         * any configured ones.
         */
        @Bean
        ToolAnnotations countersignToolAnnotations(CountersignProperties properties, ApplicationContext context) {
            Set<String> packages = new LinkedHashSet<>(properties.getAnnotationPackages());
            if (AutoConfigurationPackages.has(context)) {
                packages.addAll(AutoConfigurationPackages.get(context));
            }
            ClassLoader classLoader = context.getClassLoader();
            return ToolAnnotations.scan(
                    packages, classLoader != null ? classLoader : CountersignAutoConfiguration.class.getClassLoader());
        }

        @Bean
        @ConditionalOnMissingBean
        PolicyEngine countersignPolicyEngine(
                CountersignProperties properties, ObjectProvider<Policy> policyBeans, ToolAnnotations annotations) {
            List<Policy> policies =
                    new ArrayList<>(PolicyFactory.fromProperties(properties.getPolicies(), annotations.bindings()));
            policyBeans.orderedStream().forEach(policies::add);
            return new PolicyEngine(
                    ToolPolicyBindings.apply(policies, annotations.bindings()),
                    annotations.mandatory(),
                    PolicyFactory.defaultDecision(properties),
                    properties.getMode());
        }

        @Bean
        @ConditionalOnMissingBean
        ReceiptSigner countersignReceiptSigner(CountersignProperties properties) {
            CountersignProperties.Receipts receipts = properties.getReceipts();
            return ReceiptKeys.signer(receipts.getSigningKey(), receipts.isRequireKeys());
        }

        @Bean
        @ConditionalOnMissingBean
        ArgumentsHmac countersignArgumentsHmac(CountersignProperties properties) {
            CountersignProperties.Receipts receipts = properties.getReceipts();
            return ReceiptKeys.argumentsHmac(receipts.getArgsHmacKey(), receipts.isRequireKeys());
        }

        @Bean
        @ConditionalOnMissingBean
        AuditSink countersignAuditSink(CountersignProperties properties) {
            return new InMemoryAuditSink(properties.getAudit().getInMemoryCapacity());
        }

        @Bean
        @ConditionalOnMissingBean
        ReceiptChain countersignReceiptChain(
                CountersignProperties properties,
                ReceiptSigner signer,
                ArgumentsHmac argumentsHmac,
                Environment environment) {
            ReceiptKeys.checkVerificationKey(signer, properties.getReceipts().getVerificationKey());
            String streamId = properties.getReceipts().getStreamId();
            if (streamId == null || streamId.isBlank()) {
                // One stream per running instance: two instances must never extend the same chain.
                streamId = environment.getProperty("spring.application.name", "countersign") + "-"
                        + HexFormat.of().toHexDigits(ThreadLocalRandom.current().nextLong());
            }
            return ReceiptChain.start(streamId, signer, argumentsHmac, Clock.systemUTC());
        }

        @Bean
        @ConditionalOnMissingBean
        CheckpointSink countersignCheckpointSink() {
            return new LoggingCheckpointSink();
        }

        @Bean
        @ConditionalOnBooleanProperty(name = "countersign.receipts.checkpoints.enabled", matchIfMissing = true)
        CheckpointPublisher countersignCheckpointPublisher(
                ReceiptChain receipts,
                CheckpointSink sink,
                CountersignProperties properties,
                ObjectProvider<CheckpointPublisher.Listener> listeners) {
            Duration interval = properties.getReceipts().getCheckpoints().getInterval();
            if (interval == null || interval.isNegative() || interval.isZero()) {
                throw new ReceiptException(
                        "countersign.receipts.checkpoints.interval must be a positive duration, was " + interval);
            }
            return new CheckpointPublisher(
                    receipts, sink, interval, listeners.orderedStream().toList());
        }

        @Bean
        @ConditionalOnMissingBean
        ToolCallGuard countersignToolCallGuard(
                PolicyEngine engine,
                ReceiptChain receipts,
                AuditSink auditSink,
                ObjectProvider<ApprovalGateway> approvals,
                ObjectProvider<DecisionListener> listeners,
                ObjectProvider<PrincipalResolver> principals,
                ObjectProvider<RedactionRule> redactionRules,
                ListableBeanFactory beans,
                CountersignProperties properties) {
            ToolCallGuard.Builder guard = ToolCallGuard.builder(engine, receipts, auditSink)
                    .redactions(RedactionFactory.fromProperties(properties, beans.getBeansOfType(Redactor.class)))
                    .approvals(approvals.getIfUnique())
                    .principalResolver(principals.getIfUnique())
                    .approvalTimeout(properties.getApproval().getTimeout())
                    .strictAudit(properties.getAudit().isStrict());
            redactionRules.orderedStream().forEach(guard::redaction);
            listeners.orderedStream().forEach(guard::listener);
            return guard.build();
        }

        @Bean
        SmartInitializingSingleton countersignStartupReport(
                PolicyEngine engine,
                ToolAnnotations annotations,
                ToolCallGuard guard,
                ReceiptChain receipts,
                AuditSink auditSink,
                CheckpointSink checkpointSink,
                ObjectProvider<ApprovalGateway> approvals,
                ObjectProvider<PrincipalResolver> principals,
                CountersignProperties properties) {
            return () -> {
                int bindings = annotations.verifyAppliedBy(engine);
                ApprovalGateway gateway = approvals.getIfUnique();
                PrincipalResolver principalResolver = principals.getIfUnique();
                CountersignProperties.Checkpoints checkpoints =
                        properties.getReceipts().getCheckpoints();
                int total =
                        engine.policies().size() + engine.mandatoryPolicies().size();
                int redactions = guard.redactionRules().size();
                LOG.info(
                        "Countersign is active in {} mode: {} {} ({} from @RequiresApproval, {} bound by @ToolPolicy),"
                                + " default decision {},"
                                + " receipts stream '{}', audit sink {}{}, checkpoints {}, approvals {}, principal from {},"
                                + " {} redaction {}",
                        engine.mode(),
                        total,
                        total == 1 ? "policy" : "policies",
                        engine.mandatoryPolicies().size(),
                        bindings,
                        engine.defaultDecision().type(),
                        receipts.streamId(),
                        auditSink.getClass().getSimpleName(),
                        properties.getAudit().isStrict() ? " (strict)" : "",
                        checkpoints.isEnabled()
                                ? "every " + checkpoints.getInterval() + " to "
                                        + checkpointSink.getClass().getSimpleName()
                                : "off",
                        gateway == null
                                ? "none"
                                : gateway.getClass().getSimpleName() + " (timeout "
                                        + properties.getApproval().getTimeout() + ")",
                        principalResolver == null
                                ? "tool context only"
                                : "tool context, then "
                                        + principalResolver.getClass().getSimpleName(),
                        redactions,
                        redactions == 1 ? "rule" : "rules");
                List<Policy> monitored = engine.policies().stream()
                        .filter(policy -> policy.modeOr(engine.mode()) == EnforcementMode.MONITOR)
                        .toList();
                reportMonitoring(engine, monitored);
                boolean defaultEnforced = engine.mode() == EnforcementMode.ENFORCE;
                boolean approvalNeeded =
                        (defaultEnforced && engine.defaultDecision().type() == Decision.Type.REQUIRE_APPROVAL)
                                || Stream.concat(engine.policies().stream(), engine.mandatoryPolicies().stream())
                                        .filter(policy -> !monitored.contains(policy))
                                        .anyMatch(policy -> policy.decision().type() == Decision.Type.REQUIRE_APPROVAL);
                if (approvalNeeded && gateway == null) {
                    LOG.warn("Some calls require approval, but no ApprovalGateway bean is defined: they will all be"
                            + " denied. Define one, for example an InMemoryApprovalGateway behind an approval screen.");
                }
                if (defaultEnforced && engine.defaultDecision().type() != Decision.Type.DENY) {
                    LOG.warn(
                            "Countersign default decision is {}: tool calls that no policy matches are not denied",
                            engine.defaultDecision().type());
                }
                if (!checkpoints.isEnabled()) {
                    LOG.warn(
                            "Countersign checkpoints are off (countersign.receipts.checkpoints.enabled=false): deleting"
                                    + " the last receipts of a stream, or a whole stream, cannot be detected");
                }
                if (auditSink instanceof InMemoryAuditSink) {
                    LOG.warn("Countersign keeps receipts in memory only; they are lost on restart."
                            + " Define an AuditSink bean to store them.");
                }
            };
        }
    }

    /**
     * Warns at every startup when anything is only monitored (ADR 0016), so nobody mistakes observing for being
     * protected.
     */
    private static void reportMonitoring(PolicyEngine engine, List<Policy> monitored) {
        if (engine.mode() == EnforcementMode.MONITOR) {
            List<String> enforced = engine.policies().stream()
                    .filter(policy -> !monitored.contains(policy))
                    .map(Policy::id)
                    .toList();
            LOG.warn(
                    "Countersign is in MONITOR mode (countersign.mode=monitor): tool calls are evaluated and recorded"
                            + " but NOT blocked. Monitored: {}, and the default decision {}. Still enforced: {}{} from"
                            + " @RequiresApproval. Watch countersign.monitored, then switch policies to enforce.",
                    ids(monitored),
                    engine.defaultDecision().type(),
                    enforced.isEmpty() ? "" : enforced + " and ",
                    engine.mandatoryPolicies().size());
        } else if (!monitored.isEmpty()) {
            LOG.warn(
                    "Countersign policies {} are only monitored (mode: monitor): they are recorded but do not block"
                            + " tool calls",
                    ids(monitored));
        }
    }

    private static List<String> ids(List<Policy> policies) {
        return policies.stream().map(Policy::id).toList();
    }

    /** The signed-in Spring Security user as the principal of each call. */
    @Configuration(proxyBeanMethods = false)
    @ConditionalOnBooleanProperty(name = "countersign.enabled", matchIfMissing = true)
    @ConditionalOnClass(name = "org.springframework.security.core.context.SecurityContextHolder")
    static class SpringSecurityPrincipal {

        @Bean
        @ConditionalOnMissingBean
        PrincipalResolver countersignPrincipalResolver(ObjectProvider<SecurityContextHolderStrategy> strategy) {
            SecurityContextHolderStrategy custom = strategy.getIfUnique();
            return custom == null ? new SpringSecurityPrincipalResolver() : new SpringSecurityPrincipalResolver(custom);
        }
    }

    /** Says loudly that nothing is guarded. */
    @Configuration(proxyBeanMethods = false)
    @ConditionalOnBooleanProperty(name = "countersign.enabled", havingValue = false)
    static class Disabled {

        @Bean
        SmartInitializingSingleton countersignDisabledWarning() {
            return () -> LOG.warn("Countersign is disabled (countersign.enabled=false): tool calls are NOT guarded");
        }
    }
}
