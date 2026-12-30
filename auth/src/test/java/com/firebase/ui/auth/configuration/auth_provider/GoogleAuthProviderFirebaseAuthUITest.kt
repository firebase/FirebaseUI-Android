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

import com.firebase.ui.auth.flowScope
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.core.net.toUri
import androidx.credentials.CredentialManager
import androidx.credentials.exceptions.GetCredentialCancellationException
import androidx.credentials.exceptions.NoCredentialException
import androidx.test.core.app.ApplicationProvider
import com.firebase.ui.auth.AuthException
import com.firebase.ui.auth.AuthState
import com.firebase.ui.auth.FirebaseAuthUI
import com.firebase.ui.auth.configuration.authUIConfiguration
import com.firebase.ui.auth.configuration.string_provider.AuthUIStringProvider
import com.firebase.ui.auth.configuration.string_provider.DefaultAuthUIStringProvider
import com.firebase.ui.auth.recordingScope
import com.google.android.gms.common.api.ApiException
import com.google.android.gms.common.api.CommonStatusCodes
import com.google.android.gms.common.api.Scope
import com.google.android.gms.common.api.Status
import com.google.android.gms.tasks.TaskCompletionSource
import com.google.common.truth.Truth.assertThat
import com.google.firebase.FirebaseApp
import com.google.firebase.FirebaseOptions
import com.google.firebase.auth.AuthCredential
import com.google.firebase.auth.AuthResult
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.auth.FirebaseAuthInvalidCredentialsException
import com.google.firebase.auth.FirebaseUser
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mock
import org.mockito.Mockito.mock
import org.mockito.Mockito.never
import org.mockito.Mockito.verify
import org.mockito.Mockito.`when`
import org.mockito.MockitoAnnotations
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.eq
import org.mockito.kotlin.whenever
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog

/**
 * Comprehensive unit tests for Google Sign-In provider methods in FirebaseAuthUI.
 *
 * Tests cover:
 * - signInWithGoogle with and without OAuth scopes
 * - Authorization flow testing
 * - Credential Manager flow testing
 * - Error handling for various scenarios
 * - Anonymous account upgrade
 *
 * @suppress Internal test class
 */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE)
class GoogleAuthProviderFirebaseAuthUITest {

    @get:Rule
    val composeTestRule = createComposeRule()

    @Mock
    private lateinit var mockFirebaseAuth: FirebaseAuth

    @Mock
    private lateinit var mockAuthorizationProvider: AuthProvider.Google.AuthorizationProvider

    @Mock
    private lateinit var mockCredentialManagerProvider: AuthProvider.Google.CredentialManagerProvider

    private lateinit var firebaseApp: FirebaseApp
    private lateinit var applicationContext: Context

    @Before
    fun setUp() {
        MockitoAnnotations.openMocks(this)

        FirebaseAuthUI.clearInstanceCache()

        applicationContext = ApplicationProvider.getApplicationContext()

        FirebaseApp.getApps(applicationContext).forEach { app ->
            app.delete()
        }

        firebaseApp = FirebaseApp.initializeApp(
            applicationContext,
            FirebaseOptions.Builder()
                .setApiKey("fake-api-key")
                .setApplicationId("fake-app-id")
                .setProjectId("fake-project-id")
                .build()
        )
    }

    @After
    fun tearDown() {
        FirebaseAuthUI.clearInstanceCache()
        try {
            firebaseApp.delete()
        } catch (_: Exception) {
            // Ignore if already deleted
        }
    }

    // =============================================================================================
    // signInWithGoogle - Success Cases
    // =============================================================================================

    @Test
    fun `Sign in with Google without scopes should succeed`() = runTest {
        val mockCredential = mock(AuthCredential::class.java)
        val mockUser = mock(FirebaseUser::class.java)
        val mockAuthResult = mock(AuthResult::class.java)
        `when`(mockAuthResult.user).thenReturn(mockUser)

        val googleSignInResult = AuthProvider.Google.GoogleSignInResult(
            credential = mockCredential,
            idToken = "test-id-token",
            displayName = "Test User",
            photoUrl = "https://example.com/photo.jpg".toUri()
        )

        `when`(
            mockCredentialManagerProvider.getGoogleCredential(
                context = eq(applicationContext),
                credentialManager = any<CredentialManager>(),
                serverClientId = eq("test-client-id"),
                filterByAuthorizedAccounts = eq(true),
                autoSelectEnabled = eq(false)
            )
        ).thenReturn(googleSignInResult)

        val taskCompletionSource = TaskCompletionSource<AuthResult>()
        taskCompletionSource.setResult(mockAuthResult)
        `when`(mockFirebaseAuth.signInWithCredential(mockCredential))
            .thenReturn(taskCompletionSource.task)
        `when`(mockFirebaseAuth.currentUser).thenReturn(null)

        val instance = FirebaseAuthUI.create(firebaseApp, mockFirebaseAuth)
        val googleProvider = AuthProvider.Google(
            serverClientId = "test-client-id",
            scopes = emptyList()
        )
        val config = authUIConfiguration {
            context = applicationContext
            providers {
                provider(googleProvider)
            }
        }

        instance.flowScope(config).signInWithGoogle(
            context = applicationContext,
            provider = googleProvider,
            authorizationProvider = mockAuthorizationProvider,
            credentialManagerProvider = mockCredentialManagerProvider
        )

        // Verify authorization was NOT called (no scopes)
        verify(mockAuthorizationProvider, never()).authorize(any(), any())

        // Verify credential manager was called
        verify(mockCredentialManagerProvider).getGoogleCredential(
            context = eq(applicationContext),
            credentialManager = any<CredentialManager>(),
            serverClientId = eq("test-client-id"),
            filterByAuthorizedAccounts = eq(true),
            autoSelectEnabled = eq(false)
        )

        // Verify Firebase sign-in was called
        verify(mockFirebaseAuth).signInWithCredential(mockCredential)

        // Verify state is Success (with the real AuthResult) after sign-in
        val finalState = instance.authStateFlow().first { it !is AuthState.Loading }
        assertThat(finalState).isEqualTo(AuthState.Success(result = mockAuthResult, user = mockUser, isNewUser = false))
    }

