// Fakes for tests: FakeTdClient, FakeBotApi, FakeClock, FakeHelper, fixtures and load-test data.
dependencies {
    implementation(project(":core:domain"))
    implementation(project(":core:secrets"))
    implementation(project(":telegram"))
    implementation(project(":approvalbot"))
    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.kotlinx.serialization.json)
}
