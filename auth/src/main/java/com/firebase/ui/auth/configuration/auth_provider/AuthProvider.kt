/*
 * Copyright 2025 Google Inc. All Rights Reserved.
 *
 * Licensed under the Apache License, Version 2.0 (the "License"); you may not use this file except
 * in compliance with the License. You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software distributed under the
 * License is distributed on an "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either
 * express or implied. See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.firebase.ui.auth.configuration.auth_provider

import android.app.Activity
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.util.Log
import androidx.annotation.RestrictTo
import androidx.compose.ui.graphics.Color
import androidx.core.net.toUri
import androidx.credentials.ClearCredentialStateRequest
import androidx.credentials.CredentialManager
import androidx.credentials.GetCredentialRequest
import androidx.datastore.preferences.core.stringPreferencesKey
import com.facebook.AccessToken
import com.firebase.ui.auth.R
import com.firebase.ui.auth.configuration.AuthUIConfiguration
import com.firebase.ui.auth.configuration.AuthUIConfigurationDsl
import com.firebase.ui.auth.configuration.PasswordRule
import com.firebase.ui.auth.configuration.theme.AuthUIAsset
import com.firebase.ui.auth.util.ContinueUrlBuilder
import com.firebase.ui.auth.util.PhoneNumberUtils
import com.firebase.ui.auth.util.Preconditions
import com.firebase.ui.auth.util.ProviderAvailability
import com.google.android.gms.auth.api.identity.AuthorizationRequest
import com.google.android.gms.auth.api.identity.AuthorizationResult
import com.google.android.gms.auth.api.identity.Identity
import com.google.android.gms.common.api.ApiException
import com.google.android.gms.common.api.CommonStatusCodes
import com.google.android.gms.common.api.Scope
import com.google.android.libraries.identity.googleid.GetGoogleIdOption
import com.google.android.libraries.identity.googleid.GoogleIdTokenCredential
import com.google.firebase.FirebaseException
import com.google.firebase.auth.ActionCodeSettings
import com.google.firebase.auth.AuthCredential
import com.google.firebase.auth.EmailAuthProvider
import com.google.firebase.auth.FacebookAuthProvider
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.auth.GithubAuthProvider
import com.google.firebase.auth.GoogleAuthProvider
import com.google.firebase.auth.MultiFactorSession
import com.google.firebase.auth.PhoneAuthCredential
import com.google.firebase.auth.PhoneAuthOptions
import com.google.firebase.auth.PhoneAuthProvider
import com.google.firebase.auth.TwitterAuthProvider
import com.google.firebase.auth.UserProfileChangeRequest
import com.google.firebase.auth.actionCodeSettings
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.tasks.await
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume

@AuthUIConfigurationDsl
class AuthProvidersBuilder {
    private val providers = mutableListOf<AuthProvider>()

    fun provider(provider: AuthProvider) {
        providers.add(provider)
    }

    internal fun build(): List<AuthProvider> = providers.toList()
}

/**
 * Enum class to represent all possible providers.
 */
internal enum class Provider(
    val id: String,
    val providerName: String,
    val isSocialProvider: Boolean = false,
) {
    GOOGLE(GoogleAuthProvider.PROVIDER_ID, providerName = "Google", isSocialProvider = true),
    FACEBOOK(FacebookAuthProvider.PROVIDER_ID, providerName = "Facebook", isSocialProvider = true),
    TWITTER(TwitterAuthProvider.PROVIDER_ID, providerName = "Twitter", isSocialProvider = true),
    GITHUB(GithubAuthProvider.PROVIDER_ID, providerName = "Github", isSocialProvider = true),
    EMAIL(EmailAuthProvider.PROVIDER_ID, providerName = "Email"),
    PHONE(PhoneAuthProvider.PROVIDER_ID, providerName = "Phone"),
    ANONYMOUS("anonymous", providerName = "Anonymous"),
    MICROSOFT("microsoft.com", providerName = "Microsoft", isSocialProvider = true),
    YAHOO("yahoo.com", providerName = "Yahoo", isSocialProvider = true),
    APPLE("apple.com", providerName = "Apple", isSocialProvider = true);

    companion object {
        fun fromId(id: String?): Provider? {
            return entries.find { it.id == id }
        }
    }
}

/**
 * Base abstract class for authentication providers.
 */
abstract class AuthProvider(open val providerId: String, open val providerName: String) {
    /**
     * Base abstract class for OAuth authentication providers with common properties.
     */
    abstract class OAuth(
        override val providerId: String,

        override val providerName: String,
        open val scopes: List<String> = emptyList(),
        open val customParameters: Map<String, String> = emptyMap(),
    ) : AuthProvider(providerId = providerId, providerName = providerName)

