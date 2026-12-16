plugins {
  id("com.android.library")
  id("com.vanniktech.maven.publish")
}

android {
    compileSdk = Config.SdkVersions.compile
    namespace = "com.firebase.ui.firestore"

    defaultConfig {
        minSdk = Config.SdkVersions.min

        resourcePrefix("fui_")
        vectorDrawables.useSupportLibrary = true

        multiDexEnabled = true
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    testOptions {
        targetSdk = Config.SdkVersions.target
        unitTests {
            isIncludeAndroidResources = true
        }
    }


    buildTypes {
        named("release").configure {
            isMinifyEnabled = false
            consumerProguardFiles("proguard-rules.pro")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_1_8
        targetCompatibility = JavaVersion.VERSION_1_8
    }

    lint {
        // Module specific
        disable += mutableSetOf(
            // AGP 9.5 lint rejects the lint.jar bundled in lifecycle-runtime 2.3.1. Those
            // library checks are skipped either way. Kept out of the shared policy so :auth
            // and :internal:lintchecks still report their own obsolete custom checks.
            "ObsoleteLintCustomCheck"
        )
    }
}

dependencies {
    api(platform(libs.firebase.bom))
    api(project(":common"))
    api(libs.firebase.firestore)

    api(libs.androidx.legacy.support.v4)
    api(libs.androidx.recyclerview)

    compileOnly(libs.androidx.paging)
    api(libs.androidx.paging.rxjava3)
    annotationProcessor(libs.androidx.lifecycle.compiler)

    lintChecks(project(":lint"))

    testImplementation(libs.junit)
    testImplementation(libs.robolectric)
    testImplementation(libs.test.core)
    testImplementation(libs.mockito.core)
    testImplementation(libs.androidx.paging)

    androidTestImplementation(libs.arch.core.testing)
    androidTestImplementation(libs.test.core)
    androidTestImplementation(libs.junit)
    androidTestImplementation(libs.junit.ext)
    androidTestImplementation(libs.test.runner)
    androidTestImplementation(libs.test.rules)
    androidTestImplementation(libs.mockito.android)
    androidTestImplementation(libs.androidx.paging)
}