val surefoldCore: String by rootProject.extra

dependencies {
    testImplementation("dev.surefold:surefold-assert:$surefoldCore")
    api("dev.surefold:surefold:$surefoldCore")
    api("dev.surefold:surefold-stream:$surefoldCore")
    testImplementation("dev.surefold:surefold-stream-forks:$surefoldCore")
    // The plugin rewrites sql() in tests. It is a compiler plugin, not a runtime dependency.
    add("kotlinCompilerPluginClasspath", project(":surefold-sql-plugin"))
}

// The catalog the plugin writes while compiling. A rewritten call can be checked before it runs.
// Each catalog sits in a directory of its own: the Kotlin plugin recreates a compile's declared outputs as directories.
val testCatalogDir = layout.buildDirectory.dir("generated/sql/test")
val mainCatalogDir = layout.buildDirectory.dir("generated/sql/main")
val testCatalog = testCatalogDir.map { it.file("catalog.txt") }
val mainCatalog = mainCatalogDir.map { it.file("catalog.txt") }

tasks.named<org.jetbrains.kotlin.gradle.tasks.KotlinCompile>("compileTestKotlin") {
    compilerOptions.freeCompilerArgs.addAll(
        testCatalog.map { file -> listOf("-P", "plugin:dev.surefold.sql:catalog=${file.asFile.absolutePath}") },
    )
    // The tests read tenant statements as a tenant-scoped application would compile them.
    compilerOptions.freeCompilerArgs.addAll(
        "-P",
        "plugin:dev.surefold.sql:tenantColumn=tenant_id",
        "-P",
        "plugin:dev.surefold.sql:tenantPredicate=app.current_tenant()",
        "-P",
        "plugin:dev.surefold.sql:untenantedTable=public.plans",
    )
    // Declared so a compile restored from the build cache restores the catalog the tests read.
    outputs.dir(testCatalogDir).withPropertyName("sqlTestCatalog")
}

tasks.named<org.jetbrains.kotlin.gradle.tasks.KotlinCompile>("compileKotlin") {
    compilerOptions.freeCompilerArgs.addAll(
        mainCatalog.map { file -> listOf("-P", "plugin:dev.surefold.sql:catalog=${file.asFile.absolutePath}") },
    )
    outputs.dir(mainCatalogDir).withPropertyName("sqlMainCatalog")
}

// The plugin writes the catalog beside the classes. The jar publishes it as a resource the registry loads.
val copySqlCatalog = tasks.register<Copy>("copySqlCatalog") {
    from(mainCatalog)
    into(layout.buildDirectory.dir("generated/sql-resources/META-INF/surefold"))
    rename { "sql.catalog" }
    dependsOn(tasks.named("compileKotlin"))
}

tasks.named<ProcessResources>("processResources") {
    from(layout.buildDirectory.dir("generated/sql-resources"))
    dependsOn(copySqlCatalog)
}

tasks.test {
    val mainRuntime = configurations.runtimeClasspath
    inputs.files(mainRuntime).withPropertyName("mainRuntimeClasspath")
    inputs.file(testCatalog).withPropertyName("sqlTestCatalog")
    systemProperty("surefold.sql.testCatalog", testCatalog.get().asFile.absolutePath)
    jvmArgumentProviders.add(
        CommandLineArgumentProvider {
            listOf("-Dsurefold.sql.runtimeClasspath=" + mainRuntime.get().joinToString(File.pathSeparator) { it.name })
        },
    )
}

kotlin {
    compilerOptions {
        // `val _ =` compiles only under the checker; Kotlin's own switch for it warns, and warnings fail the build.
        freeCompilerArgs.add("-Xreturn-value-checker=check")
    }
}
