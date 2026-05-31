package fr.perrier.inkwell

import fr.perrier.inkwell.config.DatabaseConfig
import fr.perrier.inkwell.storage.FactWriteThroughHandler
import fr.perrier.inkwell.storage.MongoFactStorage
import com.mongodb.kotlin.client.coroutine.MongoClient
import com.mongodb.kotlin.client.coroutine.MongoDatabase
import com.typewritermc.engine.paper.facts.FactStorage
import com.typewritermc.engine.paper.interaction.TriggerHandler
import org.koin.core.module.Module
import org.koin.dsl.bind
import org.koin.dsl.module
import java.util.logging.Logger

fun inkwellModule(databaseConfig: DatabaseConfig, logger: Logger): Module = module {
    single { databaseConfig }
    single { logger }
    single { MongoClient.create(get<DatabaseConfig>().uri) }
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