    @Test
    fun `Sign in with Google with scopes should request authorization first`() = runTest {
        val mockCredential = mock(AuthCredential::class.java)
        val mockUser = mock(FirebaseUser::class.java)
        val mockAuthResult = mock(AuthResult::class.java)
        `when`(mockAuthResult.user).thenReturn(mockUser)

        val googleSignInResult = AuthProvider.Google.GoogleSignInResult(
            credential = mockCredential,
            idToken = "test-id-token",
            displayName = "Test User",
            photoUrl = "https://example.com/photo.jpg".toUri()
        )

        `when`(
            mockCredentialManagerProvider.getGoogleCredential(
                context = eq(applicationContext),
                credentialManager = any<CredentialManager>(),
                serverClientId = eq("test-client-id"),
                filterByAuthorizedAccounts = eq(true),
                autoSelectEnabled = eq(false)
            )
        ).thenReturn(googleSignInResult)

        val taskCompletionSource = TaskCompletionSource<AuthResult>()
        taskCompletionSource.setResult(mockAuthResult)
        `when`(mockFirebaseAuth.signInWithCredential(mockCredential))
            .thenReturn(taskCompletionSource.task)
        `when`(mockFirebaseAuth.currentUser).thenReturn(null)

        val instance = FirebaseAuthUI.create(firebaseApp, mockFirebaseAuth)
        val googleProvider = AuthProvider.Google(
            serverClientId = "test-client-id",
            scopes = listOf("https://www.googleapis.com/auth/drive.readonly")
        )
        val config = authUIConfiguration {
            context = applicationContext
            providers {
                provider(googleProvider)
            }
        }

        instance.flowScope(config).signInWithGoogle(
            context = applicationContext,
            provider = googleProvider,
            authorizationProvider = mockAuthorizationProvider,
            credentialManagerProvider = mockCredentialManagerProvider
        )

        // Verify authorization was called with correct scopes
        val scopesCaptor = argumentCaptor<List<Scope>>()
        verify(mockAuthorizationProvider).authorize(
            eq(applicationContext),
            scopesCaptor.capture()
        )
        assertThat(scopesCaptor.firstValue).hasSize(1)
        assertThat(scopesCaptor.firstValue[0].scopeUri).isEqualTo("https://www.googleapis.com/auth/drive.readonly")

        // Verify credential manager was called after authorization
        verify(mockCredentialManagerProvider).getGoogleCredential(
            context = eq(applicationContext),
            credentialManager = any<CredentialManager>(),
            serverClientId = eq("test-client-id"),
            filterByAuthorizedAccounts = eq(true),
            autoSelectEnabled = eq(false)
        )

        // Verify Firebase sign-in was called
        verify(mockFirebaseAuth).signInWithCredential(mockCredential)
    }

    @Test
    fun `Sign in with Google should pass displayName and photoUrl to linking`() = runTest {
        val mockCredential = mock(AuthCredential::class.java)
        val mockUser = mock(FirebaseUser::class.java)
        val mockAuthResult = mock(AuthResult::class.java)
        `when`(mockAuthResult.user).thenReturn(mockUser)

        val expectedDisplayName = "John Doe"
        val expectedPhotoUrl = "https://example.com/john.jpg".toUri()

        val googleSignInResult = AuthProvider.Google.GoogleSignInResult(
            credential = mockCredential,
            idToken = "test-id-token",
            displayName = expectedDisplayName,
            photoUrl = expectedPhotoUrl
        )

        `when`(
            mockCredentialManagerProvider.getGoogleCredential(
                context = eq(applicationContext),
                credentialManager = any<CredentialManager>(),
                serverClientId = eq("test-client-id"),
                filterByAuthorizedAccounts = eq(true),
                autoSelectEnabled = eq(false)
            )
        ).thenReturn(googleSignInResult)

        val taskCompletionSource = TaskCompletionSource<AuthResult>()
        taskCompletionSource.setResult(mockAuthResult)
        `when`(mockFirebaseAuth.signInWithCredential(mockCredential))
            .thenReturn(taskCompletionSource.task)
        `when`(mockFirebaseAuth.currentUser).thenReturn(null)

        val instance = FirebaseAuthUI.create(firebaseApp, mockFirebaseAuth)
        val googleProvider = AuthProvider.Google(
            serverClientId = "test-client-id",
            scopes = emptyList()
        )
        val config = authUIConfiguration {
            context = applicationContext
            providers {
                provider(googleProvider)
            }
        }

        instance.flowScope(config).signInWithGoogle(
            context = applicationContext,
            provider = googleProvider,
            authorizationProvider = mockAuthorizationProvider,
            credentialManagerProvider = mockCredentialManagerProvider
        )

        // Note: Testing the actual values passed would require mocking signInAndLinkWithCredential
        // which is an internal function. This test verifies the flow completes successfully
        // with the displayName and photoUrl available in GoogleSignInResult.
        verify(mockFirebaseAuth).signInWithCredential(mockCredential)
    }

    // =============================================================================================
    // signInWithGoogle - Error Handling
    // =============================================================================================

    @Test
    fun `Sign in with Google when authorization fails should update state to error but continue`() = runTest {
        val authorizationException = RuntimeException("Authorization failed")
        `when`(
            mockAuthorizationProvider.authorize(
                eq(applicationContext),
                any()
            )
        ).thenThrow(authorizationException)

        val mockCredential = mock(AuthCredential::class.java)
        val mockUser = mock(FirebaseUser::class.java)
        val mockAuthResult = mock(AuthResult::class.java)
        `when`(mockAuthResult.user).thenReturn(mockUser)

        val googleSignInResult = AuthProvider.Google.GoogleSignInResult(
            credential = mockCredential,
            idToken = "test-id-token",
            displayName = "Test User",
            photoUrl = null
        )

        `when`(
            mockCredentialManagerProvider.getGoogleCredential(
                context = eq(applicationContext),
                credentialManager = any<CredentialManager>(),
                serverClientId = eq("test-client-id"),
                filterByAuthorizedAccounts = eq(true),
                autoSelectEnabled = eq(false)
            )
        ).thenReturn(googleSignInResult)

        val taskCompletionSource = TaskCompletionSource<AuthResult>()
        taskCompletionSource.setResult(mockAuthResult)
        `when`(mockFirebaseAuth.signInWithCredential(mockCredential))
            .thenReturn(taskCompletionSource.task)
        `when`(mockFirebaseAuth.currentUser).thenReturn(null)

        val instance = FirebaseAuthUI.create(firebaseApp, mockFirebaseAuth)
        val googleProvider = AuthProvider.Google(
            serverClientId = "test-client-id",
            scopes = listOf("https://www.googleapis.com/auth/drive")
        )
        val config = authUIConfiguration {
            context = applicationContext
            providers {
                provider(googleProvider)
            }
        }

        instance.flowScope(config).signInWithGoogle(
            context = applicationContext,
            provider = googleProvider,
            authorizationProvider = mockAuthorizationProvider,
            credentialManagerProvider = mockCredentialManagerProvider
        )

        // Verify authorization was attempted
        verify(mockAuthorizationProvider).authorize(eq(applicationContext), any())

        // Verify sign-in continued despite authorization failure
        verify(mockCredentialManagerProvider).getGoogleCredential(
            context = eq(applicationContext),
            credentialManager = any<CredentialManager>(),
            serverClientId = eq("test-client-id"),
            filterByAuthorizedAccounts = eq(true),
            autoSelectEnabled = eq(false)
        )
        verify(mockFirebaseAuth).signInWithCredential(mockCredential)
    }