    /**
     * Email/Password authentication provider configuration.
     */
    class Email(
        /**
         * Requires the user to provide a display name. Defaults to true.
         */
        val isDisplayNameRequired: Boolean = true,

        /**
         * Enables email link sign-in, Defaults to false.
         */
        val isEmailLinkSignInEnabled: Boolean = false,

        /**
         * Forces email link sign-in to complete on the same device that initiated it.
         *
         * When enabled, prevents email links from being opened on different devices,
         * which is required for security when upgrading anonymous users. Defaults to true.
         */
        val isEmailLinkForceSameDeviceEnabled: Boolean = true,

        /**
         * Settings for email link actions.
         */
        val emailLinkActionCodeSettings: ActionCodeSettings?,

        /**
         * Allows new accounts to be created. Defaults to true.
         */
        val isNewAccountsAllowed: Boolean = true,

        /**
         * The minimum length for a password. Defaults to 6.
         */
        val minimumPasswordLength: Int = 6,

        /**
         * A list of custom password validation rules.
         */
        val passwordValidationRules: List<PasswordRule>,
    ) : AuthProvider(providerId = Provider.EMAIL.id, providerName = Provider.EMAIL.providerName) {
        companion object {
            const val SESSION_ID_LENGTH = 10
            val KEY_EMAIL = stringPreferencesKey("com.firebase.ui.auth.data.client.email")
            val KEY_PROVIDER = stringPreferencesKey("com.firebase.ui.auth.data.client.provider")
            val KEY_ANONYMOUS_USER_ID =
                stringPreferencesKey("com.firebase.ui.auth.data.client.auid")
            val KEY_SESSION_ID = stringPreferencesKey("com.firebase.ui.auth.data.client.sid")
            val KEY_IDP_TOKEN = stringPreferencesKey("com.firebase.ui.auth.data.client.idpToken")
            val KEY_IDP_SECRET = stringPreferencesKey("com.firebase.ui.auth.data.client.idpSecret")
        }

        internal fun validate(isAnonymousUpgradeEnabled: Boolean = false) {
            if (isEmailLinkSignInEnabled) {
                val actionCodeSettings = requireNotNull(emailLinkActionCodeSettings) {
                    "ActionCodeSettings cannot be null when using " +
                            "email link sign in."
                }

                check(actionCodeSettings.canHandleCodeInApp()) {
                    "You must set canHandleCodeInApp in your " +
                            "ActionCodeSettings to true for Email-Link Sign-in."
                }

                if (isAnonymousUpgradeEnabled) {
                    check(isEmailLinkForceSameDeviceEnabled) {
                        "You must force the same device flow when using email link sign in " +
                                "with anonymous user upgrade"
                    }
                }
            }
        }

        // For Send Email Link
        internal fun addSessionInfoToActionCodeSettings(
            sessionId: String,
            anonymousUserId: String,
            credentialForLinking: AuthCredential? = null,
        ): ActionCodeSettings {
            requireNotNull(emailLinkActionCodeSettings) {
                "ActionCodeSettings is required for email link sign in"
            }

            val continueUrl = continueUrl(emailLinkActionCodeSettings.url) {
                appendSessionId(sessionId)
                appendAnonymousUserId(anonymousUserId)
                appendForceSameDeviceBit(isEmailLinkForceSameDeviceEnabled)
                // Only append providerId for linking flows (when credentialForLinking is not null)
                if (credentialForLinking != null) {
                    appendProviderId(credentialForLinking.provider)
                }
            }

            return actionCodeSettings {
                url = continueUrl
                handleCodeInApp = emailLinkActionCodeSettings.canHandleCodeInApp()
                linkDomain = emailLinkActionCodeSettings.linkDomain
                iosBundleId = emailLinkActionCodeSettings.iosBundle
                setAndroidPackageName(
                    emailLinkActionCodeSettings.androidPackageName ?: "",
                    emailLinkActionCodeSettings.androidInstallApp,
                    emailLinkActionCodeSettings.androidMinimumVersion
                )
            }
        }

        // For Sign In With Email Link
        internal fun isDifferentDevice(
            sessionIdFromLocal: String?,
            sessionIdFromLink: String,
        ): Boolean {
            return sessionIdFromLocal == null || sessionIdFromLocal.isEmpty()
                    || sessionIdFromLink.isEmpty()
                    || (sessionIdFromLink != sessionIdFromLocal)
        }

        private fun continueUrl(continueUrl: String, block: ContinueUrlBuilder.() -> Unit) =
            ContinueUrlBuilder(continueUrl).apply(block).build()

        /**
         * An interface to wrap the static `EmailAuthProvider.getCredential` method to make it testable.
         * @suppress
         */
        internal interface CredentialProvider {
            fun getCredential(email: String, password: String): AuthCredential
        }

        /**
         * The default implementation of [CredentialProvider] that calls the static method.
         * @suppress
         */
        internal class DefaultCredentialProvider : CredentialProvider {
            override fun getCredential(email: String, password: String): AuthCredential {
                return EmailAuthProvider.getCredential(email, password)
            }
        }
    }

