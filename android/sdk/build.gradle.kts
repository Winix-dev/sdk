plugins {
    id("com.android.library")
    id("org.jetbrains.kotlin.android")
    id("maven-publish")
}
group = "co.winix"
version = "0.3.0"
android {
    namespace = "app.winix.sdk"
    compileSdk = 36
    defaultConfig {
        minSdk = 26
        testInstrumentationRunner = "app.winix.sdk.ResilienceInstrumentation"
        consumerProguardFiles("consumer-rules.pro")
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    testOptions { unitTests.isReturnDefaultValues = true }
    publishing { singleVariant("release") { withSourcesJar() } }
}
afterEvaluate {
    publishing {
        publications {
            register<MavenPublication>("release") {
                from(components["release"])
                artifactId = "winix-sdk"
                pom {
                    name.set("Winix SDK")
                    description.set("Winix attribution SDK for Android: passive install attribution and durable event delivery")
                    url.set("https://github.com/winix-dev/winix-sdk")
                    licenses {
                        license {
                            name.set("Winix Attribution SDK License")
                            url.set("https://github.com/winix-dev/winix-sdk/blob/main/LICENSE")
                            distribution.set("manual")
                        }
                    }
                    scm {
                        url.set("https://github.com/winix-dev/winix-sdk")
                        connection.set("scm:git:https://github.com/winix-dev/winix-sdk.git")
                    }
                }
            }
        }
    }
}
dependencies {
    implementation("com.android.installreferrer:installreferrer:2.2")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
}
