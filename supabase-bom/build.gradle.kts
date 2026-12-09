import io.github.androidpoet.supabase.Configuration

plugins {
    `java-platform`
    alias(libs.plugins.vanniktech.publish)
}

// Bill of Materials: pins every supabase-kmp library to the version released with
// it, so consumers declare one version and the modules can never drift apart:
//   implementation(platform("io.github.androidpoet:supabase-bom:<version>"))
//   implementation("io.github.androidpoet:supabase-auth")
dependencies {
    constraints {
        Configuration.LIBRARY_MODULES.forEach { module ->
            api("${Configuration.GROUP}:$module:${Configuration.VERSION}")
        }
    }
}

mavenPublishing {
    coordinates(Configuration.GROUP, "supabase-bom", Configuration.VERSION)
}