    /**
     * Phone number authentication provider configuration.
     */
    class Phone(
        /**
         * The phone number in international format.
         */
        val defaultNumber: String?,

        /**
         * The default country code to pre-select.
         */
        val defaultCountryCode: String?,

        /**
         * A list of allowed country codes.
         */
        val allowedCountries: List<String>?,

        /**
         * The timeout in seconds for receiving the SMS. Defaults to 60L.
         */
        val timeout: Long = 60L,

        /**
         * Enables instant verification of the phone number. Defaults to true.
         */
        val isInstantVerificationEnabled: Boolean = true,
    ) : AuthProvider(providerId = Provider.PHONE.id, providerName = Provider.PHONE.providerName) {
        /**
         * Sealed class representing the result of phone number verification.
         *
         * Phone verification can complete in two ways:
         * - [AutoVerified]: SMS was instantly retrieved and verified by the Firebase SDK
         * - [NeedsManualVerification]: SMS code was sent, user must manually enter it
         */
        internal sealed class VerifyPhoneNumberResult {
            /**
             * Instant verification succeeded via SMS auto-retrieval.
             *
             * @property credential The [PhoneAuthCredential] that can be used to sign in
             */
            class AutoVerified(val credential: PhoneAuthCredential) : VerifyPhoneNumberResult()

            /**
             * Instant verification failed, manual code entry required.
             *
             * @property verificationId The verification ID to use when submitting the code
             * @property token Token for resending the verification code
             */
            class NeedsManualVerification(
                val verificationId: String,
                val token: PhoneAuthProvider.ForceResendingToken,
            ) : VerifyPhoneNumberResult()
        }

        internal fun validate() {
            defaultNumber?.let {
                check(PhoneNumberUtils.isValid(it)) {
                    "Invalid phone number: $it"
                }
            }

            defaultCountryCode?.let {
                check(PhoneNumberUtils.isValidIso(it)) {
                    "Invalid country iso: $it"
                }
            }

            allowedCountries?.forEach { code ->
                check(PhoneNumberUtils.isValidIso(code)) {
                    "Invalid input: You must provide a valid country iso (alpha-2) " +
                            "or code (e-164). e.g. 'us' or '+1'. Invalid code: $code"
                }
            }
        }

        /**
         * Internal wrapper that exposes Firebase Phone Authentication verification as a [Flow].
         *
         * Firebase's [PhoneAuthProvider.OnVerificationStateChangedCallbacks] is a multi-shot
         * callback: for the same request it can report `onCodeSent` and then, once the SMS is
         * auto-retrieved, `onVerificationCompleted`. Each callback becomes one emission, so no
         * result is ever dropped.
         *
         * **Callback mapping:**
         * - `onVerificationCompleted` → [VerifyPhoneNumberResult.AutoVerified]
         * - `onCodeSent` → [VerifyPhoneNumberResult.NeedsManualVerification]
         * - `onVerificationFailed` → terminates the flow with that exception
         * - `onCodeAutoRetrievalTimeOut` → completes the flow normally
         *
         * `onCodeAutoRetrievalTimeOut` fires only when the window expires without a prior
         * `onVerificationCompleted`, so the flow terminates on its own only on the SMS path.
         * Instant verification has no terminal callback: there the flow stays open until the
         * collector is cancelled. Callers that only want the first result should use `first()`.
         *
         * @param auth The [FirebaseAuth] instance to use for verification
         * @param phoneNumber The phone number to verify in E.164 format
         * @param multiFactorSession Optional [MultiFactorSession] for MFA enrollment. When provided,
         * Firebase verifies the phone number for enrolling as a second authentication factor
         * instead of primary sign-in. Pass null for standard phone authentication.
         * @param forceResendingToken Optional token from previous verification for resending
         *
         * @return a [Flow] of [VerifyPhoneNumberResult] emissions, one per Firebase callback
         */
        internal fun verifyPhoneNumberFlow(
            auth: FirebaseAuth,
            activity: Activity?,
            phoneNumber: String,
            multiFactorSession: MultiFactorSession? = null,
            forceResendingToken: PhoneAuthProvider.ForceResendingToken?,
            verifier: Verifier = DefaultVerifier(),
        ): Flow<VerifyPhoneNumberResult> {
            return verifier.verifyPhoneNumber(
                auth,
                activity,
                phoneNumber,
                timeout,
                forceResendingToken,
                multiFactorSession,
                isInstantVerificationEnabled
            )
        }

        /**
         * @suppress
         */
        internal interface Verifier {
            fun verifyPhoneNumber(
                auth: FirebaseAuth,
                activity: Activity?,
                phoneNumber: String,
                timeout: Long,
                forceResendingToken: PhoneAuthProvider.ForceResendingToken?,
                multiFactorSession: MultiFactorSession?,
                isInstantVerificationEnabled: Boolean,
            ): Flow<VerifyPhoneNumberResult>
        }

        /**
         * @suppress
         */
        internal class DefaultVerifier : Verifier {
            override fun verifyPhoneNumber(
                auth: FirebaseAuth,
                activity: Activity?,
                phoneNumber: String,
                timeout: Long,
                forceResendingToken: PhoneAuthProvider.ForceResendingToken?,
                multiFactorSession: MultiFactorSession?,
                isInstantVerificationEnabled: Boolean,
            ): Flow<VerifyPhoneNumberResult> = callbackFlow {
                val options = PhoneAuthOptions.newBuilder(auth)
                    .setPhoneNumber(phoneNumber)
                    .requireSmsValidation(!isInstantVerificationEnabled)
                    .setTimeout(timeout, TimeUnit.SECONDS)
                    .setCallbacks(object :
                        PhoneAuthProvider.OnVerificationStateChangedCallbacks() {
                        override fun onVerificationCompleted(credential: PhoneAuthCredential) {
                            trySend(VerifyPhoneNumberResult.AutoVerified(credential))
                        }

                        override fun onVerificationFailed(e: FirebaseException) {
                            close(e)
                        }

                        override fun onCodeSent(
                            verificationId: String,
                            token: PhoneAuthProvider.ForceResendingToken,
                        ) {
                            trySend(
                                VerifyPhoneNumberResult.NeedsManualVerification(
                                    verificationId,
                                    token
                                )
                            )
                        }

                        // Firebase's own terminal: nothing further can arrive for this request,
                        // so complete rather than leaving the collector waiting forever.
                        override fun onCodeAutoRetrievalTimeOut(verificationId: String) {
                            close()
                        }
                    })
                    .apply {
                        activity?.let {
                            setActivity(it)
                        }
                        forceResendingToken?.let {
                            setForceResendingToken(it)
                        }
                        multiFactorSession?.let {
                            setMultiFactorSession(it)
                        }
                    }
                    .build()
                PhoneAuthProvider.verifyPhoneNumber(options)
                // Firebase exposes no way to unregister these callbacks, so there is nothing to
                // tear down when the collector goes away.
                awaitClose { }
            }
        }

        /**
         * An interface to wrap the static `PhoneAuthProvider.getCredential` method to make it testable.
         * @suppress
         */
        internal interface CredentialProvider {
            fun getCredential(verificationId: String, smsCode: String): PhoneAuthCredential
        }

        /**
         * The default implementation of [CredentialProvider] that calls the static method.
         * @suppress
         */
        internal class DefaultCredentialProvider : CredentialProvider {
            override fun getCredential(
                verificationId: String,
                smsCode: String,
            ): PhoneAuthCredential {
                return PhoneAuthProvider.getCredential(verificationId, smsCode)
            }
        }

    }

