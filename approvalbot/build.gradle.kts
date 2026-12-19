// Approval bot over the Bot API with long polling: pairing, previews, buttons, alerts (Sprint 9).
dependencies {
    implementation(project(":core:domain"))
    implementation(project(":core:data"))
    implementation(project(":core:secrets"))
    implementation(project(":core:logging"))
    implementation(project(":pipeline"))
    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.kotlinx.serialization.json)

    testImplementation(project(":testing"))
    testImplementation(project(":ai"))
    testImplementation(libs.kotlinx.coroutines.test)
}
