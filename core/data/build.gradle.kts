// SQLDelight schema, migrations, repositories, SQLCipher setup.
plugins {
    alias(libs.plugins.sqldelight)
}

dependencies {
    implementation(project(":core:domain"))
    api(project(":core:secrets"))
    implementation(libs.sqldelight.sqlite.driver) {
        // The encrypted driver below provides the same org.sqlite classes.
        exclude(group = "org.xerial", module = "sqlite-jdbc")
    }
    implementation(libs.sqlite.jdbc.crypt)

    testImplementation(project(":testing"))
}

sqldelight {
    databases {
        create("AutopostDatabase") {
            packageName.set("autopost.core.data.db")
            dialect("app.cash.sqldelight:sqlite-3-38-dialect:${libs.versions.sqldelight.get()}")
            // Migrations are .sqm files in src/main/sqldelight/migrations; 1.sqm moves v1 to v2.
            srcDirs.setFrom("src/main/sqldelight")
        }
    }
}