    /**
     * Google Sign-In provider configuration.
     */
    class Google(
        /**
         * The list of scopes to request.
         */
        override val scopes: List<String>,

        /**
         * The OAuth 2.0 client ID for your server.
         */
        var serverClientId: String?,

        /**
         * Whether to filter by authorized accounts.
         * When true, only shows Google accounts that have previously authorized this app.
         * Defaults to true, with automatic fallback to false if no authorized accounts found.
         */
        val filterByAuthorizedAccounts: Boolean = true,

        /**
         * Whether to enable auto-select for single account scenarios.
         * When true, automatically selects the account if only one is available.
         * Defaults to false for better user control.
         */
        val autoSelectEnabled: Boolean = false,

        /**
         * A map of custom OAuth parameters.
         */
        override val customParameters: Map<String, String> = emptyMap(),
    ) : OAuth(
        providerId = Provider.GOOGLE.id,
        providerName = Provider.GOOGLE.providerName,
        scopes = scopes,
        customParameters = customParameters
    ) {
        internal fun validate(context: Context) {
            if (serverClientId == null) {
                Preconditions.checkConfigured(
                    context,
                    "Check your google-services plugin configuration, the" +
                            " default_web_client_id string wasn't populated.",
                    R.string.default_web_client_id
                )
                serverClientId = context.getString(R.string.default_web_client_id)
            } else {
                require(serverClientId!!.isNotBlank()) {
                    "Server client ID cannot be blank."
                }
            }

            val hasEmailScope = scopes.contains("email")
            if (!hasEmailScope) {
                Log.w(
                    "AuthProvider.Google",
                    "The scopes do not include 'email'. In most cases this is a mistake!"
                )
            }
        }

        /**
         * Result container for Google Sign-In credential flow.
         * @suppress
         */
        @RestrictTo(RestrictTo.Scope.LIBRARY_GROUP)
        data class GoogleSignInResult(
            val credential: AuthCredential,
            val idToken: String,
            val displayName: String?,
            val photoUrl: Uri?,
        )

        /**
         * An interface to wrap the Authorization API for requesting OAuth scopes.
         * @suppress
         */
        internal interface AuthorizationProvider {
            suspend fun authorize(context: Context, scopes: List<Scope>)

            /**
             * Asks the Authorization API, which does not go through the Credential Manager
             * provider, for a Google access token covering [scopes].
             */
            suspend fun requestAccessToken(context: Context, scopes: List<Scope>): AuthorizationOutcome

            /**
             * Reads the access token from the result of launching
             * [AuthorizationOutcome.NeedsResolution.pendingIntent]. Null when the user dismissed
             * that screen.
             */
            fun accessTokenFromResult(context: Context, data: Intent?): String?
        }

        /** What [AuthorizationProvider.requestAccessToken] came back with. */
        internal sealed interface AuthorizationOutcome {
            data class Authorized(val accessToken: String) : AuthorizationOutcome

            /** The user has to pick an account or consent first, on [pendingIntent]'s screen. */
            data class NeedsResolution(val pendingIntent: PendingIntent) : AuthorizationOutcome
        }

        /**
         * The default implementation of [AuthorizationProvider].
         * @suppress
         */
        internal class DefaultAuthorizationProvider : AuthorizationProvider {
            override suspend fun authorize(context: Context, scopes: List<Scope>) {
                val authorizationRequest = AuthorizationRequest.builder()
                    .setRequestedScopes(scopes)
                    .build()

                Identity.getAuthorizationClient(context)
                    .authorize(authorizationRequest)
                    .await()
            }

            override suspend fun requestAccessToken(
                context: Context,
                scopes: List<Scope>,
            ): AuthorizationOutcome {
                val request = AuthorizationRequest.builder()
                    .setRequestedScopes(scopes)
                    .build()
                val result = Identity.getAuthorizationClient(context).authorize(request).await()
                val pendingIntent = result.pendingIntent
                return if (pendingIntent != null) {
                    AuthorizationOutcome.NeedsResolution(pendingIntent)
                } else {
                    AuthorizationOutcome.Authorized(result.requireAccessToken())
                }
            }

            override fun accessTokenFromResult(context: Context, data: Intent?): String? {
                // Backing out of the screen delivers no intent at all.
                if (data == null) return null
                return try {
                    Identity.getAuthorizationClient(context)
                        .getAuthorizationResultFromIntent(data)
                        .requireAccessToken()
                } catch (e: ApiException) {
                    if (e.statusCode == CommonStatusCodes.CANCELED) null else throw e
                }
            }

            private fun AuthorizationResult.requireAccessToken(): String =
                accessToken ?: throw IllegalStateException("Google authorization returned no access token")
        }

        /**
         * An interface to wrap the Credential Manager flow for Google Sign-In.
         * @suppress
         */
        @RestrictTo(RestrictTo.Scope.LIBRARY_GROUP)
        interface CredentialManagerProvider {
            suspend fun getGoogleCredential(
                context: Context,
                credentialManager: CredentialManager,
                serverClientId: String,
                filterByAuthorizedAccounts: Boolean,
                autoSelectEnabled: Boolean,
            ): GoogleSignInResult

            suspend fun clearCredentialState(
                context: Context,
                credentialManager: CredentialManager,
            )
        }

        /**
         * The default implementation of [CredentialManagerProvider].
         * @suppress
         */
        @RestrictTo(RestrictTo.Scope.LIBRARY_GROUP)
        class DefaultCredentialManagerProvider : CredentialManagerProvider {
            override suspend fun getGoogleCredential(
                context: Context,
                credentialManager: CredentialManager,
                serverClientId: String,
                filterByAuthorizedAccounts: Boolean,
                autoSelectEnabled: Boolean,
            ): GoogleSignInResult {
                val googleIdOption = GetGoogleIdOption.Builder()
                    .setServerClientId(serverClientId)
                    .setFilterByAuthorizedAccounts(filterByAuthorizedAccounts)
                    .setAutoSelectEnabled(autoSelectEnabled)
                    .build()

                val request = GetCredentialRequest.Builder()
                    .addCredentialOption(googleIdOption)
                    .build()

                val result = credentialManager.getCredential(context, request)
                val googleIdTokenCredential =
                    GoogleIdTokenCredential.createFrom(result.credential.data)
                val credential =
                    GoogleAuthProvider.getCredential(googleIdTokenCredential.idToken, null)

                return GoogleSignInResult(
                    credential = credential,
                    idToken = googleIdTokenCredential.idToken,
                    displayName = googleIdTokenCredential.displayName,
                    photoUrl = googleIdTokenCredential.profilePictureUri,
                )
            }

            override suspend fun clearCredentialState(
                context: Context,
                credentialManager: CredentialManager,
            ) {
                credentialManager.clearCredentialState(ClearCredentialStateRequest())
            }
        }
    }

