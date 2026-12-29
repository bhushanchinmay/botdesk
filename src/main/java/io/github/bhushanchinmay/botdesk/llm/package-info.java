/**
 * One client for any OpenAI-compatible provider. Callers name a role, never a vendor. Budget is
 * checked before every call. Retries, a circuit breaker, a rate limit and a fallback model handle outages.
 */
package io.github.bhushanchinmay.botdesk.llm;
