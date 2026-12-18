package org.radarbase.jersey.auth

import com.auth0.jwt.JWT
import com.auth0.jwt.algorithms.Algorithm
import com.sun.net.httpserver.HttpServer
import jakarta.inject.Singleton
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Request
import org.apache.logging.log4j.LogManager
import org.apache.logging.log4j.core.LogEvent
import org.apache.logging.log4j.core.LoggerContext
import org.apache.logging.log4j.core.appender.AbstractAppender
import org.glassfish.jersey.grizzly2.httpserver.GrizzlyHttpServerFactory
import org.glassfish.jersey.internal.inject.AbstractBinder
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.MethodOrderer
import org.junit.jupiter.api.Order
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.TestMethodOrder
import org.radarbase.auth.authorization.AuthorizationBackend
import org.radarbase.auth.authorization.Permission
import org.radarbase.auth.keto.KetoTupleProjector
import org.radarbase.auth.keto.KetoWriteClient
import org.radarbase.auth.keto.OrganizationFacts
import org.radarbase.auth.keto.PlatformFacts
import org.radarbase.auth.keto.ProjectFacts
import org.radarbase.auth.keto.SubjectFacts
import org.radarbase.auth.keto.UserFacts
import org.radarbase.jersey.config.ConfigLoader
import org.radarbase.jersey.enhancer.Enhancers
import org.radarbase.jersey.enhancer.JerseyResourceEnhancer
import org.radarbase.jersey.mock.MockProjectService
import org.radarbase.jersey.service.ProjectService
import java.io.File
import java.lang.management.ManagementFactory
import java.net.InetSocketAddress
import java.net.URI
import java.security.KeyPairGenerator
import java.security.interfaces.RSAPrivateKey
import java.security.interfaces.RSAPublicKey
import java.time.Duration
import java.time.Instant
import java.util.Base64
import java.util.Date
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Task 10 real-service test: a real radar-jersey app (MockResource, one `@NeedsPermission` resource)
 * with TOKEN, SHADOW and KETO backends against a real Keto v26.2.0 (compose project kauth-t10-test,
 * `src/test/compose`), tokens signed RS256 and verified through a JWKS stub.
 *
 * Needs `docker compose -p kauth-t10-test -f radar-jersey/src/test/compose/docker-compose.yml up -d`;
 * skipped when Keto is not on KETO_READ_URL (default http://127.0.0.1:47220). Measurements go to
 * build/task10-real-service.txt.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation::class)
internal class AuthorizationBackendRealServiceTest {
    private val ketoRead = System.getenv("KETO_READ_URL") ?: "http://127.0.0.1:47220"
    private val ketoWrite = System.getenv("KETO_WRITE_URL") ?: "http://127.0.0.1:47221"
    private val container = "kauth-t10-test-keto-1"
    private val composeFile = File("src/test/compose/docker-compose.yml").absolutePath
    private val report = StringBuilder()
    private val http = OkHttpClient.Builder().callTimeout(Duration.ofSeconds(20)).build()

    private val rsa = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
    private val algorithm = Algorithm.RSA256(rsa.public as RSAPublicKey, rsa.private as RSAPrivateKey)
    private lateinit var jwks: HttpServer

    private val logLines = CopyOnWriteArrayList<String>()
    private val appender = object : AbstractAppender("t10", null, null, true, emptyArray()) {
        override fun append(event: LogEvent) {
            logLines += event.message.formattedMessage
        }
    }

    @BeforeAll
    fun start() {
        val ready = runCatching { request("$ketoRead/health/ready", null) }.getOrNull()?.first == 200
        assumeTrue(ready, "Keto is not up on $ketoRead")
        seed()
        val n = Base64.getUrlEncoder().withoutPadding().encodeToString((rsa.public as RSAPublicKey).modulus.toByteArray().dropWhile { it == 0.toByte() }.toByteArray())
        val body = """{"keys":[{"kty":"RSA","alg":"RS256","use":"sig","kid":"k1","n":"$n","e":"AQAB"}]}"""
        jwks = HttpServer.create(InetSocketAddress("127.0.0.1", JWKS_PORT), 0).apply {
            createContext("/jwks") { ex ->
                val bytes = body.toByteArray()
                ex.responseHeaders.add("Content-Type", "application/json")
                ex.sendResponseHeaders(200, bytes.size.toLong())
                ex.responseBody.use { it.write(bytes) }
            }
            start()
        }
        val ctx = LogManager.getContext(false) as LoggerContext
        appender.start()
        ctx.configuration.addAppender(appender)
        ctx.configuration.rootLogger.addAppender(appender, null, null)
        ctx.updateLoggers()
    }