    /**
     * Facebook Login provider configuration.
     */
    class Facebook(
        /**
         * The list of scopes (permissions) to request. Defaults to email and public_profile.
         */
        override val scopes: List<String> = listOf("email", "public_profile"),

        /**
         * A map of custom OAuth parameters.
         */
        override val customParameters: Map<String, String> = emptyMap(),
    ) : OAuth(
        providerId = Provider.FACEBOOK.id,
        providerName = Provider.FACEBOOK.providerName,
        scopes = scopes,
        customParameters = customParameters
    ) {
        internal fun validate(context: Context) {
            if (!ProviderAvailability.IS_FACEBOOK_AVAILABLE) {
                throw RuntimeException(
                    "Facebook provider cannot be configured " +
                            "without dependency. Did you forget to add " +
                            "'com.facebook.android:facebook-login:VERSION' dependency?"
                )
            }

            Preconditions.checkConfigured(
                context,
                "Facebook provider unconfigured. Make sure to " +
                        "add a `facebook_application_id` string to your strings.xml",
                R.string.facebook_application_id
            )

            Preconditions.checkConfigured(
                context,
                "Facebook provider unconfigured. Make sure to " +
                        "add a `facebook_login_protocol_scheme` string to your strings.xml",
                R.string.facebook_login_protocol_scheme
            )

            Preconditions.checkConfigured(
                context,
                "Facebook provider unconfigured. Make sure to " +
                        "add a `facebook_client_token` string to your strings.xml",
                R.string.facebook_client_token
            )
        }

        /**
         * An interface to wrap Facebook LoginManager and credential operations to make them testable.
         * @suppress
         */
        @RestrictTo(RestrictTo.Scope.LIBRARY_GROUP)
        interface LoginManagerProvider {
            fun getCredential(token: String): AuthCredential
            fun logOut()
        }

        /**
         * The default implementation of [LoginManagerProvider].
         * @suppress
         */
        @RestrictTo(RestrictTo.Scope.LIBRARY_GROUP)
        class DefaultLoginManagerProvider : LoginManagerProvider {
            override fun getCredential(token: String): AuthCredential {
                return FacebookAuthProvider.getCredential(token)
            }

            override fun logOut() {
                com.facebook.login.LoginManager.getInstance().logOut()
            }
        }

        /**
         * Internal data class to hold Facebook profile information.
         */
        internal class FacebookProfileData(
            val displayName: String?,
            val email: String?,
            val photoUrl: Uri?,
        )

        /**
         * Fetches user profile data from Facebook Graph API.
         *
         * @param accessToken The Facebook access token
         * @return FacebookProfileData containing user's display name, email, and photo URL
         */
        internal suspend fun fetchFacebookProfile(accessToken: AccessToken): FacebookProfileData? {
            return suspendCancellableCoroutine { continuation ->
                val request =
                    com.facebook.GraphRequest.newMeRequest(accessToken) { jsonObject, response ->
                        try {
                            val error = response?.error
                            if (error != null) {
                                Log.e(
                                    "FirebaseAuthUI.signInWithFacebook",
                                    "Graph API error: ${error.errorMessage}"
                                )
                                continuation.resume(null)
                                return@newMeRequest
                            }

                            if (jsonObject == null) {
                                Log.e(
                                    "FirebaseAuthUI.signInWithFacebook",
                                    "Graph API returned null response"
                                )
                                continuation.resume(null)
                                return@newMeRequest
                            }

                            val name = jsonObject.optString("name")
                            val email = jsonObject.optString("email")

                            // Extract photo URL from picture object
                            val photoUrl = try {
                                jsonObject.optJSONObject("picture")
                                    ?.optJSONObject("data")
                                    ?.optString("url")
                                    ?.takeIf { it.isNotEmpty() }?.toUri()
                            } catch (e: Exception) {
                                Log.w(
                                    "FirebaseAuthUI.signInWithFacebook",
                                    "Error parsing photo URL",
                                    e
                                )
                                null
                            }

                            Log.d(
                                "FirebaseAuthUI.signInWithFacebook",
                                "Profile fetched: name=$name, email=$email, hasPhoto=${photoUrl != null}"
                            )

                            continuation.resume(
                                FacebookProfileData(
                                    displayName = name,
                                    email = email,
                                    photoUrl = photoUrl
                                )
                            )
                        } catch (e: Exception) {
                            Log.e(
                                "FirebaseAuthUI.signInWithFacebook",
                                "Error processing Graph API response",
                                e
                            )
                            continuation.resume(null)
                        }
                    }

                // Request specific fields: id, name, email, and picture
                val parameters = android.os.Bundle().apply {
                    putString("fields", "id,name,email,picture")
                }
                request.parameters = parameters
                request.executeAsync()
            }
        }
    }