    @Test
    fun `Sign in with Google when credential manager fails should throw AuthException`() = runTest {
        val credentialException = RuntimeException("No credentials available")
        `when`(
            mockCredentialManagerProvider.getGoogleCredential(
                context = eq(applicationContext),
                credentialManager = any<CredentialManager>(),
                serverClientId = eq("test-client-id"),
                filterByAuthorizedAccounts = eq(true),
                autoSelectEnabled = eq(false)
            )
        ).thenThrow(credentialException)

        val instance = FirebaseAuthUI.create(firebaseApp, mockFirebaseAuth)
        val googleProvider = AuthProvider.Google(
            serverClientId = "test-client-id",
            scopes = emptyList()
        )
        val config = authUIConfiguration {
            context = applicationContext
            providers {
                provider(googleProvider)
            }
        }

        try {
            instance.flowScope(config).signInWithGoogle(
                context = applicationContext,
                provider = googleProvider,
                authorizationProvider = mockAuthorizationProvider,
                credentialManagerProvider = mockCredentialManagerProvider
            )
            throw AssertionError("Expected exception to be thrown")
        } catch (e: AuthException) {
            assertThat(e).isInstanceOf(AuthException.UnknownException::class.java)
        }

        // Verify state is Error
        val finalState = instance.authStateFlow().first()
        assertThat(finalState).isInstanceOf(AuthState.Error::class.java)
        val errorState = finalState as AuthState.Error
        assertThat(errorState.exception).isInstanceOf(AuthException.UnknownException::class.java)
    }

    @Test
    fun `Sign in with Google when Credential Manager and the Authorization API both fail logs diagnostic warning`() = runTest {
        ShadowLog.clear()
        val noCredentialException = NoCredentialException("No credential available")

        `when`(
            mockCredentialManagerProvider.getGoogleCredential(
                context = eq(applicationContext),
                credentialManager = any<CredentialManager>(),
                serverClientId = eq("test-client-id"),
                filterByAuthorizedAccounts = eq(true),
                autoSelectEnabled = eq(false)
            )
        ).thenAnswer { throw noCredentialException }

        `when`(
            mockCredentialManagerProvider.getGoogleCredential(
                context = eq(applicationContext),
                credentialManager = any<CredentialManager>(),
                serverClientId = eq("test-client-id"),
                filterByAuthorizedAccounts = eq(false),
                autoSelectEnabled = eq(false)
            )
        ).thenAnswer { throw noCredentialException }
        whenever(mockAuthorizationProvider.requestAccessToken(any(), any()))
            .thenAnswer { throw IllegalStateException("Authorization API unavailable") }

        val instance = FirebaseAuthUI.create(firebaseApp, mockFirebaseAuth)
        val googleProvider = AuthProvider.Google(
            serverClientId = "test-client-id",
            scopes = emptyList()
        )
        val config = authUIConfiguration {
            context = applicationContext
            providers {
                provider(googleProvider)
            }
        }

        try {
            instance.flowScope(config).signInWithGoogle(
                context = applicationContext,
                provider = googleProvider,
                authorizationProvider = mockAuthorizationProvider,
                credentialManagerProvider = mockCredentialManagerProvider
            )
            throw AssertionError("Expected exception to be thrown")
        } catch (e: AuthException) {
            // User-facing message stays generic - never mentions Firebase Console/SHA-1,
            // and does not claim the device has no account, which this path cannot know
            assertThat(e).isInstanceOf(AuthException.UnknownException::class.java)
            assertThat(e.message).contains("Google sign-in isn't available")
        }

        // Diagnostic detail goes to Logcat only, for developers
        val diagnosticLog = ShadowLog.getLogs().firstOrNull {
            it.type == Log.WARN && it.tag == "GoogleAuthProvider" && it.msg.contains("SHA-1")
        }
        assertThat(diagnosticLog).isNotNull()
        // The fallback's own failure is logged too: the user-facing message hides the cause
        val fallbackLog = ShadowLog.getLogs().firstOrNull {
            it.type == Log.WARN && it.tag == "GoogleAuthProvider" &&
                it.msg.contains("Authorization API fallback failed")
        }
        assertThat(fallbackLog?.throwable).isInstanceOf(IllegalStateException::class.java)
    }

    // =============================================================================================
    // signInWithGoogle - Authorization API fallback
    // =============================================================================================

    private suspend fun stubNoCredentialFromCredentialManager() {
        whenever(
            mockCredentialManagerProvider.getGoogleCredential(
                context = any(),
                credentialManager = any<CredentialManager>(),
                serverClientId = any(),
                filterByAuthorizedAccounts = any(),
                autoSelectEnabled = any()
            )
        ).thenAnswer { throw NoCredentialException("No credentials available") }
    }

    private fun stubFirebaseSignInSucceeds() {
        val mockAuthResult = mock(AuthResult::class.java)
        `when`(mockAuthResult.user).thenReturn(mock(FirebaseUser::class.java))
        val taskCompletionSource = TaskCompletionSource<AuthResult>()
        taskCompletionSource.setResult(mockAuthResult)
        whenever(mockFirebaseAuth.signInWithCredential(any()))
            .thenReturn(taskCompletionSource.task)
        `when`(mockFirebaseAuth.currentUser).thenReturn(null)
    }

    private fun googleFlow(
        googleProvider: AuthProvider.Google = AuthProvider.Google(
            serverClientId = "test-client-id",
            scopes = emptyList()
        ),
    ): Triple<FirebaseAuthUI, com.firebase.ui.auth.AuthFlowScope, AuthProvider.Google> {
        val instance = FirebaseAuthUI.create(firebaseApp, mockFirebaseAuth)
        val config = authUIConfiguration {
            context = applicationContext
            providers {
                provider(googleProvider)
            }
        }
        return Triple(instance, instance.flowScope(config), googleProvider)
    }

    /** The credential's tokens have no public accessor, so look for the token in its fields. */
    private fun AuthCredential.carries(token: String): Boolean =
        javaClass.declaredFields.any { field ->
            field.isAccessible = true
            field.get(this) == token
        }

