package io.github.bhushanchinmay.botdesk.llm;

import io.github.bhushanchinmay.botdesk.config.Config;
import io.github.bhushanchinmay.botdesk.domain.Records.ModelCall;
import io.github.bhushanchinmay.botdesk.json.Json;
import io.github.bhushanchinmay.botdesk.json.Obj;
import io.github.bhushanchinmay.botdesk.store.Store;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpConnectTimeoutException;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.UnaryOperator;
import java.util.logging.Logger;

/**
 * Talks to any provider that speaks the OpenAI /chat/completions format.
 * One class covers OpenRouter, Experiential Labs, Command Code and most others,
 * including tool calling (the model asks us to run a function and gets the result).
 *
 * Section map:
 *  1. Budget guard: refuse the call before spending money.
 *  2. Build the request body from role + provider config.
 *  3. Send: circuit breaker, then rate limit, then the request. Retry when the model is busy or failing.
 *  4. Parse text, tokens and cost; record the call in the store.
 * If the model stays unavailable, all four run once more with the role's fallback (docs/adr/0006-model-outages.md).
 */
public final class OpenAiCompatibleClient implements LlmClient {

    private static final Logger LOG = Logger.getLogger(OpenAiCompatibleClient.class.getName());
    private static final int MAX_ATTEMPTS = 3;
    /** A longer wait would hold up every other task, because one thread runs them all. */
    private static final Duration MAX_RETRY_AFTER = Duration.ofSeconds(30);

    private final Config config;
    private final Store store;
    private final HttpClient http;
    private final UnaryOperator<String> env;
    private final Duration retryBackoff;
    private final Duration requestTimeout;
    /** Per model: one provider can host many models, and one failing says nothing about the others. */
    private final Map<List<String>, CircuitBreaker> breakers = new ConcurrentHashMap<>();
    /** Per provider: providers count requests per API key, across all models. */
    private final Map<String, RateLimiter> limiters = new ConcurrentHashMap<>();

    /** @param http shared client: HttpClient is immutable and thread-safe, and reusing it reuses connections. */
    public OpenAiCompatibleClient(Config config, Store store, HttpClient http) {
        this(config, store, http, System::getenv, Duration.ofSeconds(2), Duration.ofSeconds(180));
    }

    /** Test constructor: inject env lookup, a zero backoff and a short timeout. */
    public OpenAiCompatibleClient(Config config, Store store, HttpClient http,
                                  UnaryOperator<String> env, Duration retryBackoff, Duration requestTimeout) {
        this.config = config;
        this.store = store;
        this.http = http;
        this.env = env;
        this.retryBackoff = retryBackoff;
        this.requestTimeout = requestTimeout;
    }

    @Override
    public Result complete(Request request) {
        Config.Role role = config.role(request.role());
        try {
            return call(role, request);
        } catch (UnavailableException e) {
            Config.Role fallback = role.fallback();
            if (fallback == null) throw new LlmException(e.getMessage(), e);
            String note = e.getMessage() + ". Using " + fallback.provider() + " / " + fallback.model() + " instead";
            LOG.warning(note);
            if (request.taskId() > 0) store.addEvent(request.taskId(), role.name(), "fallback", note);
            try {
                return call(fallback, request);
            } catch (UnavailableException | LlmException second) {
                throw new LlmException(e.getMessage() + ". The fallback failed too: " + second.getMessage(), second);
            }
        }
    }

    private Result call(Config.Role role, Request request) {
        Config.Provider provider = config.provider(role.provider());

        // 1. Budget guard
        checkBudget(request.taskId());

        // 2. Request body
        String apiKey = env.apply(provider.apiKeyEnv());
        if (apiKey == null || apiKey.isBlank()) {
            throw new LlmException("Environment variable " + provider.apiKeyEnv() + " is not set for provider " + provider.name());
        }
        String body = Json.write(buildBody(role, provider, request));

        // 3. Send with retries
        String responseBody = send(provider, role.model(), apiKey, body);

        // 4. Parse and record
        Result result = parse(responseBody, role, provider);
        store.recordCall(new ModelCall(request.taskId(), role.name(), provider.name(), result.model(),
                result.inputTokens(), result.outputTokens(), result.costUsd(), Instant.now()));
        return result;
    }

    /**
     * Soft limit: two calls that start at the same moment can both pass and overshoot by one call.
     * Acceptable for one user; a hard limit would reserve the estimated cost before each call.
     */
    private void checkBudget(long taskId) {
        Instant monthStart = ZonedDateTime.now(ZoneOffset.UTC).withDayOfMonth(1).toLocalDate()
                .atStartOfDay(ZoneOffset.UTC).toInstant();
        double month = store.spendSince(monthStart);
        if (month >= config.monthlyBudgetUsd()) {
            throw new BudgetExceededException(String.format("Monthly budget reached: $%.2f of $%.2f",
                    month, config.monthlyBudgetUsd()));
        }
        if (taskId > 0) {
            double task = store.taskCost(taskId);
            if (task >= config.taskBudgetUsd()) {
                throw new BudgetExceededException(String.format("Task budget reached: $%.2f of $%.2f",
                        task, config.taskBudgetUsd()));
            }
        }
    }

