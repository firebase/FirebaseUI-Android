package com.firebase.ui.auth.configuration.auth_provider

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.util.Log
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.credentials.CredentialManager
import androidx.credentials.exceptions.GetCredentialCancellationException
import androidx.credentials.exceptions.NoCredentialException
import com.firebase.ui.auth.AuthFlowScope
import com.firebase.ui.auth.AuthException
import com.firebase.ui.auth.AuthState
import com.firebase.ui.auth.configuration.AuthUIConfiguration
import com.firebase.ui.auth.util.EmailLinkPersistenceManager
import com.firebase.ui.auth.util.SignInPreferenceManager
import com.google.android.gms.common.api.ApiException
import com.google.android.gms.common.api.CommonStatusCodes
import com.google.android.gms.common.api.Scope
import com.google.firebase.auth.AuthCredential
import com.google.firebase.auth.GoogleAuthProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

/**
 * Remembers a callback that runs [signInWithGoogle] in the composition's scope.
 *
 * The Authorization API fallback can need an account or consent screen. That screen is launched
 * through a remembered launcher, so its result still arrives, and [completeGoogleAuthorization]
 * still runs, if the activity is recreated while it is showing.
 */
@Composable
internal fun AuthFlowScope.rememberGoogleSignInHandler(
    context: Context,
    provider: AuthProvider.Google,
    onSignInFailure: (AuthException) -> Unit = {},
): () -> Unit {
    val coroutineScope = rememberCoroutineScope()
    // The launcher callback is registered once, so it must not close over stale parameters.
    val currentScope by rememberUpdatedState(this)
    val currentContext by rememberUpdatedState(context)
    val currentProvider by rememberUpdatedState(provider)
    val currentOnSignInFailure by rememberUpdatedState(onSignInFailure)

    fun launchReporting(block: suspend AuthFlowScope.() -> Unit) {
        coroutineScope.launch {
            val scope = currentScope
            try {
                scope.block()
            } catch (e: AuthException) {
                scope.emit(AuthState.Error(e))
                if (e !is AuthException.AuthCancelledException) currentOnSignInFailure(e)
            } catch (e: Exception) {
                val authException = AuthException.from(e, scope.config.stringProvider)
                scope.emit(AuthState.Error(authException))
                if (authException !is AuthException.AuthCancelledException) currentOnSignInFailure(authException)
            }
        }
    }

    // Absent only when the host is not a ComponentActivity; the fallback then reports that
    // Google sign-in is unavailable rather than crashing every Google sign-in at composition.
    val authorizationLauncher = if (LocalActivityResultRegistryOwner.current != null) {
        rememberLauncherForActivityResult(
            ActivityResultContracts.StartIntentSenderForResult()
        ) { result ->
            launchReporting {
                completeGoogleAuthorization(currentContext, currentProvider, result.data)
            }
        }
    } else {
        null
    }

    return {
        launchReporting {
            signInWithGoogle(
                context = currentContext,
                provider = currentProvider,
                launchAuthorization = authorizationLauncher?.let { launcher ->
                    { pendingIntent ->
                        launcher.launch(IntentSenderRequest.Builder(pendingIntent.intentSender).build())
                    }
                },
            )
        }
    }
}

/**
 * Signs in with Google through Credential Manager.
 *
 * Requests OAuth authorization first when [AuthProvider.Google.scopes] is non-empty, then hands
 * the credential to [signInAndLinkWithCredential], which owns anonymous upgrade and collision
 * handling.
 *
 * When Credential Manager returns no credential, which also happens when its Google ID provider
 * is unavailable on the device, falls back to the Authorization API. If that needs the user to
 * pick an account or consent, it hands the screen to [launchAuthorization] and returns with the
 * flow still loading; [completeGoogleAuthorization] finishes it from the screen's result.
 *
 * Dismissing the Credential Manager sheet is not an error: it emits [AuthState.Cancelled] and
 * returns normally rather than throwing, so the flow stays open on the method picker.
 */
