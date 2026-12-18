// Pure Kotlin: models, state machines, rules engine, caps, send keys, permissions. No UI, I/O or TDLib types.
// Keep this module free of dependencies other than the Kotlin standard library.

dependencies {
    // Tests only: reads the price table shared with the Python helper's tests.
    testImplementation(libs.kotlinx.serialization.json)
}