    @Test
    fun `Sign in with Google falls back to the Authorization API when Credential Manager returns no credential`() = runTest {
        stubNoCredentialFromCredentialManager()
        whenever(mockAuthorizationProvider.requestAccessToken(any(), any()))
            .thenReturn(AuthProvider.Google.AuthorizationOutcome.Authorized("test-access-token"))
        stubFirebaseSignInSucceeds()
        val (_, flow, googleProvider) = googleFlow(
            AuthProvider.Google(
                serverClientId = "test-client-id",
                scopes = listOf("https://www.googleapis.com/auth/drive.file")
            )
        )

        flow.signInWithGoogle(
            context = applicationContext,
            provider = googleProvider,
            authorizationProvider = mockAuthorizationProvider,
            credentialManagerProvider = mockCredentialManagerProvider
        )

        val credential = argumentCaptor<AuthCredential>()
        verify(mockFirebaseAuth).signInWithCredential(credential.capture())
        assertThat(credential.firstValue.provider).isEqualTo("google.com")
        assertThat(credential.firstValue.carries("test-access-token")).isTrue()
        assertThat(credential.firstValue.carries("some-other-token")).isFalse()

        // Basic profile scopes sign the user in; the configured ones ride along
        val scopes = argumentCaptor<List<Scope>>()
        verify(mockAuthorizationProvider).requestAccessToken(any(), scopes.capture())
        assertThat(scopes.firstValue.map { it.scopeUri }).containsExactly(
            "openid", "email", "profile", "https://www.googleapis.com/auth/drive.file"
        )
    }

    @Test
    fun `Sign in with Google hands the Authorization API screen to the launcher and stays loading`() = runTest {
        stubNoCredentialFromCredentialManager()
        val pendingIntent = PendingIntent.getActivity(
            applicationContext, 0, Intent(), PendingIntent.FLAG_IMMUTABLE
        )
        whenever(mockAuthorizationProvider.requestAccessToken(any(), any()))
            .thenReturn(AuthProvider.Google.AuthorizationOutcome.NeedsResolution(pendingIntent))
        val (instance, flow, googleProvider) = googleFlow()
        val launched = mutableListOf<PendingIntent>()

        flow.signInWithGoogle(
            context = applicationContext,
            provider = googleProvider,
            authorizationProvider = mockAuthorizationProvider,
            credentialManagerProvider = mockCredentialManagerProvider,
            launchAuthorization = { launched += it }
        )

        assertThat(launched).containsExactly(pendingIntent)
        assertThat(instance.authStateFlow().first()).isInstanceOf(AuthState.Loading::class.java)
        verify(mockFirebaseAuth, never()).signInWithCredential(any())
    }

    @Test
    fun `Sign in with Google reports unavailable when the Authorization API screen cannot be launched`() = runTest {
        stubNoCredentialFromCredentialManager()
        val pendingIntent = PendingIntent.getActivity(
            applicationContext, 0, Intent(), PendingIntent.FLAG_IMMUTABLE
        )
        whenever(mockAuthorizationProvider.requestAccessToken(any(), any()))
            .thenReturn(AuthProvider.Google.AuthorizationOutcome.NeedsResolution(pendingIntent))
        val (_, flow, googleProvider) = googleFlow()

        try {
            flow.signInWithGoogle(
                context = applicationContext,
                provider = googleProvider,
                authorizationProvider = mockAuthorizationProvider,
                credentialManagerProvider = mockCredentialManagerProvider
            )
            throw AssertionError("Expected exception to be thrown")
        } catch (e: AuthException) {
            assertThat(e).isInstanceOf(AuthException.UnknownException::class.java)
            assertThat(e.message).contains("Google sign-in isn't available")
        }
    }

    @Test
    fun `Sign in with Google reports a network error from the Authorization API as one`() = runTest {
        stubNoCredentialFromCredentialManager()
        whenever(mockAuthorizationProvider.requestAccessToken(any(), any()))
            .thenAnswer { throw ApiException(Status(CommonStatusCodes.NETWORK_ERROR)) }
        val (_, flow, googleProvider) = googleFlow()

        try {
            flow.signInWithGoogle(
                context = applicationContext,
                provider = googleProvider,
                authorizationProvider = mockAuthorizationProvider,
                credentialManagerProvider = mockCredentialManagerProvider
            )
            throw AssertionError("Expected exception to be thrown")
        } catch (e: AuthException) {
            assertThat(e).isInstanceOf(AuthException.NetworkException::class.java)
        }
    }

    @Test
    fun `completeGoogleAuthorization signs in with the access token from the screen's result`() = runTest {
        val data = Intent()
        whenever(mockAuthorizationProvider.accessTokenFromResult(any(), anyOrNull()))
            .thenReturn("test-access-token")
        stubFirebaseSignInSucceeds()
        val (_, flow, googleProvider) = googleFlow()

        flow.completeGoogleAuthorization(
            context = applicationContext,
            provider = googleProvider,
            data = data,
            authorizationProvider = mockAuthorizationProvider
        )

        verify(mockAuthorizationProvider).accessTokenFromResult(any(), eq(data))
        val credential = argumentCaptor<AuthCredential>()
        verify(mockFirebaseAuth).signInWithCredential(credential.capture())
        assertThat(credential.firstValue.carries("test-access-token")).isTrue()
    }

    @Test
    fun `completeGoogleAuthorization emits Cancelled when the screen was dismissed`() = runTest {
        whenever(mockAuthorizationProvider.accessTokenFromResult(any(), anyOrNull()))
            .thenReturn(null)
        val (instance, flow, googleProvider) = googleFlow()

        flow.completeGoogleAuthorization(
            context = applicationContext,
            provider = googleProvider,
            data = null,
            authorizationProvider = mockAuthorizationProvider
        )

        assertThat(instance.authStateFlow().first { it !is AuthState.Loading })
            .isEqualTo(AuthState.Cancelled)
        verify(mockFirebaseAuth, never()).signInWithCredential(any())
    }

    @Test
    fun `completeGoogleAuthorization reports a failed screen as an error, not a cancel`() = runTest {
        whenever(mockAuthorizationProvider.accessTokenFromResult(any(), anyOrNull()))
            .thenAnswer { throw ApiException(Status(CommonStatusCodes.DEVELOPER_ERROR)) }
        val (_, flow, googleProvider) = googleFlow()

        try {
            flow.completeGoogleAuthorization(
                context = applicationContext,
                provider = googleProvider,
                data = Intent(),
                authorizationProvider = mockAuthorizationProvider
            )
            throw AssertionError("Expected exception to be thrown")
        } catch (e: AuthException) {
            assertThat(e).isInstanceOf(AuthException.UnknownException::class.java)
            assertThat(e.cause).isInstanceOf(ApiException::class.java)
        }
    }