    @AfterAll
    fun stop() {
        if (::jwks.isInitialized) jwks.stop(0)
        File("build/task10-real-service.txt").apply { parentFile.mkdirs() }.writeText(report.toString())
        // leave Keto running for compose teardown by the caller
    }

    private fun seed() = runBlocking {
        KetoWriteClient(ketoWrite).patch(
            KetoTupleProjector.tuples(PlatformFacts(setOf("root"))) +
                KetoTupleProjector.tuples(OrganizationFacts("orgA", emptySet(), setOf("projA"))) +
                KetoTupleProjector.tuples(OrganizationFacts("orgB", emptySet(), setOf("projB"))) +
                KetoTupleProjector.tuples(ProjectFacts("projA", "orgA", setOf("adminA", "kadmin"), emptySet(), emptySet(), emptySet())) +
                KetoTupleProjector.tuples(ProjectFacts("projB", "orgB", setOf("adminB"), emptySet(), emptySet(), emptySet())) +
                KetoTupleProjector.tuples(SubjectFacts("partA", setOf("projA"), "projA")) +
                KetoTupleProjector.tuples(SubjectFacts("partB", setOf("projB"), "projB")) +
                KetoTupleProjector.tuples(UserFacts("adminA", emptySet(), setOf("projA"))) +
                KetoTupleProjector.tuples(UserFacts("kadmin", emptySet(), setOf("projA"))) +
                KetoTupleProjector.tuples(UserFacts("adminB", emptySet(), setOf("projB"))),
            emptySet(),
        )
    }

    // ---------------------------------------------------------------------------------------- app

    private class T10Enhancer : JerseyResourceEnhancer {
        override val packages: Array<String> = arrayOf("org.radarbase.jersey.mock.resource")
        override fun AbstractBinder.enhance() {
            bind(MockProjectService(mapOf("orgA" to listOf("projA"), "orgB" to listOf("projB"))))
                .to(ProjectService::class.java).`in`(Singleton::class.java)
        }
    }

    private fun config(backend: AuthorizationBackend, url: String?) = AuthConfig(
        jwtResourceName = "res_ManagementPortal",
        jwksUrls = listOf("http://127.0.0.1:$JWKS_PORT/jwks"),
        authorizationBackend = backend,
        ketoReadUrl = url,
    )

    private fun launch(config: AuthConfig): org.glassfish.grizzly.http.server.HttpServer {
        val resources = ConfigLoader.createResourceConfig(
            listOf(T10Enhancer(), Enhancers.radar(config), Enhancers.managementPortal(config), Enhancers.exception),
        )
        return GrizzlyHttpServerFactory.createHttpServer(URI.create("http://127.0.0.1:$APP_PORT"), resources).also { it.start() }
    }

    private fun <T> withApp(backend: AuthorizationBackend, url: String? = ketoRead, block: () -> T): T {
        val server = launch(config(backend, url))
        try {
            return block()
        } finally {
            server.shutdownNow()
        }
    }

    private fun token(
        login: String?,
        roles: List<String> = emptyList(),
        grant: String = "authorization_code",
        clientId: String = "ManagementPortalapp",
        subject: String? = login,
        scopes: List<String> = Permission.scopes().toList(),
    ): String = JWT.create()
        .withKeyId("k1")
        .withIssuer("RADAR")
        .withIssuedAt(Date.from(Instant.now()))
        .withExpiresAt(Date.from(Instant.now().plusSeconds(1800)))
        .withAudience("res_ManagementPortal")
        .withSubject(subject)
        .withArrayClaim("scope", scopes.toTypedArray())
        .withArrayClaim("roles", roles.toTypedArray())
        .withClaim("client_id", clientId)
        .withClaim("grant_type", grant)
        .withClaim("jti", java.util.UUID.randomUUID().toString())
        .apply { if (login != null) withClaim("user_name", login) }
        .sign(algorithm)

    private fun adminA() = token("adminA", listOf("projA:ROLE_PROJECT_ADMIN"))
    private fun adminB() = token("adminB", listOf("projB:ROLE_PROJECT_ADMIN"))
    private fun partA() = token("partA", listOf("projA:ROLE_PARTICIPANT"))
    private fun client() = token(null, grant = "client_credentials", clientId = "svc", subject = "svc")

    /** Status and latency in ms. */
    private fun get(path: String, bearer: String?): Pair<Int, Long> = request("http://127.0.0.1:$APP_PORT$path", bearer)

