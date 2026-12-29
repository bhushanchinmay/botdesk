# 6. Retries, circuit breaker, rate limit and fallback for model calls

Status: accepted

**Context.** Model providers get busy, slow down and fail. The client tried 3 times with fixed waits, then the task
failed. It kept calling a dead model and had nowhere else to go. In a simulated outage, 10 calls sent 30 requests
to the dead model and none were answered.

**Decision.** Each call goes through the same steps: budget, circuit breaker, rate limit, request.

- **Breaker per provider and model.** One provider can host many models, and one failing says nothing about the rest.
- **Rate limit per provider.** Providers count requests per API key. Every retry counts too.
- **429 does not count as a breaker failure.** It means "slow down", not "broken".
- **Fallback only when the model is unavailable.** A wrong key, no credit or a bad request still fails at once.
  Hiding those would leave you on the second-choice model without knowing why.
- **A timed-out request is not repeated on the same model.** The model may have done the work and charged for it. One
  thread runs all tasks, and three 180 second waits would hold it for nine minutes.
- **Plain Java, not Resilience4j.** The project has no libraries, and each part is under 40 lines.

**Consequences.** The same simulated outage now sends 5 requests to the dead model, and the fallback answers all 10
calls. In a longer outage, the dead model also gets one test call about every 30 seconds. Without a fallback, calls
still fail, but quickly and without calling the dead model.

- A timeout now fails after one try instead of three when the role has no fallback.
- A fallback writes with a different model, so quality may change mid-task. The timeline shows each switch, and the
  gates, reviewer and your approval still apply.
- Waiting for the rate limit has no cap, so a very low `requestsPerMinute` slows every task down.
- The state lives in memory. Several botdesk processes sharing one key would need a shared store for the rate limit.
- A reply with status 200 but no usable answer still fails the call. It may have cost money, so it is not retried.
