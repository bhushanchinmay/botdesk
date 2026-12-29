package io.github.bhushanchinmay.botdesk;

import io.github.bhushanchinmay.botdesk.config.Config;
import io.github.bhushanchinmay.botdesk.llm.Backoff;
import io.github.bhushanchinmay.botdesk.llm.CircuitBreaker;
import io.github.bhushanchinmay.botdesk.llm.LlmClient;
import io.github.bhushanchinmay.botdesk.llm.OpenAiCompatibleClient;
import io.github.bhushanchinmay.botdesk.llm.RateLimiter;
import io.github.bhushanchinmay.botdesk.store.JsonFileStore;
import io.github.bhushanchinmay.botdesk.store.Store;

import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.http.HttpClient;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static io.github.bhushanchinmay.botdesk.TestRunner.check;
import static io.github.bhushanchinmay.botdesk.TestRunner.eq;

/** What happens when a model provider is slow, busy or down. */
public final class ModelOutageTest {

    private static final long SECOND = 1_000_000_000L;
    private static final String CHAT = "/chat/completions";
    private static final String OK = """
            {"choices":[{"message":{"role":"assistant","content":"hello"}}],
             "usage":{"prompt_tokens":1000000,"completion_tokens":0}}""";
    private static final String FALLBACK = """
            , "fallback": { "provider": "backup", "model": "backup-model", "inputUsdPerM": 0.1 }""";

    private final Store store;
    private final OpenAiCompatibleClient client;

    private ModelOutageTest(String mainUrl, String backupUrl, int requestsPerMinute, String fallback, Duration timeout) throws Exception {
        Path dir = Fixtures.tempDir();
        Path file = dir.resolve("botdesk.json");
        Files.writeString(file, """
                { "providers": {
                    "main":   { "baseUrl": "%s", "apiKeyEnv": "K", "requestsPerMinute": %d },
                    "backup": { "baseUrl": "%s", "apiKeyEnv": "K" } },
                  "roles": { "lead": { "provider": "main", "model": "main-model", "inputUsdPerM": 0.5 %s },
                             "reviewer": { "provider": "main", "model": "other-model" } } }
                """.formatted(mainUrl, requestsPerMinute, backupUrl, fallback));
        store = new JsonFileStore(dir.resolve("data"));
        client = new OpenAiCompatibleClient(Config.load(file), store, HttpClient.newHttpClient(), name -> "sk-test",
                Duration.ZERO, timeout);
    }

    private static ModelOutageTest setup(Fixtures.StubServer main, Fixtures.StubServer backup, String fallback) throws Exception {
        return new ModelOutageTest(main.url(), backup.url(), 0, fallback, Duration.ofSeconds(10));
    }

    private LlmClient.Result ask(String role) {
        return client.complete(new LlmClient.Request(7, role, List.of(LlmClient.user("hi"))));
    }

    private String failure(String role) {
        try {
            ask(role);
        } catch (LlmClient.LlmException e) {
            return e.getMessage();
        }
        throw new AssertionError("expected the call to fail");
    }

    public static void testOutageIsAnsweredByTheFallbackAndStopsHittingTheDeadModel() throws Exception {
        try (var main = new Fixtures.StubServer().on(CHAT, 503, "down"); var backup = new Fixtures.StubServer().on(CHAT, 200, OK)) {
            ModelOutageTest t = setup(main, backup, FALLBACK);
            for (int i = 0; i < 10; i++) eq("hello", t.ask("lead").text(), "answered during the outage");
            eq(CircuitBreaker.FAILURES_TO_OPEN, main.bodies.size(), "requests to the dead model");
            eq(10, backup.bodies.size(), "requests to the fallback");
            check(backup.bodies.get(0).contains("\"model\":\"backup-model\""), "fallback model sent");

            var call = t.store.calls(7).get(0);
            eq("backup", call.provider(), "the provider that answered is recorded");
            eq(0.1, call.costUsd(), "cost uses the fallback's price, so the budget stays right");
            check(t.store.events(7).stream().anyMatch(e -> e.kind().equals("fallback") && e.detail().contains("backup-model")),
                    "the switch shows on the task timeline");
        }
    }

    public static void testOneBrokenModelDoesNotBlockOthersOnTheSameProvider() throws Exception {
        try (var main = new Fixtures.StubServer(); var backup = new Fixtures.StubServer()) {
            for (int i = 0; i < CircuitBreaker.FAILURES_TO_OPEN; i++) main.on(CHAT, 503, "down");
            main.on(CHAT, 200, OK);
            ModelOutageTest t = setup(main, backup, "");
            t.failure("lead");
            t.failure("lead"); // the fifth failure in a row opens the breaker
            String message = t.failure("lead");
            check(message.contains("main-model") && message.contains("paused"), message);
            eq(CircuitBreaker.FAILURES_TO_OPEN, main.bodies.size(), "no request sent while open");
            eq("hello", t.ask("reviewer").text(), "another model on the same provider still works");
        }
    }

    public static void testMistakesAreNotHiddenByTheFallback() throws Exception {
        for (int status : new int[]{400, 401, 402, 404}) {
            try (var main = new Fixtures.StubServer().on(CHAT, status, "your mistake"); var backup = new Fixtures.StubServer().on(CHAT, 200, OK)) {
                ModelOutageTest t = setup(main, backup, FALLBACK);
                check(t.failure("lead").contains("HTTP " + status), "the real error is shown");
                eq(1, main.bodies.size(), "no retry");
                eq(0, backup.bodies.size(), "no fallback");
            }
        }
    }