    private fun request(url: String, bearer: String?): Pair<Int, Long> {
        val t0 = System.nanoTime()
        val builder = Request.Builder().url(url).header("Accept", "application/json")
        if (bearer != null) builder.header("Authorization", "Bearer $bearer")
        http.newCall(builder.build()).execute().use { return it.code to (System.nanoTime() - t0) / 1_000_000 }
    }

    private fun docker(vararg args: String): String {
        val p = ProcessBuilder(listOf("docker") + args).redirectErrorStream(true).start()
        val out = p.inputStream.bufferedReader().readText()
        check(p.waitFor(60, TimeUnit.SECONDS)) { "docker ${args.toList()} hung" }
        return out
    }

    private fun threads(): Map<String, Int> {
        val names = Thread.getAllStackTraces().keys.map { it.name }
        return mapOf(
            "authz-shadow" to names.count { it.startsWith("authz-shadow") },
            "keto-http" to names.count { it.startsWith("keto-http") },
            "HttpClient" to names.count { it.startsWith("HttpClient") },
            "total" to names.size,
        )
    }

    private fun line(text: String) {
        synchronized(report) { report.appendLine(text) }
        println("T10 $text")
    }

    // --------------------------------------------------------------------------- items 1-5, 6

    private data class Case(val name: String, val path: String, val bearer: () -> String?, val expected: Int)

    private val cases = listOf(
        Case("1 admin of project", "/projects/projA/users/partA", ::adminA, 200),
        Case("2 other-project admin", "/projects/projA/users/partA", ::adminB, 403),
        Case("3 participant own data", "/projects/projA/users/partA", ::partA, 200),
        Case("4 participant other data (subject)", "/projects/projA/users/partB", ::partA, 403),
        Case("4b participant other data (project)", "/projects/projB/users/partB", ::partA, 403),
        Case("5 client credentials (R60)", "/projects/projA/users/partA", ::client, 200),
        Case("5b client credentials, other project", "/projects/projB/users/partB", ::client, 200),
        Case("x no token", "/projects/projA/users/partA", { null }, 401),
        Case("x scope-less client", "/projects/projA/users/partA", { token(null, grant = "client_credentials", clientId = "svc", subject = "svc", scopes = listOf("PROJECT.READ")) }, 403),
        Case("x unknown login, no role", "/projects/projA/users/partA", { token("stranger") }, 403),
    )

    @Test
    @Order(1)
    fun matrix_per_backend() {
        for (backend in AuthorizationBackend.entries) {
            withApp(backend) {
                for (c in cases) {
                    val (code, ms) = get(c.path, c.bearer())
                    line("matrix backend=$backend case='${c.name}' expected=${c.expected} got=$code ${ms}ms")
                    assertEquals(c.expected, code, "$backend ${c.name}")
                }
            }
        }
    }

    @Test
    @Order(2)
    fun shadow_logs_mismatch_and_follows_token() {
        withApp(AuthorizationBackend.SHADOW) {
            logLines.clear()
            // token says admin, Keto says nothing: allowed, mismatch shadow=false
            val ghost = token("ghost", listOf("projA:ROLE_PROJECT_ADMIN"))
            assertEquals(200, get("/projects/projA/users/partA", ghost).first)
            // token has the scope via another project only, Keto says admin of projA: denied, mismatch shadow=true
            val keto = token("kadmin", listOf("projB:ROLE_PROJECT_ADMIN"))
            assertEquals(403, get("/projects/projA/users/partA", keto).first)
            // agreement: no log line for adminA
            assertEquals(200, get("/projects/projA/users/partA", adminA()).first)
            val deadline = System.currentTimeMillis() + 5000
            while (logLines.count { "authz_shadow" in it } < 2 && System.currentTimeMillis() < deadline) Thread.sleep(50)
            Thread.sleep(500)
            val shadow = logLines.filter { "authz_shadow" in it }
            shadow.forEach { line("shadow log: $it") }
            assertTrue(shadow.any { "authz_shadow_mismatch" in it && "caller=ghost" in it && "primary=true" in it && "shadow=false" in it }, "ghost mismatch")
            assertTrue(shadow.any { "authz_shadow_mismatch" in it && "caller=kadmin" in it && "primary=false" in it && "shadow=true" in it }, "kadmin mismatch")
            assertTrue(shadow.none { "caller=adminA" in it }, "agreement is not logged")
        }
    }

    // ---------------------------------------------------------------------------------- item 7

    private fun percentile(values: List<Long>, p: Int) = values.sorted().let { it[((it.size - 1) * p) / 100] }