    /**
     * Twitter/X authentication provider configuration.
     */
    class Twitter(
        /**
         * A map of custom OAuth parameters.
         */
        override val customParameters: Map<String, String>,
    ) : OAuth(
        providerId = Provider.TWITTER.id,
        providerName = Provider.TWITTER.providerName,
        customParameters = customParameters
    )

    /**
     * Github authentication provider configuration.
     */
    class Github(
        /**
         * The list of scopes to request. Defaults to user:email.
         */
        override val scopes: List<String> = listOf("user:email"),

        /**
         * A map of custom OAuth parameters.
         */
        override val customParameters: Map<String, String>,
    ) : OAuth(
        providerId = Provider.GITHUB.id,
        providerName = Provider.GITHUB.providerName,
        scopes = scopes,
        customParameters = customParameters
    )

    /**
     * Microsoft authentication provider configuration.
     */
    class Microsoft(
        /**
         * The list of scopes to request. Defaults to openid, profile, email.
         */
        override val scopes: List<String> = listOf("openid", "profile", "email"),

        /**
         * The tenant ID for Azure Active Directory.
         */
        val tenant: String?,

        /**
         * A map of custom OAuth parameters.
         */
        override val customParameters: Map<String, String>,
    ) : OAuth(
        providerId = Provider.MICROSOFT.id,
        providerName = Provider.MICROSOFT.providerName,
        scopes = scopes,
        customParameters = customParameters
    )

