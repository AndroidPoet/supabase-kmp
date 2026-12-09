import io.github.androidpoet.supabase.Configuration

plugins {
    `version-catalog`
    alias(libs.plugins.vanniktech.publish)
}

// Published Gradle version catalog. Imported under the name `supabase`, it gives
// consumers typed accessors for every library (`supabase.auth`, `supabase.sync.core`),
// the BOM (`supabase.bom`) and the codegen plugin (`supabase.plugins.codegen`).
catalog {
    versionCatalog {
        version("supabase", Configuration.VERSION)
        Configuration.LIBRARY_MODULES.forEach { module ->
            library(module.removePrefix("supabase-"), Configuration.GROUP, module).versionRef("supabase")
        }
        library("bom", Configuration.GROUP, "supabase-bom").versionRef("supabase")
        plugin("codegen", "io.github.androidpoet.supabase.codegen").versionRef("supabase")
    }
}

mavenPublishing {
    coordinates(Configuration.GROUP, "supabase-version-catalog", Configuration.VERSION)
}
