package org.radarbase.jersey.auth.jwt

import jakarta.ws.rs.core.Context
import org.glassfish.jersey.internal.inject.DisposableSupplier
import org.radarbase.auth.authorization.AuthorizationOracle
import org.radarbase.auth.authorization.AuthorizationOracles
import org.radarbase.auth.authorization.EntityRelationService
import org.radarbase.jersey.auth.AuthConfig
import org.radarbase.jersey.service.ProjectService

/** Builds the oracle selected by [AuthConfig.authorizationBackend]; closes it on application shutdown. */
class AuthorizationOracleFactory(
    @Context projectService: ProjectService,
    @Context private val config: AuthConfig,
) : DisposableSupplier<AuthorizationOracle> {
    private val relationService = object : EntityRelationService {
        override suspend fun findOrganizationOfProject(project: String): String {
            return projectService.projectOrganization(project)
        }
    }

    override fun get(): AuthorizationOracle = AuthorizationOracles.create(
        config.authorizationBackend,
        relationService,
        config.ketoReadUrl,
    )

    // the shadow oracle owns threads
    override fun dispose(instance: AuthorizationOracle) {
        (instance as? AutoCloseable)?.close()
    }
}
