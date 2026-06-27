package fr.perrier.inkwell.config

import org.bukkit.configuration.file.FileConfiguration

data class DatabaseConfig(
    val uri: String,
    val databaseName: String,
    val factsCollection: String,
    val pagesCollection: String,
    val filesCollection: String,
    val typewriterFolder: String,
    val timeoutMs: Long,
    val persistFacts: Boolean,
    val persistPages: Boolean,
    val persistSnippets: Boolean,
    val factSyncIntervalSeconds: Long,
    // Optional credentials. When [username] is set they are applied as a separate MongoCredential,
    // so the password never has to be URL-encoded into [uri]. Leave blank to authenticate purely
    // through the connection string (or not at all). [authSource] defaults to [databaseName].
    val username: String? = null,
    val password: String? = null,
    val authSource: String? = null,
    // Cross-server fact display. The catalog maps each fact entry's generated id to its name so a
    // server without the defining page can resolve a fact by name. Upsert-only, network-shared.
    val catalogCollection: String = "fact_catalog",
    val persistFactCatalog: Boolean = true,
    val catalogRefreshSeconds: Long = 300,
    val factPlaceholderDefault: String = "0",
) {
    companion object {
        fun from(config: FileConfiguration): DatabaseConfig {
            val section = config.getConfigurationSection("database")
                ?: error("Missing 'database' section in config.yml")
            val storage = config.getConfigurationSection("storage")
            return DatabaseConfig(
                uri = section.getString("uri")
                    ?: error("database.uri missing in config.yml"),
                databaseName = section.getString("name")
                    ?: error("database.name missing in config.yml"),
                username = section.getString("username")?.takeIf { it.isNotBlank() },
                password = section.getString("password")?.takeIf { it.isNotBlank() },
                authSource = section.getString("auth_source")?.takeIf { it.isNotBlank() },
                catalogCollection = section.getString("catalog_collection") ?: "fact_catalog",
                persistFactCatalog = storage?.getBoolean("fact_catalog", true) ?: true,
                catalogRefreshSeconds = storage?.getLong("catalog_refresh_seconds", 300L) ?: 300L,
                factPlaceholderDefault = storage?.getString("fact_placeholder_default") ?: "0",
                factsCollection = section.getString("facts_collection") ?: "facts",
                pagesCollection = section.getString("pages_collection") ?: "pages",
                filesCollection = section.getString("files_collection") ?: "files",
                typewriterFolder = section.getString("typewriter_folder") ?: "Typewriter",
                timeoutMs = section.getLong("timeout_ms", 5000L),
                persistFacts = storage?.getBoolean("facts", true) ?: true,
                persistPages = storage?.getBoolean("pages", true) ?: true,
                persistSnippets = storage?.getBoolean("snippets", true) ?: true,
                factSyncIntervalSeconds = storage?.getLong("fact_sync_interval_seconds", 3L) ?: 3L,
            )
        }
    }
}