    /**
     * Yahoo authentication provider configuration.
     */
    class Yahoo(
        /**
         * The list of scopes to request. Defaults to openid, profile, email.
         */
        override val scopes: List<String> = listOf("openid", "profile", "email"),

        /**
         * A map of custom OAuth parameters.
         */
        override val customParameters: Map<String, String>,
    ) : OAuth(
        providerId = Provider.YAHOO.id,
        providerName = Provider.YAHOO.providerName,
        scopes = scopes,
        customParameters = customParameters
    )

    /**
     * Apple Sign-In provider configuration.
     */
    class Apple(
        /**
         * The list of scopes to request. Defaults to name and email.
         */
        override val scopes: List<String> = listOf("name", "email"),

        /**
         * The locale for the sign-in page.
         */
        val locale: String?,

        /**
         * A map of custom OAuth parameters.
         */
        override val customParameters: Map<String, String>,
    ) : OAuth(
        providerId = Provider.APPLE.id,
        providerName = Provider.APPLE.providerName,
        scopes = scopes,
        customParameters = customParameters
    )

    /**
     * Anonymous authentication provider. It has no configurable properties.
     */
    object Anonymous : AuthProvider(
        providerId = Provider.ANONYMOUS.id,
        providerName = Provider.ANONYMOUS.providerName
    ) {
        internal fun validate(providers: List<AuthProvider>) {
            if (providers.size == 1 && providers.first() is Anonymous) {
                throw IllegalStateException(
                    "Sign in as guest cannot be the only sign in method. " +
                            "In this case, sign the user in anonymously your self; no UI is needed."
                )
            }
        }
    }