internal suspend fun AuthFlowScope.signInWithGoogle(
    context: Context,
    provider: AuthProvider.Google,
    authorizationProvider: AuthProvider.Google.AuthorizationProvider = AuthProvider.Google.DefaultAuthorizationProvider(),
    credentialManagerProvider: AuthProvider.Google.CredentialManagerProvider = AuthProvider.Google.DefaultCredentialManagerProvider(),
    launchAuthorization: ((PendingIntent) -> Unit)? = null,
) = googleSignIn(context, provider) {
    emit(AuthState.Loading(config.stringProvider.loadingSigningInWithGoogle))

    // Request OAuth scopes if specified (before sign-in)
    if (provider.scopes.isNotEmpty()) {
        try {
            val requestedScopes = provider.scopes.map { Scope(it) }
            authorizationProvider.authorize(context, requestedScopes)
        } catch (e: Exception) {
            // Continue with sign-in even if scope authorization fails
            val authException = AuthException.from(e, config.stringProvider)
            emit(AuthState.Error(authException))
        }
    }

    // Try with configured filterByAuthorizedAccounts setting
    // If default (true), fallback to false if no authorized accounts found
    // See: https://developer.android.com/identity/sign-in/credential-manager-siwg#siwg-button
    val credentialManager = this.credentialManagerProvider ?: credentialManagerProvider
    suspend fun googleCredential(filterByAuthorizedAccounts: Boolean) =
        credentialManager.getGoogleCredential(
            context = context,
            credentialManager = CredentialManager.create(context),
            serverClientId = provider.serverClientId!!,
            filterByAuthorizedAccounts = filterByAuthorizedAccounts,
            autoSelectEnabled = provider.autoSelectEnabled
        )

    val result = try {
        if (provider.filterByAuthorizedAccounts) {
            try {
                googleCredential(filterByAuthorizedAccounts = true)
            } catch (e: NoCredentialException) {
                // No authorized accounts found, try again with all accounts for sign-up flow
                Log.d("GoogleAuthProvider", "No authorized accounts found, showing all Google accounts for sign-up")
                googleCredential(filterByAuthorizedAccounts = false)
            }
        } else {
            googleCredential(filterByAuthorizedAccounts = false)
        }
    } catch (e: NoCredentialException) {
        // Credential Manager reports "no account on device", a developer-side misconfiguration
        // and an unavailable Google ID provider identically, so log the possible causes for
        // debugging and try the Authorization API below.
        Log.w(
            "GoogleAuthProvider",
            "No credential returned from Credential Manager. Possible causes: (1) no Google " +
                "account on this device, (2) no Android OAuth client / SHA-1 " +
                "registered for this app's package + signing certificate in the " +
                "Firebase console, or (3) the Credential Manager Google ID " +
                "provider is unavailable on this device. Falling back to the " +
                "Authorization API.",
            e
        )
        null
    }
    if (result != null) {
        return@googleSignIn GoogleTokens(
            credential = result.credential,
            idToken = result.idToken,
            accessToken = null,
            displayName = result.displayName,
            photoUrl = result.photoUrl,
        )
    }

    // The Authorization API does not go through the Credential Manager provider, so it still
    // works on devices where that provider is missing or disabled.
    val scopes = (BASIC_PROFILE_SCOPES + provider.scopes).distinct().map { Scope(it) }
    val outcome = authorizationFallback { authorizationProvider.requestAccessToken(context, scopes) }
    when (outcome) {
        is AuthProvider.Google.AuthorizationOutcome.Authorized -> accessTokenCredential(outcome.accessToken)
        is AuthProvider.Google.AuthorizationOutcome.NeedsResolution -> {
            authorizationFallback {
                checkNotNull(launchAuthorization) {
                    "No activity result launcher for the Google authorization screen"
                }.invoke(outcome.pendingIntent)
            }
            null
        }
    }
}

/**
 * Finishes the sign-in [signInWithGoogle] started, from the result of the Authorization API's
 * account or consent screen. Dismissing that screen emits [AuthState.Cancelled], the same as
 * dismissing the Credential Manager sheet.
 */
internal suspend fun AuthFlowScope.completeGoogleAuthorization(
    context: Context,
    provider: AuthProvider.Google,
    data: Intent?,
    authorizationProvider: AuthProvider.Google.AuthorizationProvider = AuthProvider.Google.DefaultAuthorizationProvider(),
) = googleSignIn(context, provider) {
    emit(AuthState.Loading(config.stringProvider.loadingSigningInWithGoogle))
    val accessToken = authorizationFallback {
        authorizationProvider.accessTokenFromResult(context, data)
    }
    if (accessToken == null) {
        emit(AuthState.Cancelled)
        null
    } else {
        accessTokenCredential(accessToken)
    }
}

private val BASIC_PROFILE_SCOPES = listOf("openid", "email", "profile")

private class GoogleTokens(
    val credential: AuthCredential,
    val idToken: String?,
    val accessToken: String?,
    val displayName: String?,
    val photoUrl: Uri?,
)

/** The Authorization API returns no ID token and no profile, only the access token. */
private fun accessTokenCredential(accessToken: String) = GoogleTokens(
    credential = GoogleAuthProvider.getCredential(null, accessToken),
    idToken = null,
    accessToken = accessToken,
    displayName = null,
    photoUrl = null,
)

/**
 * Runs an Authorization API step of the fallback. Its failures are logged here because the
 * message shown to the user deliberately says nothing about the cause.
 */