    public static void testBothFailingReportsBoth() throws Exception {
        try (var main = new Fixtures.StubServer().on(CHAT, 503, "main down"); var backup = new Fixtures.StubServer().on(CHAT, 401, "bad key")) {
            String message = setup(main, backup, FALLBACK).failure("lead");
            check(message.contains("main down") && message.contains("bad key"), message);
        }
    }

    public static void testRetryAfterIsObeyedWhenShortAndSkippedWhenLong() throws Exception {
        try (var main = new Fixtures.StubServer().on(CHAT, 429, "slow down", "1").on(CHAT, 200, OK); var backup = new Fixtures.StubServer()) {
            long start = System.nanoTime();
            eq("hello", setup(main, backup, "").ask("lead").text(), "second try works");
            check(System.nanoTime() - start >= SECOND, "waited the second the provider asked for");
        }
        try (var main = new Fixtures.StubServer().on(CHAT, 429, "slow down", "3600"); var backup = new Fixtures.StubServer().on(CHAT, 200, OK)) {
            eq("hello", setup(main, backup, FALLBACK).ask("lead").text(), "goes to the fallback at once");
            eq(1, main.bodies.size(), "no retry before the provider allows it");
        }
    }

    public static void testATimeoutIsNotRepeatedOnTheSameModel() throws Exception {
        // Accepts connections but never answers.
        try (var silent = new ServerSocket(0, 50, InetAddress.getLoopbackAddress()); var backup = new Fixtures.StubServer().on(CHAT, 200, OK)) {
            Duration timeout = Duration.ofSeconds(1);
            ModelOutageTest t = new ModelOutageTest("http://127.0.0.1:" + silent.getLocalPort(), backup.url(), 0, FALLBACK, timeout);
            long start = System.nanoTime();
            eq("hello", t.ask("lead").text(), "fallback answers");
            check(System.nanoTime() - start < timeout.multipliedBy(2).toNanos(), "one timeout, not three");
        }
    }

    public static void testRateLimitHoldsTheNextRequestAndShutdownInterruptsIt() throws Exception {
        try (var main = new Fixtures.StubServer().on(CHAT, 200, OK); var backup = new Fixtures.StubServer().on(CHAT, 200, OK)) {
            ModelOutageTest t = new ModelOutageTest(main.url(), backup.url(), 1, FALLBACK, Duration.ofSeconds(10));
            t.ask("lead");
            AtomicReference<String> error = new AtomicReference<>();
            Thread second = Thread.ofPlatform().start(() -> error.set(t.failure("lead")));
            check(!second.join(Duration.ofMillis(300)), "the second request waits");
            eq(1, main.bodies.size(), "only one request sent in this minute");
            second.interrupt();
            check(second.join(Duration.ofSeconds(5)), "stops at once on shutdown");
            eq("Interrupted", error.get(), "fails cleanly");
            eq(0, backup.bodies.size(), "shutdown does not start a fallback call");
        }
    }

    // ---------- the parts, with time passed in so nothing sleeps ----------

    public static void testBreakerLetsOneTestCallThroughAfterThePause() {
        CircuitBreaker b = new CircuitBreaker();
        for (int i = 1; i < CircuitBreaker.FAILURES_TO_OPEN; i++) b.failed(0);
        b.succeeded();
        for (int i = 1; i < CircuitBreaker.FAILURES_TO_OPEN; i++) b.failed(0);
        check(b.allows(0), "a success resets the count, so it is still closed");
        b.failed(0);
        check(!b.allows(29 * SECOND), "open");
        check(b.allows(30 * SECOND), "one test call");
        check(!b.allows(30 * SECOND), "only one");
        b.failed(31 * SECOND);
        check(!b.allows(60 * SECOND), "a failed test call starts a new pause");
        check(b.allows(61 * SECOND), "next test call");
        b.succeeded();
        check(b.allows(61 * SECOND) && b.allows(61 * SECOND), "closed again");
    }

    public static void testRateLimiterNeverExceedsTheLimitInAnyMinute() {
        RateLimiter limiter = new RateLimiter(3);
        long[] sentAt = new long[12];
        for (int i = 0; i < sentAt.length; i++) {
            long now = i * 7 * SECOND;
            sentAt[i] = now + limiter.reserve(now);
        }
        eq(0L, sentAt[0], "the first request does not wait");
        for (int i = 3; i < sentAt.length; i++) {
            check(sentAt[i] - sentAt[i - 3] >= 60 * SECOND, "at most 3 in any 60 seconds, request " + i);
        }
    }

    public static void testBackoffGrowsWithJitterAndHonoursRetryAfter() {
        Duration base = Duration.ofSeconds(2);
        eq(Duration.ofSeconds(1), Backoff.delay(1, base, Duration.ZERO, 0.0), "first wait, lowest");
        eq(Duration.ofSeconds(2), Backoff.delay(1, base, Duration.ZERO, 1.0), "first wait, highest");
        eq(Duration.ofSeconds(2), Backoff.delay(2, base, Duration.ZERO, 0.0), "second wait, lowest");
        eq(Duration.ofSeconds(4), Backoff.delay(2, base, Duration.ZERO, 1.0), "second wait, highest");
        eq(Duration.ofSeconds(9), Backoff.delay(1, base, Duration.ofSeconds(9), 1.0), "never earlier than Retry-After");
        eq(Duration.ofSeconds(7), Backoff.retryAfter("7"), "seconds");
        eq(Duration.ZERO, Backoff.retryAfter("soon"), "unreadable header is ignored");
        eq(Duration.ZERO, Backoff.retryAfter("-5"), "negative header is ignored");
    }
}