    /**
     * A generic OAuth provider for any unsupported provider.
     */
    class GenericOAuth(
        /**
         * The provider name.
         */
        override val providerName: String,

        /**
         * The provider ID as configured in the Firebase console.
         */
        override val providerId: String,

        /**
         * The list of scopes to request.
         */
        override val scopes: List<String>,

        /**
         * A map of custom OAuth parameters.
         */
        override val customParameters: Map<String, String>,

        /**
         * The text to display on the provider button.
         */
        val buttonLabel: String,

        /**
         * An optional icon for the provider button.
         */
        val buttonIcon: AuthUIAsset?,

        /**
         * An optional background color for the provider button.
         */
        val buttonColor: Color?,

        /**
         * An optional content color for the provider button.
         */
        val contentColor: Color?,
    ) : OAuth(
        providerId = providerId,
        providerName = providerName,
        scopes = scopes,
        customParameters = customParameters
    ) {
        internal fun validate() {
            require(providerId.isNotBlank()) {
                "Provider ID cannot be null or empty"
            }

            require(buttonLabel.isNotBlank()) {
                "Button label cannot be null or empty"
            }
        }
    }

    companion object {
        internal fun canUpgradeAnonymous(config: AuthUIConfiguration, auth: FirebaseAuth): Boolean {
            val currentUser = auth.currentUser
            return config.isAnonymousUpgradeEnabled
                    // Same reason as canLinkCredential: an upgrade link is not a proof of
                    // identity, so it must never be stamped as a reauthentication.
                    && !config.isReauthenticationMode
                    && currentUser != null
                    && currentUser.isAnonymous
        }

        internal fun canLinkCredential(config: AuthUIConfiguration, auth: FirebaseAuth): Boolean {
            val currentUser = auth.currentUser
            return config.isCredentialLinkingEnabled
                    // Linking is not a proof of identity: diverting a reauthentication to
                    // linkWithCredential would yield an unstamped Success the guard must reject.
                    && !config.isReauthenticationMode
                    && currentUser != null
                    && !currentUser.isAnonymous
        }

        /**
         * Merges profile information (display name and photo URL) with the current user's profile.
         *
         * This method updates the user's profile only if the current profile is incomplete
         * (missing display name or photo URL). This prevents overwriting existing profile data.
         *
         * **Use case:**
         * After creating a new user account or linking credentials, update the profile with
         * information from the sign-up form or social provider.
         *
         * @param auth The [FirebaseAuth] instance
         * @param displayName The display name to set (if current is empty)
         * @param photoUri The photo URL to set (if current is null)
         *
         * **Note:** This operation always succeeds to minimize login interruptions.
         * Failures are logged but don't prevent sign-in completion.
         */
        internal suspend fun mergeProfile(
            auth: FirebaseAuth,
            displayName: String?,
            photoUri: Uri?,
        ) {
            try {
                val currentUser = auth.currentUser ?: return

                // Only update if current profile is incomplete
                val currentDisplayName = currentUser.displayName
                val currentPhotoUrl = currentUser.photoUrl

                if (!currentDisplayName.isNullOrEmpty() && currentPhotoUrl != null) {
                    // Profile is complete, no need to update
                    return
                }

                // Build profile update with provided values
                val nameToSet =
                    if (currentDisplayName.isNullOrEmpty()) displayName else currentDisplayName
                val photoToSet = currentPhotoUrl ?: photoUri

                if (nameToSet != null || photoToSet != null) {
                    val profileUpdates = UserProfileChangeRequest.Builder()
                        .setDisplayName(nameToSet)
                        .setPhotoUri(photoToSet)
                        .build()

                    currentUser.updateProfile(profileUpdates).await()
                }
            } catch (e: Exception) {
                // Log error but don't throw - profile update failure shouldn't prevent sign-in
                Log.e("AuthProvider.Email", "Error updating profile", e)
            }
        }
    }
}

/**
 * Filters this provider list to only those whose [AuthProvider.providerId] matches a provider
 * already linked to [user], as reported by [com.google.firebase.auth.FirebaseUser.providerData].
 *
 * Used by [com.firebase.ui.auth.FirebaseAuthUI.createReauthFlow] to restrict the reauthentication
 * UI to methods the user has actually registered.
 */
internal fun List<AuthProvider>.filterToLinkedProviders(
    user: com.google.firebase.auth.FirebaseUser,
): List<AuthProvider> {
    val linkedIds = user.providerData.map { it.providerId }.toSet()
    return filter { it.providerId in linkedIds }
}