    /** [n] requests from [concurrency] threads over a mix of allowed and denied cases; returns latencies and wrong answers. */
    private fun load(n: Int, concurrency: Int): Pair<List<Long>, Int> {
        val pool = Executors.newFixedThreadPool(concurrency)
        val mix = cases.filter { it.expected == 200 || it.expected == 403 }
        val wrong = java.util.concurrent.atomic.AtomicInteger()
        val tokens = mix.map { it.bearer() }
        try {
            val futures = (0 until n).map { i ->
                pool.submit<Long> {
                    val c = mix[i % mix.size]
                    val (code, ms) = get(c.path, tokens[i % mix.size])
                    if (code != c.expected) wrong.incrementAndGet()
                    ms
                }
            }
            return futures.map { it.get(120, TimeUnit.SECONDS) } to wrong.get()
        } finally {
            pool.shutdownNow()
        }
    }

    private fun waitReady() {
        val deadline = System.currentTimeMillis() + 30_000
        while (System.currentTimeMillis() < deadline) {
            if (runCatching { request("$ketoRead/health/ready", null).first }.getOrNull() == 200) return
            Thread.sleep(300)
        }
        error("Keto not ready")
    }

    private fun failure(name: String, disrupt: () -> Unit, restore: () -> Unit) {
        // baseline: TOKEN backend, then SHADOW healthy
        val (tokenLat, tokenWrong) = withApp(AuthorizationBackend.TOKEN) { load(300, 16).also { load(100, 16) } }
        val (shadowOkLat, shadowOkWrong) = withApp(AuthorizationBackend.SHADOW) { load(300, 16).also { load(100, 16) } }
        line("[$name] TOKEN baseline p50=${percentile(tokenLat, 50)}ms p99=${percentile(tokenLat, 99)}ms wrong=$tokenWrong")
        line("[$name] SHADOW, Keto healthy p50=${percentile(shadowOkLat, 50)}ms p99=${percentile(shadowOkLat, 99)}ms wrong=$shadowOkWrong")
        disrupt()
        try {
            // KETO backend: never an allow, report status and latency
            withApp(AuthorizationBackend.KETO) {
                for (c in cases.filter { it.expected in setOf(200, 403) }) {
                    val (code, ms) = get(c.path, c.bearer())
                    line("[$name] KETO case='${c.name}' normal=${c.expected} got=$code ${ms}ms")
                    if (c.expected == 403) assertTrue(code == 403 || code == 503, "KETO must not allow: ${c.name} got $code")
                    if (c.name.startsWith("1 ") || c.name.startsWith("3 ")) assertTrue(code == 403 || code == 503, "KETO fails closed: ${c.name} got $code")
                    if (c.name.startsWith("5")) assertEquals(200, code, "client credentials never need Keto (R60)")
                }
            }
            // SHADOW backend: answers match TOKEN, latency barely moves, threads bounded
            withApp(AuthorizationBackend.SHADOW) {
                val before = threads()
                var peak = before
                val stopSampling = AtomicBoolean()
                val sampler = Thread {
                    while (!stopSampling.get()) {
                        val t = threads()
                        peak = peak.mapValues { (k, v) -> maxOf(v, t.getValue(k)) }
                        Thread.sleep(25)
                    }
                }.apply {
                    isDaemon = true
                    start()
                }
                val (lat, wrong) = load(300, 16)
                // a second batch right away: pile-up would show here
                val (lat2, wrong2) = load(300, 16)
                stopSampling.set(true)
                sampler.join()
                val during = threads()
                line("[$name] SHADOW, Keto failed p50=${percentile(lat + lat2, 50)}ms p99=${percentile(lat + lat2, 99)}ms max=${(lat + lat2).max()}ms wrong=${wrong + wrong2} (600 requests)")
                line("[$name] SHADOW threads before=$before peak=$peak at-end=$during")
                Thread.sleep(8000)
                line("[$name] SHADOW threads 8s after load=${threads()}")
                assertEquals(0, wrong + wrong2, "SHADOW must answer as TOKEN")
                assertTrue(peak.getValue("authz-shadow") <= 2, "shadow threads bounded: $peak")
                assertTrue(peak.getValue("keto-http") <= 8, "keto http threads bounded: $peak")
                assertTrue(percentile(lat + lat2, 50) <= percentile(tokenLat, 50) + 100, "median latency barely moves")
            }
        } finally {
            restore()
        }
    }

    @Test
    @Order(3)
    fun keto_hung() = failure(
        "hung",
        { docker("pause", container) },
        {
            docker("unpause", container)
            waitReady()
        },
    )