    @Test
    fun `DefaultAuthorizationProvider treats a result with no intent as a dismissal`() {
        val accessToken = AuthProvider.Google.DefaultAuthorizationProvider()
            .accessTokenFromResult(applicationContext, null)

        assertThat(accessToken).isNull()
    }

    @Test
    fun `Sign in with Google when Firebase sign-in fails should throw AuthException`() = runTest {
        val mockCredential = mock(AuthCredential::class.java)
        val googleSignInResult = AuthProvider.Google.GoogleSignInResult(
            credential = mockCredential,
            idToken = "test-id-token",
            displayName = "Test User",
            photoUrl = null
        )

        `when`(
            mockCredentialManagerProvider.getGoogleCredential(
                context = eq(applicationContext),
                credentialManager = any<CredentialManager>(),
                serverClientId = eq("test-client-id"),
                filterByAuthorizedAccounts = eq(true),
                autoSelectEnabled = eq(false)
            )
        ).thenReturn(googleSignInResult)

        val taskCompletionSource = TaskCompletionSource<AuthResult>()
        val firebaseException = FirebaseAuthInvalidCredentialsException("invalid_credential", "Invalid credential")
        taskCompletionSource.setException(firebaseException)
        `when`(mockFirebaseAuth.signInWithCredential(mockCredential))
            .thenReturn(taskCompletionSource.task)
        `when`(mockFirebaseAuth.currentUser).thenReturn(null)

        val instance = FirebaseAuthUI.create(firebaseApp, mockFirebaseAuth)
        val googleProvider = AuthProvider.Google(
            serverClientId = "test-client-id",
            scopes = emptyList()
        )
        val config = authUIConfiguration {
            context = applicationContext
            providers {
                provider(googleProvider)
            }
        }

        try {
            instance.flowScope(config).signInWithGoogle(
                context = applicationContext,
                provider = googleProvider,
                authorizationProvider = mockAuthorizationProvider,
                credentialManagerProvider = mockCredentialManagerProvider
            )
            throw AssertionError("Expected exception to be thrown")
        } catch (e: AuthException) {
            assertThat(e).isInstanceOf(AuthException.InvalidCredentialsException::class.java)
        }

        // Verify state is Error
        val finalState = instance.authStateFlow().first()
        assertThat(finalState).isInstanceOf(AuthState.Error::class.java)
    }

    @Test
    fun `Sign in with Google when cancelled should throw AuthCancelledException`() = runTest {
        val cancellationException = CancellationException("User cancelled")
        `when`(
            mockCredentialManagerProvider.getGoogleCredential(
                context = eq(applicationContext),
                credentialManager = any<CredentialManager>(),
                serverClientId = eq("test-client-id"),
                filterByAuthorizedAccounts = eq(true),
                autoSelectEnabled = eq(false)
            )
        ).thenThrow(cancellationException)

        val instance = FirebaseAuthUI.create(firebaseApp, mockFirebaseAuth)
        val googleProvider = AuthProvider.Google(
            serverClientId = "test-client-id",
            scopes = emptyList()
        )
        val config = authUIConfiguration {
            context = applicationContext
            providers {
                provider(googleProvider)
            }
        }

        try {
            instance.flowScope(config).signInWithGoogle(
                context = applicationContext,
                provider = googleProvider,
                authorizationProvider = mockAuthorizationProvider,
                credentialManagerProvider = mockCredentialManagerProvider
            )
            throw AssertionError("Expected AuthCancelledException to be thrown")
        } catch (e: AuthException.AuthCancelledException) {
            assertThat(e.message).isEqualTo("Sign in with google was cancelled")
        }

        // Verify state is Error with AuthCancelledException
        val finalState = instance.authStateFlow().first()
        assertThat(finalState).isInstanceOf(AuthState.Error::class.java)
        val errorState = finalState as AuthState.Error
        assertThat(errorState.exception).isInstanceOf(AuthException.AuthCancelledException::class.java)
    }

    @Test
    fun `Sign in with Google when Credential Manager sheet is dismissed should update state to Cancelled without throwing`() = runTest {
        // GetCredentialCancellationException is a checked exception, so it must be stubbed via
        // doAnswer rather than thenThrow (which validates against the method's declared throws).
        doAnswer { throw GetCredentialCancellationException("User cancelled the selector") }
            .whenever(mockCredentialManagerProvider)
            .getGoogleCredential(
                context = eq(applicationContext),
                credentialManager = any<CredentialManager>(),
                serverClientId = eq("test-client-id"),
                filterByAuthorizedAccounts = eq(true),
                autoSelectEnabled = eq(false)
            )

        val instance = FirebaseAuthUI.create(firebaseApp, mockFirebaseAuth)
        val googleProvider = AuthProvider.Google(
            serverClientId = "test-client-id",
            scopes = emptyList()
        )
        val config = authUIConfiguration {
            context = applicationContext
            providers {
                provider(googleProvider)
            }
        }

        // Should not throw - user cancellation is not an error
        instance.flowScope(config).signInWithGoogle(
            context = applicationContext,
            provider = googleProvider,
            authorizationProvider = mockAuthorizationProvider,
            credentialManagerProvider = mockCredentialManagerProvider
        )

        // Verify state is Cancelled, not Error
        val finalState = instance.authStateFlow().first()
        assertThat(finalState).isEqualTo(AuthState.Cancelled)
    }

    // =============================================================================================
    // signInWithGoogle - Anonymous Upgrade
    // =============================================================================================

    @Test
    fun `Sign in with Google with anonymous user and upgrade enabled should link credentials`() = runTest {
        val mockCredential = mock(AuthCredential::class.java)
        val mockAnonymousUser = mock(FirebaseUser::class.java)
        `when`(mockAnonymousUser.isAnonymous).thenReturn(true)
        `when`(mockAnonymousUser.uid).thenReturn("anonymous-uid")

        val mockAuthResult = mock(AuthResult::class.java)
        `when`(mockAuthResult.user).thenReturn(mockAnonymousUser)

        val googleSignInResult = AuthProvider.Google.GoogleSignInResult(
            credential = mockCredential,
            idToken = "test-id-token",
            displayName = "Test User",
            photoUrl = null
        )

        `when`(
            mockCredentialManagerProvider.getGoogleCredential(
                context = eq(applicationContext),
                credentialManager = any<CredentialManager>(),
                serverClientId = eq("test-client-id"),
                filterByAuthorizedAccounts = eq(true),
                autoSelectEnabled = eq(false)
            )
        ).thenReturn(googleSignInResult)

        val taskCompletionSource = TaskCompletionSource<AuthResult>()
        taskCompletionSource.setResult(mockAuthResult)
        `when`(mockFirebaseAuth.currentUser).thenReturn(mockAnonymousUser)
        `when`(mockAnonymousUser.linkWithCredential(mockCredential))
            .thenReturn(taskCompletionSource.task)

        val instance = FirebaseAuthUI.create(firebaseApp, mockFirebaseAuth)
        val googleProvider = AuthProvider.Google(
            serverClientId = "test-client-id",
            scopes = emptyList()
        )
        val config = authUIConfiguration {
            context = applicationContext
            isAnonymousUpgradeEnabled = true
            providers {
                provider(googleProvider)
            }
        }

        instance.flowScope(config).signInWithGoogle(
            context = applicationContext,
            provider = googleProvider,
            authorizationProvider = mockAuthorizationProvider,
            credentialManagerProvider = mockCredentialManagerProvider
        )

        // Verify link was called instead of sign-in
        verify(mockAnonymousUser).linkWithCredential(mockCredential)
        verify(mockFirebaseAuth, never()).signInWithCredential(any())
    }

