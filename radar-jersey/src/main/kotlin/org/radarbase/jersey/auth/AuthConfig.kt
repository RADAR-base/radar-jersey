/*
 * Copyright (c) 2019. The Hyve
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 *
 * See the file LICENSE in the root of this repository.
 */

package org.radarbase.jersey.auth

import com.fasterxml.jackson.annotation.JsonIgnore
import org.radarbase.auth.authorization.AuthorizationBackend
import org.radarbase.jersey.config.ConfigLoader.copyEnv
import org.radarbase.jersey.config.ConfigLoader.copyOnChange
import java.time.Duration

data class AuthConfig(
    /** ManagementPortal configuration. */
    val managementPortal: MPConfig = MPConfig(),
    /** OAuth 2.0 resource name. */
    val jwtResourceName: String,
    /** OAuth 2.0 issuer. */
    val jwtIssuer: String? = null,
    /** ECDSA public keys used for verifying incoming OAuth 2.0 JWT. */
    val jwtECPublicKeys: List<String>? = null,
    /** RSA public keys used for verifying incoming OAuth 2.0 JWT. */
    val jwtRSAPublicKeys: List<String>? = null,
    /** p12 keystore file path used for verifying incoming OAuth 2.0 JWT. */
    val jwtKeystorePath: String? = null,
    /** Key alias in p12 keystore for verifying incoming OAuth 2.0 JWT. */
    val jwtKeystoreAlias: String? = null,
    /** Key password for the key alias in the p12 keystore. */
    val jwtKeystorePassword: String? = null,
    val jwksUrls: List<String> = emptyList(),
    /** Where permission decisions come from: token roles (default), token roles with Keto in shadow, or Keto. */
    val authorizationBackend: AuthorizationBackend = AuthorizationBackend.TOKEN,
    /** Keto read API URL. Required if [authorizationBackend] is SHADOW or KETO. */
    val ketoReadUrl: String? = null,
) {
    fun withEnv(env: (String?) -> String? = System::getenv): AuthConfig = this
        .copyOnChange(managementPortal, { it.withEnv() }) { copy(managementPortal = it) }
        .copyEnv("AUTH_KEYSTORE_PASSWORD", env) { copy(jwtKeystorePassword = it) }
        .copyEnv("AUTH_AUTHORIZATION_BACKEND", env) { copy(authorizationBackend = parseBackend(it)) }
        .copyEnv("AUTH_KETO_READ_URL", env) { copy(ketoReadUrl = it) }

    /** Fails at startup if Keto is selected without a read URL; never falls back to TOKEN. */
    fun requireValidAuthorization() {
        require(authorizationBackend == AuthorizationBackend.TOKEN || !ketoReadUrl.isNullOrBlank()) {
            "Authorization backend $authorizationBackend needs ketoReadUrl (or AUTH_KETO_READ_URL)"
        }
    }

    private fun parseBackend(value: String): AuthorizationBackend = try {
        AuthorizationBackend.valueOf(value.trim().uppercase())
    } catch (ex: IllegalArgumentException) {
        throw IllegalArgumentException("AUTH_AUTHORIZATION_BACKEND must be one of ${AuthorizationBackend.entries}", ex)
    }
}

data class MPConfig(
    /** URL for the current service to find the ManagementPortal installation. */
    val url: String? = null,
    /** OAuth 2.0 client ID to get data from the ManagementPortal with. */
    val clientId: String? = null,
    /** OAuth 2.0 client secret to get data from the ManagementPortal with. */
    val clientSecret: String? = null,
    /** Interval after which the list of projects should be refreshed (minutes). */
    val syncProjectsIntervalMin: Long = 5,
    /** Interval after which the list of subjects in a project should be refreshed (minutes). */
    val syncParticipantsIntervalMin: Long = 5,
) {
    /** Interval after which the list of projects should be refreshed. */
    @JsonIgnore
    val syncProjectsInterval: Duration = Duration.ofMinutes(syncProjectsIntervalMin)

    /** Interval after which the list of subjects in a project should be refreshed. */
    @JsonIgnore
    val syncParticipantsInterval: Duration = Duration.ofMinutes(syncParticipantsIntervalMin)

    fun withEnv(): MPConfig = this
        .copyEnv("MANAGEMENT_PORTAL_CLIENT_ID") { copy(clientId = it) }
        .copyEnv("MANAGEMENT_PORTAL_CLIENT_SECRET") { copy(clientSecret = it) }
}
