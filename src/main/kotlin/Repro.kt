/*
 * Minimal reproduction: smithy-kotlin's ClockSkewInterceptor can apply a second clock-skew correction with the
 * wrong sign. After that, the client's signing offset alternates between +S and -S on every attempt, and every
 * request fails until the client is recreated.
 *
 * A DynamoDB client (any SigV4 service behaves the same) talks to a mock server on 127.0.0.1. The mock enforces
 * that |x-amz-date - server time| <= 5 min. When a request fails it, the mock returns 400
 * InvalidSignatureException with its own Date header, which is what the real service does. No AWS calls are made,
 * and the credentials are fake.
 *
 * Scenarios:
 *   1. The host clock is wrong, the SDK corrects for it (this works), and then the host clock is fixed (e.g. by NTP).
 *   2. The host clock is correct, but one request reaches the server more than 5 minutes after it was signed.
 *
 * Run: ./gradlew run              (simulates the delay in scenario 2; takes a few seconds)
 *      ./gradlew run --args=--real-hold   (holds the request for 305 s for real)
 *      ./gradlew run -Pverbose            (also prints the SDK ClockSkewInterceptor warnings)
 */
import aws.sdk.kotlin.runtime.auth.credentials.StaticCredentialsProvider
import aws.sdk.kotlin.services.dynamodb.DynamoDbClient
import aws.sdk.kotlin.services.dynamodb.listTables
import aws.smithy.kotlin.runtime.auth.awscredentials.Credentials
import aws.smithy.kotlin.runtime.net.url.Url
import kotlinx.coroutines.runBlocking
import java.io.BufferedInputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicReference
import kotlin.system.exitProcess
import kotlin.time.Duration.Companion.minutes

private val SIGV4_WINDOW = Duration.ofMinutes(5)
private val AMZ_DATE = DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'").withZone(ZoneOffset.UTC)
private val HTTP_DATE = DateTimeFormatter.RFC_1123_DATE_TIME.withZone(ZoneOffset.UTC)

fun main(args: Array<String>) {
    val realHold = "--real-hold" in args
    val bug = runBlocking {
        MockSigV4Server().use { server ->
            val bug1 = scenarioClockFixed(server)
            val bug2 = scenarioDelayedRequest(server, realHold)
            bug1 || bug2
        }
    }
    println("\nResult: " + if (bug) "BUG REPRODUCED" else "no bug (the client recovered in every scenario)")
    exitProcess(if (bug) 1 else 0)
}

/** Scenario 1: the SDK corrects a real skew, then the host clock is fixed. */
suspend fun scenarioClockFixed(server: MockSigV4Server): Boolean {
    header("Scenario 1: host clock 400 s slow, then fixed by NTP")
    val client = newClient(server.port)

    step("1a. Host clock 400 s behind the server. Expected and actual: one rejected attempt, then the SDK corrects.")
    server.clockOffset = Duration.ofSeconds(400)
    repeat(3) { call(client, server) }

    step("1b. Host clock fixed (now matches the server). Expected: one rejected attempt, then the offset returns to ~0.")
    server.clockOffset = Duration.ZERO
    val ok = (1..3).map { call(client, server) }

    freshClientCheck(server)
    return verdict(ok)
}

/** Scenario 2: the host clock is correct; one request reaches the server > 5 min after signing. */
suspend fun scenarioDelayedRequest(server: MockSigV4Server, realHold: Boolean): Boolean {
    val delay = if (realHold) Duration.ofSeconds(305) else Duration.ofSeconds(335)
    header("Scenario 2: host clock correct, one request arrives ${delay.seconds} s after it was signed")
    if (realHold) {
        println("(the mock holds the request for ${delay.seconds} s before checking it)")
    } else {
        println(
            "(simulated: the mock checks that request as if it arrived ${delay.seconds} s late. The interceptor only " +
                "compares x-amz-date with the response Date, so it can't tell this from a real hold. Use --real-hold to wait.)",
        )
    }
    val client = newClient(server.port)
    server.clockOffset = Duration.ZERO

    step("2a. Normal call.")
    call(client, server)

    step("2b. The next attempt is delayed ${delay.seconds} s. Expected: that attempt fails, the retry succeeds.")
    server.delayNextRequest(delay, realHold)
    val first = call(client, server)

    step("2c. Normal calls after the delay. Expected: all succeed.")
    val ok = listOf(first) + (1..3).map { call(client, server) }

    freshClientCheck(server)
    return verdict(ok)
}

// ------------------------------------------------------------------------------------------------ client side

fun newClient(port: Int) = DynamoDbClient {
    region = "us-east-1"
    endpointUrl = Url.parse("http://127.0.0.1:$port")
    credentialsProvider = StaticCredentialsProvider(Credentials("AKIDEXAMPLE", "fake-secret-key"))
    httpClient { socketReadTimeout = 10.minutes } // only matters for --real-hold
}

private var callNumber = 0