    // =============================================================================================
    // signInWithGoogle - Credential Linking for Authenticated (Non-Anonymous) Users
    // =============================================================================================

    @Test
    fun `Sign in with Google with authenticated non-anonymous user and isCredentialLinkingEnabled should link credentials`() = runTest {
        val mockCredential = mock(AuthCredential::class.java)
        val mockAuthenticatedUser = mock(FirebaseUser::class.java)
        `when`(mockAuthenticatedUser.isAnonymous).thenReturn(false)
        `when`(mockAuthenticatedUser.uid).thenReturn("authenticated-uid")

        val mockAuthResult = mock(AuthResult::class.java)
        `when`(mockAuthResult.user).thenReturn(mockAuthenticatedUser)

        val googleSignInResult = AuthProvider.Google.GoogleSignInResult(
            credential = mockCredential,
            idToken = "test-id-token",
            displayName = "Test User",
            photoUrl = null
        )

        `when`(
            mockCredentialManagerProvider.getGoogleCredential(
                context = eq(applicationContext),
                credentialManager = any<CredentialManager>(),
                serverClientId = eq("test-client-id"),
                filterByAuthorizedAccounts = eq(true),
                autoSelectEnabled = eq(false)
            )
        ).thenReturn(googleSignInResult)

        val taskCompletionSource = TaskCompletionSource<AuthResult>()
        taskCompletionSource.setResult(mockAuthResult)
        `when`(mockFirebaseAuth.currentUser).thenReturn(mockAuthenticatedUser)
        `when`(mockAuthenticatedUser.linkWithCredential(mockCredential))
            .thenReturn(taskCompletionSource.task)

        val instance = FirebaseAuthUI.create(firebaseApp, mockFirebaseAuth)
        val googleProvider = AuthProvider.Google(
            serverClientId = "test-client-id",
            scopes = emptyList()
        )
        val config = authUIConfiguration {
            context = applicationContext
            isCredentialLinkingEnabled = true
            providers {
                provider(googleProvider)
            }
        }

        instance.flowScope(config).signInWithGoogle(
            context = applicationContext,
            provider = googleProvider,
            authorizationProvider = mockAuthorizationProvider,
            credentialManagerProvider = mockCredentialManagerProvider
        )

        // Verify link was called instead of sign-in
        verify(mockAuthenticatedUser).linkWithCredential(mockCredential)
        verify(mockFirebaseAuth, never()).signInWithCredential(any())
    }

    // =============================================================================================
    // signInWithGoogle - Configuration Properties
    // =============================================================================================

    @Test
    fun `Sign in with Google with default settings passes filterByAuthorizedAccounts=true`() = runTest {
        val mockCredential = mock(AuthCredential::class.java)
        val mockUser = mock(FirebaseUser::class.java)
        val mockAuthResult = mock(AuthResult::class.java)
        `when`(mockAuthResult.user).thenReturn(mockUser)

        val googleSignInResult = AuthProvider.Google.GoogleSignInResult(
            credential = mockCredential,
            idToken = "test-id-token",
            displayName = "Test User",
            photoUrl = null
        )

        `when`(
            mockCredentialManagerProvider.getGoogleCredential(
                context = eq(applicationContext),
                credentialManager = any<CredentialManager>(),
                serverClientId = eq("test-client-id"),
                filterByAuthorizedAccounts = eq(true),
                autoSelectEnabled = eq(false)
            )
        ).thenReturn(googleSignInResult)

        val taskCompletionSource = TaskCompletionSource<AuthResult>()
        taskCompletionSource.setResult(mockAuthResult)
        `when`(mockFirebaseAuth.signInWithCredential(mockCredential))
            .thenReturn(taskCompletionSource.task)
        `when`(mockFirebaseAuth.currentUser).thenReturn(null)

        val instance = FirebaseAuthUI.create(firebaseApp, mockFirebaseAuth)
        val googleProvider = AuthProvider.Google(
            serverClientId = "test-client-id",
            scopes = emptyList()
            // filterByAuthorizedAccounts defaults to true
            // autoSelectEnabled defaults to false
        )
        val config = authUIConfiguration {
            context = applicationContext
            providers {
                provider(googleProvider)
            }
        }

        instance.flowScope(config).signInWithGoogle(
            context = applicationContext,
            provider = googleProvider,
            authorizationProvider = mockAuthorizationProvider,
            credentialManagerProvider = mockCredentialManagerProvider
        )

        // Verify correct parameters were passed
        verify(mockCredentialManagerProvider).getGoogleCredential(
            context = eq(applicationContext),
            credentialManager = any<CredentialManager>(),
            serverClientId = eq("test-client-id"),
            filterByAuthorizedAccounts = eq(true),
            autoSelectEnabled = eq(false)
        )

        verify(mockFirebaseAuth).signInWithCredential(mockCredential)
    }

