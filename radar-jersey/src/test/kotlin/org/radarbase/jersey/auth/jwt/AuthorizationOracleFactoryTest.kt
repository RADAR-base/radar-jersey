package org.radarbase.jersey.auth.jwt

import jakarta.inject.Singleton
import kotlinx.coroutines.runBlocking
import org.glassfish.jersey.internal.inject.AbstractBinder
import org.glassfish.jersey.server.ApplicationHandler
import org.glassfish.jersey.server.ResourceConfig
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.radarbase.auth.authorization.AuthorizationBackend
import org.radarbase.auth.authorization.AuthorizationOracle
import org.radarbase.auth.authorization.EntityDetails
import org.radarbase.auth.authorization.MPAuthorizationOracle
import org.radarbase.auth.authorization.Permission
import org.radarbase.auth.authorization.ShadowAuthorizationOracle
import org.radarbase.auth.keto.KetoContainer
import org.radarbase.auth.keto.KetoTupleProjector
import org.radarbase.auth.keto.KetoWriteClient
import org.radarbase.auth.keto.OrganizationFacts
import org.radarbase.auth.keto.ProjectFacts
import org.radarbase.auth.token.DataRadarToken
import org.radarbase.jersey.auth.AuthConfig
import org.radarbase.jersey.enhancer.RadarJerseyResourceEnhancer
import org.radarbase.jersey.mock.MockProjectService
import org.radarbase.jersey.service.ProjectService
import org.testcontainers.DockerClientFactory
import java.time.Instant

internal class AuthorizationOracleFactoryTest {
    private val projects = MockProjectService(mapOf("orgA" to listOf("projA")))
    private val base = AuthConfig(jwtResourceName = "res_test")

    private fun oracle(config: AuthConfig) = AuthorizationOracleFactory(projects, config).get()

    @Test
    fun default_is_token_oracle() {
        assertEquals(AuthorizationBackend.TOKEN, base.authorizationBackend)
        assertInstanceOf(MPAuthorizationOracle::class.java, oracle(base))
    }

    @Test
    fun shadow_config_builds_shadow_oracle() {
        val shadow = oracle(base.copy(authorizationBackend = AuthorizationBackend.SHADOW, ketoReadUrl = "http://localhost:4466"))
        assertInstanceOf(ShadowAuthorizationOracle::class.java, shadow)
        (shadow as AutoCloseable).close()
    }

    @Test
    fun env_overrides_backend() {
        val env = mapOf("AUTH_AUTHORIZATION_BACKEND" to "keto", "AUTH_KETO_READ_URL" to "http://keto:4466")
        val config = base.withEnv { env[it] }
        assertEquals(AuthorizationBackend.KETO, config.authorizationBackend)
        assertEquals("http://keto:4466", config.ketoReadUrl)
        assertEquals(base, base.withEnv { null })
        assertThrows<IllegalArgumentException> { base.withEnv { if (it == "AUTH_AUTHORIZATION_BACKEND") "nope" else null } }
    }

    @Test
    fun keto_or_shadow_without_url_fails_at_startup() {
        for (backend in listOf(AuthorizationBackend.KETO, AuthorizationBackend.SHADOW)) {
            for (url in listOf(null, " ")) {
                val config = base.copy(authorizationBackend = backend, ketoReadUrl = url)
                val enhancer = RadarJerseyResourceEnhancer(config)
                val binder = object : AbstractBinder() {
                    override fun configure() = with(enhancer) { enhance() }
                }
                val ex = assertThrows<IllegalArgumentException> { binder.bindings }
                assertTrue("ketoReadUrl" in ex.message!!, ex.message)
                assertThrows<IllegalArgumentException> { oracle(config) }
            }
        }
    }

    @Test
    fun oracle_is_closed_on_application_shutdown() {
        val config = base.copy(authorizationBackend = AuthorizationBackend.SHADOW, ketoReadUrl = "http://localhost:4466")
        val resourceConfig = ResourceConfig().register(object : AbstractBinder() {
            override fun configure() {
                bind(config).to(AuthConfig::class.java)
                bind(projects).to(ProjectService::class.java)
                bindFactory(AuthorizationOracleFactory::class.java).to(AuthorizationOracle::class.java).`in`(Singleton::class.java)
            }
        })
        val handler = ApplicationHandler(resourceConfig)
        val shadow = handler.injectionManager.getInstance(AuthorizationOracle::class.java) as ShadowAuthorizationOracle
        val executor = ShadowAuthorizationOracle::class.java.getDeclaredField("executor")
            .apply { isAccessible = true }.get(shadow) as java.util.concurrent.ExecutorService
        assertFalse(executor.isShutdown)
        handler.injectionManager.shutdown()
        assertTrue(executor.isShutdown)
    }

    /** Also proves radar-auth's Keto client runs next to radar-jersey's own dependency versions (Ktor, kotlinx). */
    @Test
    fun keto_oracle_checks_against_real_keto() {
        assumeTrue(DockerClientFactory.instance().isDockerAvailable, "Docker unavailable")
        KetoContainer().use { keto ->
            keto.start()
            runBlocking {
                KetoWriteClient(keto.writeUrl).patch(
                    KetoTupleProjector.tuples(OrganizationFacts("orgA", emptySet(), setOf("projA"))) +
                        KetoTupleProjector.tuples(ProjectFacts("projA", "orgA", setOf("adminA"), emptySet(), emptySet(), emptySet())),
                    emptySet(),
                )
            }
            val oracle = oracle(base.copy(authorizationBackend = AuthorizationBackend.KETO, ketoReadUrl = keto.readUrl))
            fun allowed(login: String) = runBlocking {
                val token = DataRadarToken(
                    roles = emptySet(),
                    scopes = Permission.scopes().toSet(),
                    grantType = "authorization_code",
                    subject = login,
                    username = login,
                    clientId = "ManagementPortalapp",
                    expiresAt = Instant.now().plusSeconds(3600),
                )
                oracle.hasPermission(token, Permission.PROJECT_READ, EntityDetails(project = "projA"))
            }
            assertTrue(allowed("adminA"))
            assertFalse(allowed("stranger"))
        }
    }
}