    @Test
    @Order(4)
    fun keto_stopped() = failure(
        "stopped",
        { docker("compose", "-p", "kauth-t10-test", "-f", composeFile, "stop", "keto") },
        {
            docker("compose", "-p", "kauth-t10-test", "-f", composeFile, "start", "keto")
            waitReady()
            seed()
        },
    )

    // ---------------------------------------------------------------------------------- item 8

    @Test
    @Order(5)
    fun startup_fails_fast_without_valid_keto_url() {
        for (backend in listOf(AuthorizationBackend.KETO, AuthorizationBackend.SHADOW)) {
            for (url in listOf(null, "", "   ", "not a url", "http://", "ftp://keto:4466", "keto:4466", "http://[::1")) {
                val outcome = try {
                    val server = launch(config(backend, url))
                    try {
                        // not failed at startup: what does the first request do?
                        val (code, _) = get("/projects/projA/users/partA", adminA())
                        "STARTED, first request -> $code"
                    } finally {
                        server.shutdownNow()
                    }
                } catch (ex: Throwable) {
                    "FAILED AT STARTUP ${generateSequence(ex) { it.cause }.last().javaClass.simpleName}: ${generateSequence(ex) { it.cause }.last().message}"
                }
                line("startup backend=$backend url=${url?.let { "'$it'" }} -> $outcome")
            }
        }
    }

    /** Env-driven startup, run once per scenario: T10_ENV_PROBE=1 AUTH_AUTHORIZATION_BACKEND=... (see report). */
    @Test
    @Order(6)
    fun startup_from_environment() {
        assumeTrue(System.getenv("T10_ENV_PROBE") == "1", "env probe only")
        val envConfig = AuthConfig(jwtResourceName = "res_ManagementPortal", jwksUrls = listOf("http://127.0.0.1:$JWKS_PORT/jwks"))
        val outcome = try {
            val resources = ConfigLoader.createResourceConfig(
                listOf(T10Enhancer(), Enhancers.radar(envConfig), Enhancers.managementPortal(envConfig), Enhancers.exception),
            )
            val server = GrizzlyHttpServerFactory.createHttpServer(URI.create("http://127.0.0.1:$APP_PORT"), resources).also { it.start() }
            try {
                "STARTED, admin request -> ${get("/projects/projA/users/partA", adminA()).first}"
            } finally {
                server.shutdownNow()
            }
        } catch (ex: Throwable) {
            "FAILED AT STARTUP ${generateSequence(ex) { it.cause }.last().javaClass.simpleName}: ${generateSequence(ex) { it.cause }.last().message}"
        }
        line("env AUTH_AUTHORIZATION_BACKEND=${System.getenv("AUTH_AUTHORIZATION_BACKEND")} AUTH_KETO_READ_URL=${System.getenv("AUTH_KETO_READ_URL")} -> $outcome")
    }

    // ---------------------------------------------------------------------------------- item 9

    @Test
    @Order(7)
    fun shutdown_leaves_no_shadow_threads() {
        fun shadowThreads() = Thread.getAllStackTraces().keys.filter { it.name.startsWith("authz-shadow") && it.isAlive }.map { it.name }
        val leftBefore = shadowThreads()
        val server = launch(config(AuthorizationBackend.SHADOW, ketoRead))
        for (c in cases.take(4)) get(c.path, c.bearer())
        val running = shadowThreads()
        line("shutdown: shadow threads before start=$leftBefore while running=$running keto-http=${threads()["keto-http"]}")
        val dumpRunning = ManagementFactory.getThreadMXBean().dumpAllThreads(false, false).map { it.threadName }
        server.shutdownNow()
        val deadline = System.currentTimeMillis() + 10_000
        while (shadowThreads().isNotEmpty() && System.currentTimeMillis() < deadline) Thread.sleep(100)
        val after = ManagementFactory.getThreadMXBean().dumpAllThreads(false, false).map { it.threadName }
        val ownLeft = shadowThreads()
        line("shutdown: shadow threads after shutdown=$ownLeft")
        line("shutdown: thread names after shutdown matching authz|keto|HttpClient: ${after.filter { Regex("authz|keto|HttpClient|shadow", RegexOption.IGNORE_CASE).containsMatchIn(it) }}")
        File("build/task10-thread-dump.txt").writeText(
            "running:\n" + dumpRunning.sorted().joinToString("\n") + "\n\nafter shutdown:\n" + after.sorted().joinToString("\n"),
        )
        assertTrue(running.size > leftBefore.size || running.isNotEmpty(), "shadow threads were started")
        assertTrue(ownLeft.isEmpty(), "shadow threads left after shutdown: $ownLeft")
    }

    companion object {
        private const val JWKS_PORT = 47222
        private const val APP_PORT = 47223
    }
}