    @Test
    fun `Sign in with Google with filterByAuthorizedAccounts=false passes correct parameter`() = runTest {
        val mockCredential = mock(AuthCredential::class.java)
        val mockUser = mock(FirebaseUser::class.java)
        val mockAuthResult = mock(AuthResult::class.java)
        `when`(mockAuthResult.user).thenReturn(mockUser)

        val googleSignInResult = AuthProvider.Google.GoogleSignInResult(
            credential = mockCredential,
            idToken = "test-id-token",
            displayName = "Test User",
            photoUrl = null
        )

        `when`(
            mockCredentialManagerProvider.getGoogleCredential(
                context = eq(applicationContext),
                credentialManager = any<CredentialManager>(),
                serverClientId = eq("test-client-id"),
                filterByAuthorizedAccounts = eq(false),
                autoSelectEnabled = eq(false)
            )
        ).thenReturn(googleSignInResult)

        val taskCompletionSource = TaskCompletionSource<AuthResult>()
        taskCompletionSource.setResult(mockAuthResult)
        `when`(mockFirebaseAuth.signInWithCredential(mockCredential))
            .thenReturn(taskCompletionSource.task)
        `when`(mockFirebaseAuth.currentUser).thenReturn(null)

        val instance = FirebaseAuthUI.create(firebaseApp, mockFirebaseAuth)
        val googleProvider = AuthProvider.Google(
            serverClientId = "test-client-id",
            scopes = emptyList(),
            filterByAuthorizedAccounts = false
        )
        val config = authUIConfiguration {
            context = applicationContext
            providers {
                provider(googleProvider)
            }
        }

        instance.flowScope(config).signInWithGoogle(
            context = applicationContext,
            provider = googleProvider,
            authorizationProvider = mockAuthorizationProvider,
            credentialManagerProvider = mockCredentialManagerProvider
        )

        // Verify filterByAuthorizedAccounts=false was passed
        verify(mockCredentialManagerProvider).getGoogleCredential(
            context = eq(applicationContext),
            credentialManager = any<CredentialManager>(),
            serverClientId = eq("test-client-id"),
            filterByAuthorizedAccounts = eq(false),
            autoSelectEnabled = eq(false)
        )

        verify(mockFirebaseAuth).signInWithCredential(mockCredential)
    }

    @Test
    fun `Sign in with Google with autoSelectEnabled=true passes correct parameter`() = runTest {
        val mockCredential = mock(AuthCredential::class.java)
        val mockUser = mock(FirebaseUser::class.java)
        val mockAuthResult = mock(AuthResult::class.java)
        `when`(mockAuthResult.user).thenReturn(mockUser)

        val googleSignInResult = AuthProvider.Google.GoogleSignInResult(
            credential = mockCredential,
            idToken = "test-id-token",
            displayName = "Test User",
            photoUrl = null
        )

        `when`(
            mockCredentialManagerProvider.getGoogleCredential(
                context = eq(applicationContext),
                credentialManager = any<CredentialManager>(),
                serverClientId = eq("test-client-id"),
                filterByAuthorizedAccounts = eq(true),
                autoSelectEnabled = eq(true)
            )
        ).thenReturn(googleSignInResult)

        val taskCompletionSource = TaskCompletionSource<AuthResult>()
        taskCompletionSource.setResult(mockAuthResult)
        `when`(mockFirebaseAuth.signInWithCredential(mockCredential))
            .thenReturn(taskCompletionSource.task)
        `when`(mockFirebaseAuth.currentUser).thenReturn(null)

        val instance = FirebaseAuthUI.create(firebaseApp, mockFirebaseAuth)
        val googleProvider = AuthProvider.Google(
            serverClientId = "test-client-id",
            scopes = emptyList(),
            autoSelectEnabled = true
        )
        val config = authUIConfiguration {
            context = applicationContext
            providers {
                provider(googleProvider)
            }
        }

        instance.flowScope(config).signInWithGoogle(
            context = applicationContext,
            provider = googleProvider,
            authorizationProvider = mockAuthorizationProvider,
            credentialManagerProvider = mockCredentialManagerProvider
        )

        // Verify autoSelectEnabled=true was passed
        verify(mockCredentialManagerProvider).getGoogleCredential(
            context = eq(applicationContext),
            credentialManager = any<CredentialManager>(),
            serverClientId = eq("test-client-id"),
            filterByAuthorizedAccounts = eq(true),
            autoSelectEnabled = eq(true)
        )

        verify(mockFirebaseAuth).signInWithCredential(mockCredential)
    }

    // =============================================================================================
    // signInWithGoogle - State Management
    // =============================================================================================

    @Test
    fun `Sign in with Google should update state to Loading then Idle on success`() = runTest {
        val mockCredential = mock(AuthCredential::class.java)
        val mockUser = mock(FirebaseUser::class.java)
        val mockAuthResult = mock(AuthResult::class.java)
        `when`(mockAuthResult.user).thenReturn(mockUser)

        val googleSignInResult = AuthProvider.Google.GoogleSignInResult(
            credential = mockCredential,
            idToken = "test-id-token",
            displayName = "Test User",
            photoUrl = null
        )

        `when`(
            mockCredentialManagerProvider.getGoogleCredential(
                context = eq(applicationContext),
                credentialManager = any<CredentialManager>(),
                serverClientId = eq("test-client-id"),
                filterByAuthorizedAccounts = eq(true),
                autoSelectEnabled = eq(false)
            )
        ).thenReturn(googleSignInResult)

        val taskCompletionSource = TaskCompletionSource<AuthResult>()
        taskCompletionSource.setResult(mockAuthResult)
        `when`(mockFirebaseAuth.signInWithCredential(mockCredential))
            .thenReturn(taskCompletionSource.task)
        `when`(mockFirebaseAuth.currentUser).thenReturn(null)

        val instance = FirebaseAuthUI.create(firebaseApp, mockFirebaseAuth)
        val googleProvider = AuthProvider.Google(
            serverClientId = "test-client-id",
            scopes = emptyList()
        )
        val config = authUIConfiguration {
            context = applicationContext
            providers {
                provider(googleProvider)
            }
        }

        // Verify initial state
        assertThat(instance.authStateFlow().first()).isEqualTo(AuthState.Idle)

        instance.flowScope(config).signInWithGoogle(
            context = applicationContext,
            provider = googleProvider,
            authorizationProvider = mockAuthorizationProvider,
            credentialManagerProvider = mockCredentialManagerProvider
        )

        // Verify final state is Success (with the real AuthResult)
        val finalState = instance.authStateFlow().first { it !is AuthState.Loading }
        assertThat(finalState).isEqualTo(AuthState.Success(result = mockAuthResult, user = mockUser, isNewUser = false))
    }

    // =============================================================================================
    // rememberGoogleSignInHandler - onSignInFailure reporting
    // =============================================================================================

