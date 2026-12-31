package io.github.dvchinx.countersign.test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

import io.github.dvchinx.countersign.core.spi.PrincipalResolver;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;

/**
 * The tests every {@link PrincipalResolver} must pass. Passing them is the bar for merging a new resolver.
 *
 * <p>Extend this class in your resolver's test suite and implement {@link #resolver()} and {@link #runAs}. The
 * name a resolver returns goes on every receipt and is what {@code #principal} policies match, so the contract
 * checks that it is the user of the calling thread, that "no user" is reported as {@code null} or blank instead of
 * an error, and that concurrent calls each see their own user. A resolver that leaks one thread's user into
 * another thread's call puts the wrong name on a signed receipt.
 */
public abstract class PrincipalResolverContract {

    /** For subclasses. */
    protected PrincipalResolverContract() {}

    /**
     * Returns the resolver under test.
     *
     * @return the resolver; it may be the same instance for every test
     */
    protected abstract PrincipalResolver resolver();

    /**
     * Runs {@code body} on the current thread as {@code principal}, or with no user when it is {@code null}, and
     * cleans up afterwards. This plays the part of the application that sets up the state the resolver reads, for
     * example a security context or a request header.
     *
     * @param principal the user to run as, or {@code null} for no user
     * @param body what to run
     */
    protected abstract void runAs(@Nullable String principal, Runnable body);

    @Test
    void returnsTheCurrentUser() {
        runAs("alice", () -> assertThat(resolver().currentPrincipal()).isEqualTo("alice"));
    }

    @Test
    void returnsNullOrBlankWhenThereIsNoUser() {
        // "unknown" must not be an error: throwing refuses every call
        AtomicReference<String> seen = new AtomicReference<>("not run");
        assertThatCode(() -> runAs(null, () -> seen.set(resolver().currentPrincipal())))
                .doesNotThrowAnyException();
        assertThat(seen.get()).satisfiesAnyOf(
                name -> assertThat(name).isNull(),
                name -> assertThat(name).isBlank());
    }

    @Test
    void returnsTheUserOfTheCallingThread() throws Exception {
        CountDownLatch bothInside = new CountDownLatch(2);
        AtomicReference<String> seenByAlice = new AtomicReference<>();
        AtomicReference<String> seenByBob = new AtomicReference<>();

        Thread alice = new Thread(() -> runAs("alice", () -> {
            bothInside.countDown();
            await(bothInside);
            seenByAlice.set(resolver().currentPrincipal());
        }));
        Thread bob = new Thread(() -> runAs("bob", () -> {
            bothInside.countDown();
            await(bothInside);
            seenByBob.set(resolver().currentPrincipal());
        }));
        alice.start();
        bob.start();
        alice.join(TimeUnit.SECONDS.toMillis(10));
        bob.join(TimeUnit.SECONDS.toMillis(10));

        assertThat(seenByAlice.get()).isEqualTo("alice");
        assertThat(seenByBob.get()).isEqualTo("bob");
    }

    @Test
    void concurrentCallsEachSeeTheirOwnUser() throws Exception {
        int users = 200;
        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<String>> results = new ArrayList<>();
            for (int i = 0; i < users; i++) {
                String user = "user-" + i;
                results.add(pool.submit(() -> {
                    AtomicReference<String> seen = new AtomicReference<>();
                    runAs(user, () -> seen.set(resolver().currentPrincipal()));
                    return user + "=" + seen.get();
                }));
            }
            for (int i = 0; i < users; i++) {
                assertThat(results.get(i).get(10, TimeUnit.SECONDS)).isEqualTo("user-" + i + "=user-" + i);
            }
        }
    }

    private static void await(CountDownLatch latch) {
        try {
            assertThat(latch.await(10, TimeUnit.SECONDS)).isTrue();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError(e);
        }
    }
}
