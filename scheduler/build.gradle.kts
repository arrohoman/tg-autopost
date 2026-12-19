// Planner, queue, pre-flight checks and senders (DryRunSender, TelegramSender, PageSender) (Sprints 10, 11).
dependencies {
    implementation(project(":core:domain"))
    implementation(project(":core:data"))
    implementation(project(":pipeline"))
    implementation(libs.kotlinx.coroutines.core)

    testImplementation(project(":testing"))
    testImplementation(project(":ai"))
    testImplementation(libs.kotlinx.coroutines.test)
}