private inline fun <T> AuthFlowScope.authorizationFallback(block: () -> T): T = try {
    block()
} catch (e: CancellationException) {
    throw e
} catch (e: Exception) {
    Log.w("GoogleAuthProvider", "Authorization API fallback failed", e)
    throw if (e is ApiException && e.statusCode == CommonStatusCodes.NETWORK_ERROR) {
        AuthException.NetworkException(config.stringProvider.networkErrorRecoveryMessage, e)
    } else {
        AuthException.UnknownException("Google sign-in isn't available on this device.", e)
    }
}

/**
 * Signs in with the tokens [obtainTokens] returns and records the outcome. A null return means
 * there is nothing to sign in with yet, or any more, and the caller has already emitted the state
 * that says so.
 */
private suspend fun AuthFlowScope.googleSignIn(
    context: Context,
    provider: AuthProvider.Google,
    obtainTokens: suspend () -> GoogleTokens?,
) {
    var tokens: GoogleTokens? = null
    try {
        tokens = obtainTokens() ?: return

        signInAndLinkWithCredential(
            credential = tokens.credential,
            provider = provider,
            displayName = tokens.displayName,
            photoUrl = tokens.photoUrl,
        )

        // Save sign-in preference for "Continue as..." feature
        try {
            val user = auth.currentUser
            val identifier = user?.email
            if (identifier != null) {
                SignInPreferenceManager.saveLastSignIn(
                    context = context,
                    providerId = provider.providerId,
                    identifier = identifier
                )
                Log.d("GoogleAuthProvider", "Sign-in preference saved for: $identifier")
            }
        } catch (e: Exception) {
            // Failed to save preference - log but don't break auth flow
            android.util.Log.w("GoogleAuthProvider", "Failed to save sign-in preference", e)
        }
    } catch (e: AuthException.AccountLinkingRequiredException) {
        // Account collision occurred - save the Google credential for linking after email link
        // sign-in. This happens when a user tries to sign in with Google but an email link
        // account exists.
        EmailLinkPersistenceManager.default.saveCredentialForLinking(
            context = context,
            providerType = provider.providerId,
            idToken = tokens?.idToken,
            accessToken = tokens?.accessToken
        )

        // Re-throw to let UI handle the account linking flow
        emit(AuthState.Error(e))
        throw e
    } catch (e: GetCredentialCancellationException) {
        // User dismissed the Credential Manager sheet - this is a normal user action,
        // not an error, so it goes to AuthState.Cancelled instead of AuthState.Error.
        // Swallow (don't rethrow) so rememberGoogleSignInHandler's catch block doesn't
        // overwrite this state with AuthState.Error.
        emit(AuthState.Cancelled)

    } catch (e: CancellationException) {
        val cancelledException = AuthException.AuthCancelledException(
            message = "Sign in with google was cancelled",
            cause = e
        )
        emit(AuthState.Error(cancelledException))
        throw cancelledException

    } catch (e: AuthException) {
        emit(AuthState.Error(e))
        throw e

    } catch (e: Exception) {
        val authException = AuthException.from(e, config.stringProvider)
        emit(AuthState.Error(authException))
        throw authException
    }
}

/**
 * Signs out from Google and clears credential state.
 *
 * This function clears the cached Google credentials, ensuring that the account picker
 * will be shown on the next sign-in attempt instead of automatically signing in with
 * the previously used account.
 *
 * **When to call:**
 * - After user explicitly signs out
 * - Before allowing user to select a different Google account
 * - When switching between accounts
 *
 * **Note:** This does not sign out from Firebase Auth itself. Call [com.firebase.ui.auth.FirebaseAuthUI.signOut]
 * separately if you need to sign out from Firebase.
 *
 * Callers are responsible for deciding whether Google is involved at all — this function does not
 * check the signed-in user, and [com.firebase.ui.auth.FirebaseAuthUI.signOut] has already cleared
 * it by the time it calls here.
 *
 * @param context Android context for Credential Manager
 */
internal suspend fun signOutFromGoogle(
    context: Context,
    credentialManagerProvider: AuthProvider.Google.CredentialManagerProvider = AuthProvider.Google.DefaultCredentialManagerProvider(),
) {
    try {
        credentialManagerProvider.clearCredentialState(
            context = context,
            credentialManager = CredentialManager.create(context)
        )
    } catch (e: CancellationException) {
        // Must not be swallowed: this suspends, so cancellation has to reach the caller for
        // FirebaseAuthUI.signOut to report it rather than emitting Idle for a half-done sign-out.
        throw e
    } catch (e: Exception) {
        Log.e("GoogleAuthProvider", "Error during Google sign out", e)
    }
}