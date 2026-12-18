// TDLib over its JSON interface (tdjson.dll through JNA): one client per account, sign-in states, later send,
// search, join and metrics (Sprints 2, 3, 11).
dependencies {
    implementation(project(":core:domain"))
    implementation(project(":core:secrets"))
    implementation(project(":core:logging"))
    implementation(libs.kotlinx.coroutines.core)
    api(libs.kotlinx.serialization.json)
    implementation(libs.jna.platform)

    testImplementation(project(":testing"))
    testImplementation(libs.kotlinx.coroutines.test)
}

tasks.named<Test>("test") {
    // Real-TDLib tests run only when a tdjson.dll path is given, e.g. -Pautopost.tdjson=path\to\tdjson.dll
    providers.gradleProperty("autopost.tdjson").orNull?.let { systemProperty("autopost.tdjson", it) }
    // The test-DC sign-in test also needs TG_TEST_API_ID, TG_TEST_API_HASH and TG_TEST_PHONE in the environment.
}