    private Map<String, Object> buildBody(Config.Role role, Config.Provider provider, Request request) {
        Map<String, Object> body = new LinkedHashMap<>(provider.extraBody());
        body.put("model", role.model());
        body.put("messages", request.messages());
        if (!request.tools().isEmpty()) body.put("tools", request.tools());
        return body;
    }

    private String send(Config.Provider provider, String model, String apiKey, String body) {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(provider.baseUrl() + "/chat/completions"))
                .timeout(requestTimeout)
                .header("Content-Type", "application/json")
                .header("Authorization", "Bearer " + apiKey)
                .POST(HttpRequest.BodyPublishers.ofString(body));
        provider.headers().forEach(builder::header);
        HttpRequest httpRequest = builder.build();

        String target = provider.name() + " / " + model;
        CircuitBreaker breaker = breakers.computeIfAbsent(List.of(provider.name(), model), k -> new CircuitBreaker());
        UnavailableException last = null;
        try {
            for (int attempt = 1; attempt <= MAX_ATTEMPTS; attempt++) {
                if (!breaker.allows(System.nanoTime())) {
                    throw last != null ? last : new UnavailableException(target + " keeps failing, so calls to it are paused for up to "
                            + CircuitBreaker.PAUSE.toSeconds() + " seconds", null);
                }
                waitForRateLimit(provider);
                Duration retryAfter = Duration.ZERO;
                try {
                    HttpResponse<String> response = http.send(httpRequest, HttpResponse.BodyHandlers.ofString());
                    int status = response.statusCode();
                    String error = target + " returned HTTP " + status + ": " + truncate(response.body());
                    if (status >= 500) {
                        breaker.failed(System.nanoTime());
                    } else if (status != 429) { // 429 means busy: not proof of an outage, and not proof of health
                        breaker.succeeded();
                        if (status == 200) return response.body();
                        throw new LlmException(error);
                    }
                    last = new UnavailableException(error, null);
                    retryAfter = response.headers().firstValue("Retry-After").map(Backoff::retryAfter).orElse(Duration.ZERO);
                } catch (IOException e) {
                    breaker.failed(System.nanoTime());
                    last = new UnavailableException(target + " request failed: " + e.getMessage(), e);
                    // The model may have done the work and charged for it, so do not pay for the same wait again.
                    if (e instanceof HttpTimeoutException && !(e instanceof HttpConnectTimeoutException)) throw last;
                }
                if (attempt == MAX_ATTEMPTS || retryAfter.compareTo(MAX_RETRY_AFTER) > 0) throw last;
                Thread.sleep(Backoff.delay(attempt, retryBackoff, retryAfter, ThreadLocalRandom.current().nextDouble()));
            }
            throw last;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new LlmException("Interrupted", e);
        }
    }

    private void waitForRateLimit(Config.Provider provider) throws InterruptedException {
        if (provider.requestsPerMinute() == 0) return;
        RateLimiter limiter = limiters.computeIfAbsent(provider.name(), k -> new RateLimiter(provider.requestsPerMinute()));
        Thread.sleep(Duration.ofNanos(limiter.reserve(System.nanoTime())));
    }

    @SuppressWarnings("unchecked")
    private Result parse(String responseBody, Config.Role role, Config.Provider provider) {
        Map<String, Object> json = Json.parseObject(responseBody);
        List<Object> choices = Obj.list(json, "choices");
        if (choices.isEmpty()) throw new LlmException("No choices in response: " + truncate(responseBody));
        Map<String, Object> message = Obj.map((Map<String, Object>) choices.get(0), "message");
        String text = Obj.str(message, "content", "");

        List<ToolCall> toolCalls = new ArrayList<>();
        for (Object o : Obj.list(message, "tool_calls")) {
            Map<String, Object> call = (Map<String, Object>) o;
            Map<String, Object> fn = Obj.map(call, "function");
            toolCalls.add(new ToolCall(Obj.str(call, "id", "call_" + toolCalls.size()),
                    Obj.str(fn, "name", ""), Obj.str(fn, "arguments", "{}")));
        }
        // Echo the reply back in wire format on the next turn. Some providers reject null content.
        Map<String, Object> assistant = new LinkedHashMap<>();
        assistant.put("role", "assistant");
        assistant.put("content", text);
        if (!toolCalls.isEmpty()) assistant.put("tool_calls", Obj.list(message, "tool_calls"));

        Map<String, Object> usage = Obj.map(json, "usage");
        long in = Obj.num(usage, "prompt_tokens", 0);
        long out = Obj.num(usage, "completion_tokens", 0);
        // Prefer the provider's own cost figure (OpenRouter reports usage.cost); else estimate from config prices.
        double cost = usage.containsKey("cost")
                ? Obj.dbl(usage, "cost", 0)
                : (in * role.inputUsdPerM() + out * role.outputUsdPerM()) / 1_000_000.0;
        return new Result(text, toolCalls, assistant, provider.name(), Obj.str(json, "model", role.model()), in, out, cost);
    }

    private static String truncate(String s) {
        return s.length() > 300 ? s.substring(0, 300) + "..." : s;
    }

    /** The model is busy, failing or paused. Another model may still answer, unlike a wrong key or a bad request. */
    private static final class UnavailableException extends RuntimeException {
        UnavailableException(String message, Throwable cause) { super(message, cause); }
    }
}
