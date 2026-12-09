package io.github.androidpoet.supabase

object Configuration {
    const val GROUP = "io.github.androidpoet"
    const val VERSION = "1.0.0"
    const val COMPILE_SDK = 35
    const val MIN_SDK = 21

    // The libraries consumers depend on. This one list drives API validation,
    // coverage and docs in the root build, plus the BOM and the version catalog,
    // so a new module added here is picked up by all of them.
    val LIBRARY_MODULES =
        listOf(
            "supabase-core",
            "supabase-client",
            "supabase-auth",
            "supabase-auth-admin",
            "supabase-auth-google",
            "supabase-auth-apple",
            "supabase-auth-passkey",
            "supabase-database",
            "supabase-storage",
            "supabase-realtime",
            "supabase-functions",
            "supabase-e2ee",
            "supabase-sync-core",
            "supabase-sync-sqldelight",
            "supabase-sync",
            "supabase-sync-paging",
        )
}