/** Makes one ListTables call (up to 3 attempts with the default retry strategy) and prints each attempt. */
suspend fun call(client: DynamoDbClient, server: MockSigV4Server): Boolean {
    callNumber++
    server.attempts.clear()
    val result = runCatching { client.listTables {} }
    server.attempts.forEachIndexed { i, a ->
        val offset = Duration.between(a.serverTime, a.signedAt).seconds
        println(
            "  call %2d attempt %d: x-amz-date %s  server Date %s  signed %+5d s vs server  %s".format(
                callNumber, i + 1, AMZ_DATE.format(a.signedAt), AMZ_DATE.format(a.serverTime), offset,
                if (a.accepted) "OK" else "REJECTED",
            ),
        )
    }
    println("  call %2d -> %s".format(callNumber, if (result.isSuccess) "success" else "FAILED: ${result.exceptionOrNull()!!::class.simpleName}: ${result.exceptionOrNull()!!.message?.lineSequence()?.first()}"))
    return result.isSuccess
}

/** Shows the server itself accepts requests: a new client (new interceptor, offset 0) succeeds. */
suspend fun freshClientCheck(server: MockSigV4Server) {
    newClient(server.port).use { fresh ->
        val ok = runCatching { fresh.listTables {} }.isSuccess
        println("  new client, same server state -> ${if (ok) "success" else "FAILED"}")
    }
}

fun verdict(okAfterTrigger: List<Boolean>): Boolean {
    val broken = okAfterTrigger.none { it }
    println(
        if (broken) {
            "  => BUG: the client never recovers. The signing offset flips sign on every attempt."
        } else {
            "  => client recovered"
        },
    )
    return broken
}

fun header(s: String) = println("\n=== $s ===")
fun step(s: String) = println("\n$s")

// ------------------------------------------------------------------------------------------------ mock server

/**
 * A minimal SigV4-clock-checking server. It uses raw sockets because com.sun.net.httpserver replaces any Date
 * response header with its own clock, which hides the value the interceptor reads.
 */
class MockSigV4Server : AutoCloseable {
    data class Attempt(val signedAt: Instant, val serverTime: Instant, val accepted: Boolean)

    private val socket = ServerSocket(0, 50, InetAddress.getLoopbackAddress()) // loopback only, ephemeral port
    private val pool = Executors.newCachedThreadPool { r -> Thread(r).apply { isDaemon = true } }
    private val pendingDelay = AtomicReference<Pair<Duration, Boolean>?>(null)

    val port: Int get() = socket.localPort
    val attempts: MutableList<Attempt> = java.util.Collections.synchronizedList(mutableListOf())

    /** Server clock minus host clock. Positive means the host clock is behind. */
    @Volatile var clockOffset: Duration = Duration.ZERO

    /** The next request is checked [delay] late: for real if [real], otherwise by advancing the server clock for it. */
    fun delayNextRequest(delay: Duration, real: Boolean) = pendingDelay.set(delay to real)

    init {
        pool.execute {
            while (!socket.isClosed) {
                val conn = runCatching { socket.accept() }.getOrNull() ?: break
                pool.execute { conn.use(::serve) }
            }
        }
    }

    override fun close() {
        socket.close()
        pool.shutdownNow()
    }

    private fun serve(conn: Socket) {
        val input = BufferedInputStream(conn.getInputStream())
        val output = conn.getOutputStream()
        while (true) { // keep-alive: serve requests until the client closes the connection
            val requestLine = readLine(input) ?: return
            if (requestLine.isEmpty()) continue
            val headers = generateSequence { readLine(input)?.takeIf { it.isNotEmpty() } }
                .associate { it.substringBefore(':').trim().lowercase() to it.substringAfter(':').trim() }
            input.readNBytes(headers["content-length"]?.toInt() ?: 0)

            var extra = Duration.ZERO
            pendingDelay.getAndSet(null)?.let { (delay, real) -> if (real) Thread.sleep(delay.toMillis()) else extra = delay }

            val signedAt = Instant.from(AMZ_DATE.parse(headers.getValue("x-amz-date")))
            val serverTime = Instant.now().truncatedTo(ChronoUnit.SECONDS).plus(clockOffset).plus(extra) // Date has 1 s precision
            val accepted = Duration.between(signedAt, serverTime).abs() <= SIGV4_WINDOW
            attempts += Attempt(signedAt, serverTime, accepted)

            val (status, body) = if (accepted) {
                "200 OK" to """{"TableNames":[]}"""
            } else {
                val reason = if (signedAt < serverTime) "Signature expired" else "Signature not yet current"
                "400 Bad Request" to
                    """{"__type":"com.amazon.coral.service#InvalidSignatureException","message":"$reason: """ +
                    """request date ${AMZ_DATE.format(signedAt)}, server date ${AMZ_DATE.format(serverTime)}"}"""
            }
            val bytes = body.toByteArray()
            output.write(
                ("HTTP/1.1 $status\r\n" +
                    "Date: ${HTTP_DATE.format(serverTime)}\r\n" +
                    "Content-Type: application/x-amz-json-1.0\r\n" +
                    "x-amzn-RequestId: mock-${System.nanoTime()}\r\n" +
                    "Content-Length: ${bytes.size}\r\n\r\n").toByteArray(),
            )
            output.write(bytes)
            output.flush()
        }
    }

    private fun readLine(input: BufferedInputStream): String? {
        val sb = StringBuilder()
        while (true) {
            val c = input.read()
            if (c == -1) return if (sb.isEmpty()) null else sb.toString()
            if (c == '\n'.code) return sb.toString().trimEnd('\r')
            sb.append(c.toChar())
        }
    }
}
