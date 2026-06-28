package fr.perrier.inkwell

import fr.perrier.inkwell.config.DatabaseConfig
import fr.perrier.inkwell.storage.FactWriteThroughHandler
import fr.perrier.inkwell.storage.MongoFactStorage
import com.mongodb.ConnectionString
import com.mongodb.MongoClientSettings
import com.mongodb.MongoCredential
import com.mongodb.kotlin.client.coroutine.MongoClient
import com.mongodb.kotlin.client.coroutine.MongoDatabase
import com.typewritermc.engine.paper.facts.FactStorage
import com.typewritermc.engine.paper.interaction.TriggerHandler
import org.koin.core.module.Module
import org.koin.dsl.bind
import org.koin.dsl.module
import java.util.concurrent.TimeUnit
import java.util.logging.Logger

fun inkwellModule(databaseConfig: DatabaseConfig, logger: Logger): Module = module {
    single { databaseConfig }
    single { logger }
    single { buildMongoClient(get()) }
    single<MongoDatabase> { get<MongoClient>().getDatabase(get<DatabaseConfig>().databaseName) }

    // Only override Typewriter's FactStorage when fact persistence is enabled; otherwise Typewriter
    // keeps its default file-based FileFactStorage.
    if (databaseConfig.persistFacts) {
        single<FactStorage> { MongoFactStorage(get(), get(), get()) }
        // Write-through on fact change: registered as a Typewriter TriggerHandler so it receives
        // RefreshFactTrigger and persists the new value immediately (before a server switch reads it).
        single { FactWriteThroughHandler(get<FactStorage>() as MongoFactStorage, get()) } bind TriggerHandler::class
    }
}

/**
 * Builds the Mongo client from the connection string, layering on the optional separate credentials
 * ([DatabaseConfig.username]/[password]/[authSource]) and the configured server-selection timeout.
 * Keeping credentials out of the URI means the password needs no URL-encoding, and an explicit
 * credential here overrides any embedded in the URI.
 */
private fun buildMongoClient(config: DatabaseConfig): MongoClient {
    val settings = MongoClientSettings.builder()
        .applyConnectionString(ConnectionString(config.uri))
        .applyToClusterSettings { it.serverSelectionTimeout(config.timeoutMs, TimeUnit.MILLISECONDS) }
        .apply {
            val user = config.username
            val pass = config.password
            if (!user.isNullOrBlank() && pass != null) {
                val source = config.authSource?.takeIf { it.isNotBlank() } ?: config.databaseName
                credential(MongoCredential.createCredential(user, source, pass.toCharArray()))
            }
        }
        .build()
    return MongoClient.create(settings)
}