    @Test
    fun `rememberGoogleSignInHandler reports failure via onSignInFailure immediately, at the source`() {
        val instance = FirebaseAuthUI.create(firebaseApp, mockFirebaseAuth)
        val googleProvider = AuthProvider.Google(
            serverClientId = "test-client-id",
            scopes = emptyList()
        )
        val config = authUIConfiguration {
            context = applicationContext
            providers {
                provider(googleProvider)
            }
        }

        // A picker-level failure that used to never reach onSignInFailure at all:
        // the outer fallback throws AuthException.UnknownException when no Google accounts are found.
        instance.testCredentialManagerProvider = object : AuthProvider.Google.CredentialManagerProvider {
            override suspend fun getGoogleCredential(
                context: Context,
                credentialManager: CredentialManager,
                serverClientId: String,
                filterByAuthorizedAccounts: Boolean,
                autoSelectEnabled: Boolean
            ): AuthProvider.Google.GoogleSignInResult {
                throw AuthException.UnknownException(
                    "No Google accounts available.\n\nPlease add a Google account to your device and try again."
                )
            }

            override suspend fun clearCredentialState(context: Context, credentialManager: CredentialManager) = Unit
        }

        val reportedFailures = mutableListOf<AuthException>()
        var launcher: (() -> Unit)? = null

        composeTestRule.setContent {
            launcher = instance.flowScope(config).rememberGoogleSignInHandler(
                context = applicationContext,
                provider = googleProvider,
                onSignInFailure = { reportedFailures.add(it) },
            )
        }

        composeTestRule.runOnIdle { launcher?.invoke() }
        composeTestRule.waitForIdle()

        assertThat(reportedFailures).hasSize(1)
        assertThat(reportedFailures.single()).isInstanceOf(AuthException.UnknownException::class.java)
    }

    @Test
    fun `rememberGoogleSignInHandler does not report onSignInFailure for user cancellation`() {
        val instance = FirebaseAuthUI.create(firebaseApp, mockFirebaseAuth)
        val googleProvider = AuthProvider.Google(
            serverClientId = "test-client-id",
            scopes = emptyList()
        )
        val config = authUIConfiguration {
            context = applicationContext
            providers {
                provider(googleProvider)
            }
        }

        instance.testCredentialManagerProvider = object : AuthProvider.Google.CredentialManagerProvider {
            override suspend fun getGoogleCredential(
                context: Context,
                credentialManager: CredentialManager,
                serverClientId: String,
                filterByAuthorizedAccounts: Boolean,
                autoSelectEnabled: Boolean
            ): AuthProvider.Google.GoogleSignInResult {
                throw CancellationException("User cancelled")
            }

            override suspend fun clearCredentialState(context: Context, credentialManager: CredentialManager) = Unit
        }

        val reportedFailures = mutableListOf<AuthException>()
        var launcher: (() -> Unit)? = null

        composeTestRule.setContent {
            launcher = instance.flowScope(config).rememberGoogleSignInHandler(
                context = applicationContext,
                provider = googleProvider,
                onSignInFailure = { reportedFailures.add(it) },
            )
        }

        composeTestRule.runOnIdle { launcher?.invoke() }
        composeTestRule.waitForIdle()

        assertThat(reportedFailures).isEmpty()
    }

    // =============================================================================================
    // Error message routing — the configured AuthUIStringProvider, not the device
    // =============================================================================================

    @Test
    fun `signInWithGoogle - credential manager failure message comes from the configured string provider`() =
        runTest {
            // "An unknown error occurred during sign-in", in Japanese.
            val localizedMessage = "サインイン中に不明なエラーが発生しました"
            `when`(
                mockCredentialManagerProvider.getGoogleCredential(
                    context = eq(applicationContext),
                    credentialManager = any<CredentialManager>(),
                    serverClientId = eq("test-client-id"),
                    filterByAuthorizedAccounts = eq(true),
                    autoSelectEnabled = eq(false)
                )
            ).thenThrow(RuntimeException("No credentials available"))

            val googleProvider = AuthProvider.Google(
                serverClientId = "test-client-id",
                scopes = emptyList()
            )
            val config = authUIConfiguration {
                context = applicationContext
                providers { provider(googleProvider) }
                stringProvider = object :
                    AuthUIStringProvider by DefaultAuthUIStringProvider(applicationContext) {
                    override val errorUnknownAuth: String = localizedMessage
                }
            }

            val instance = FirebaseAuthUI.create(firebaseApp, mockFirebaseAuth)
            var thrown: Throwable? = null
            try {
                instance.flowScope(config).signInWithGoogle(
                    context = applicationContext,
                    provider = googleProvider,
                    authorizationProvider = mockAuthorizationProvider,
                    credentialManagerProvider = mockCredentialManagerProvider
                )
            } catch (t: Throwable) {
                thrown = t
            }

            assertThat(thrown).isInstanceOf(AuthException.UnknownException::class.java)
            assertThat(thrown).hasMessageThat().isEqualTo(localizedMessage)

            val state = instance.authStateFlow().first()
            assertThat(state).isInstanceOf(AuthState.Error::class.java)
            assertThat((state as AuthState.Error).exception).hasMessageThat()
                .isEqualTo(localizedMessage)
        }

    @Test
    fun `signInWithGoogle - scope authorization failure message comes from the configured string provider`() =
        runTest {
            // "An unknown error occurred during sign-in", in Japanese.
            val localizedMessage = "サインイン中に不明なエラーが発生しました"
            `when`(mockAuthorizationProvider.authorize(eq(applicationContext), any()))
                .thenThrow(RuntimeException("Authorization failed"))
            // Sign-in continues past the authorization failure, so the Error state is transient:
            // a recording scope keeps it instead of letting the later states overwrite it.
            `when`(
                mockCredentialManagerProvider.getGoogleCredential(
                    context = eq(applicationContext),
                    credentialManager = any<CredentialManager>(),
                    serverClientId = eq("test-client-id"),
                    filterByAuthorizedAccounts = eq(true),
                    autoSelectEnabled = eq(false)
                )
            ).thenAnswer { throw AuthException.AuthCancelledException("stop here") }

            val googleProvider = AuthProvider.Google(
                serverClientId = "test-client-id",
                scopes = listOf("https://www.googleapis.com/auth/drive")
            )
            val config = authUIConfiguration {
                context = applicationContext
                providers { provider(googleProvider) }
                stringProvider = object :
                    AuthUIStringProvider by DefaultAuthUIStringProvider(applicationContext) {
                    override val errorUnknownAuth: String = localizedMessage
                }
            }

            val instance = FirebaseAuthUI.create(firebaseApp, mockFirebaseAuth)
            val recorded = mutableListOf<AuthState>()
            try {
                instance.recordingScope(config, recorded).signInWithGoogle(
                    context = applicationContext,
                    provider = googleProvider,
                    authorizationProvider = mockAuthorizationProvider,
                    credentialManagerProvider = mockCredentialManagerProvider
                )
            } catch (_: Throwable) {
                // The cancellation that stops the flow after the authorization failure.
            }

            verify(mockAuthorizationProvider).authorize(eq(applicationContext), any())
            val authorizationError = recorded
                .filterIsInstance<AuthState.Error>()
                .firstOrNull { it.exception is AuthException.UnknownException }
            assertThat(authorizationError).isNotNull()
            assertThat(authorizationError!!.exception).hasMessageThat()
                .isEqualTo(localizedMessage)
        }
}
