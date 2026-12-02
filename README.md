# smithy-kotlin clock skew correction flip-flop: minimal reproduction

`ClockSkewInterceptor` in smithy-kotlin (`aws.smithy.kotlin:aws-protocol-core`) measures skew relative to a
timestamp that already includes the stored offset, then **replaces** the stored offset with that relative value.
The first correction from zero works. Any second correction stores the negative of the current offset. After that,
the client's signing offset alternates between `+S` and `-S` on every attempt, and **every request on that client
fails until the client is recreated**.

Two ordinary ways to need a second correction:

1. **The host clock gets fixed** (NTP step, VM resume) after the SDK has already compensated for it.
2. **One request reaches the service more than 5 minutes after it was signed** (stuck in a proxy or in the network).
   The interceptor compares the request's signing time with the response `Date`, so time in flight counts as skew.
   The host clock was never wrong.

Reproduced with aws-sdk-kotlin **1.9.51** / smithy-kotlin **1.7.17**. The source of `ClockSkewInterceptor` in
smithy-kotlin **1.7.18**, the latest release as of 2026-12-02, has the same logic.

## Run

Needs JDK 17+. No AWS account or network access to AWS is needed. The client uses fake static credentials and talks
to a mock SigV4 server on `127.0.0.1`.

```sh
./gradlew run                       # ~seconds; exits 1 if the bug reproduces
./gradlew run --args=--real-hold    # scenario 2 holds the request for a real 305 s instead of simulating it
./gradlew run -Pverbose             # also print the SDK's "applying correction" warnings
./gradlew run -PawsSdkKotlinVersion=<version>   # try another SDK release
```

The mock server is in `src/main/kotlin/Repro.kt`. It rejects a request with `400 InvalidSignatureException`
when `|x-amz-date - server time| > 5 min`, and always returns its own `Date` header, as the real service does. Its
clock can be shifted relative to the host clock to simulate a wrong host clock. The client is a stock
`DynamoDbClient`. Any SigV4 client that has this interceptor should behave the same way, since it reads only the
request's `x-amz-date`, the response's `Date`, and the error code.

## Output (trimmed)

```
=== Scenario 1: host clock 400 s slow, then fixed by NTP ===

1a. Host clock 400 s behind the server. Expected and actual: one rejected attempt, then the SDK corrects.
  call  1 attempt 1: x-amz-date 20261202T170121Z  server Date 20261202T170801Z  signed  -400 s vs server  REJECTED
  call  1 attempt 2: x-amz-date 20261202T170801Z  server Date 20261202T170801Z  signed    +0 s vs server  OK
  call  2 attempt 1: ...                                                         signed    +0 s vs server  OK

1b. Host clock fixed (now matches the server). Expected: one rejected attempt, then the offset returns to ~0.
  call  4 attempt 1: x-amz-date 20261202T170801Z  server Date 20261202T170121Z  signed  +400 s vs server  REJECTED
  call  4 attempt 2: x-amz-date 20261202T165441Z  server Date 20261202T170121Z  signed  -400 s vs server  REJECTED
  call  4 attempt 3: x-amz-date 20261202T170801Z  server Date 20261202T170121Z  signed  +400 s vs server  REJECTED
  call  4 -> FAILED: DynamoDbException: Signature not yet current: ...
  call  5 attempt 1: ...                                                         signed  -400 s vs server  REJECTED
  ...   (every later attempt alternates +400 / -400)
  new client, same server state -> success
  => BUG: the client never recovers. The signing offset flips sign on every attempt.

=== Scenario 2: host clock correct, one request arrives 335 s after it was signed ===

2b. The next attempt is delayed 335 s. Expected: that attempt fails, the retry succeeds.
  call  8 attempt 1: x-amz-date 20261202T170122Z  server Date 20261202T170657Z  signed  -335 s vs server  REJECTED
  call  8 attempt 2: x-amz-date 20261202T170657Z  server Date 20261202T170122Z  signed  +335 s vs server  REJECTED
  call  8 attempt 3: x-amz-date 20261202T165547Z  server Date 20261202T170122Z  signed  -335 s vs server  REJECTED

2c. Normal calls after the delay. Expected: all succeed.
  call  9 attempt 1: ...                                                         signed  +335 s vs server  REJECTED
  ...   (every later attempt alternates +335 / -335)
  => BUG: the client never recovers. The signing offset flips sign on every attempt.

Result: BUG REPRODUCED
```

## Root cause

`ClockSkewInterceptor.modifyBeforeAttemptCompletion`:

```kotlin
val clientTime = context.protocolRequest.headers["Date"]?.let { Instant.fromRfc5322(it) }
    ?: context.protocolRequest.headers["x-amz-date"]?.let { Instant.fromIso8601(it) }   // = now + currentSkew
    ?: context.executionContext[HttpOperationContext.ClockSkewApproximateSigningTime]
...
if (clientTime.isSkewed(serverTime, it)) {
    val skew = clientTime.until(serverTime)   // = trueSkew - currentSkew   (relative)
    _currentSkew.getAndSet(skew)              // stored as if it were absolute
```

The signer signs at `now + currentSkew`, so `x-amz-date` already includes the stored offset. The measurement is
therefore `trueSkew - currentSkew`, but it is stored as the new absolute offset:

| stored offset | true skew | request signed at | measured / stored next |
|---|---|---|---|
| 0 | -400 s (scenario 1a) | now | -400 s → correct, requests succeed |
| -400 s | 0 (clock fixed) | now - 400 s | +400 s → wrong sign |
| +400 s | 0 | now + 400 s | -400 s → wrong sign, and so on |

The first correction only works because the offset starts at 0, which is the only case the existing tests cover.
A correctly applied offset is never re-measured, because its requests succeed. A wrong one fails, gets re-measured
including itself, and is replaced by its own negative. Successful responses never reset the offset.

Each rejected attempt is marked retryable, so a broken client also draws down the default retry token bucket on every
call. That bucket refills only on success, so ordinary throttling and 5xx retries on the same client stop working too.

## Suggested fix

Measure against the local time when the response arrives, as the Java SDK v2 does (`ClockSkewAdjuster`):

```kotlin
val skew = clock.now().until(serverTime)   // absolute skew: safe to store, and time in flight doesn't count
```

Or, keeping the current measurement, accumulate instead of replacing:

```kotlin
val skew = (_currentSkew.value ?: Duration.ZERO) + clientTime.until(serverTime)
```

The second form stops the flip-flop, but a slow request is still recorded as skew. It costs one extra failed request
before the offset returns to zero.

A regression test should make a second correction: skew the server clock, call, un-skew it, and call again.
