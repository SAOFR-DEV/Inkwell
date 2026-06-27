package fr.perrier.inkwell

import com.mongodb.kotlin.client.coroutine.MongoDatabase
import com.typewritermc.engine.paper.facts.FactData
import com.typewritermc.engine.paper.facts.FactId
import com.typewritermc.engine.paper.facts.FactStorage
import fr.perrier.inkwell.config.DatabaseConfig
import fr.perrier.inkwell.storage.FactCacheAccess
import fr.perrier.inkwell.storage.FactCatalogPublisher
import fr.perrier.inkwell.storage.FactSessionSync
import fr.perrier.inkwell.storage.MongoFactCatalog
import fr.perrier.inkwell.storage.MongoFactStorage
import fr.perrier.inkwell.storage.MongoFileSync
import fr.perrier.inkwell.storage.MongoPageSync
import kotlinx.coroutines.runBlocking
import org.bukkit.plugin.java.JavaPlugin
import org.koin.core.context.GlobalContext
import org.koin.core.context.loadKoinModules
import org.koin.core.module.Module
import java.io.File

class InkwellPlugin : JavaPlugin() {

    private var module: Module? = null
    private var pageSync: MongoPageSync? = null
    private var fileSync: MongoFileSync? = null
    private var factSync: FactSessionSync? = null
    private var catalogPublisher: FactCatalogPublisher? = null
    private lateinit var databaseConfig: DatabaseConfig
    private lateinit var snippetsFile: File

    @Volatile
    private var catalogMap: Map<String, String> = emptyMap()

    // Reflected once on first placeholder use; the FactDatabase.cache reference is stable thereafter.
    private val factCache: MutableMap<FactId, FactData>? by lazy { FactCacheAccess.reflect(logger) }

    override fun onLoad() {
        saveDefaultConfig()
        databaseConfig = DatabaseConfig.from(config)
        val m = inkwellModule(databaseConfig, logger)
        loadKoinModules(m)
        module = m
        logger.info(
            "Inkwell Koin module loaded (facts=${databaseConfig.persistFacts}, " +
                "pages=${databaseConfig.persistPages}, snippets=${databaseConfig.persistSnippets})",
        )

        // Typewriter's data folder is a sibling of ours (plugins/<typewriter_folder>).
        val typewriterFolder = dataFolder.parentFile.resolve(databaseConfig.typewriterFolder)
        val pagesDir = typewriterFolder.resolve("pages")
        snippetsFile = typewriterFolder.resolve("snippets.yml")

        // Restore from Mongo BEFORE Typewriter's Library reads pages/ from disk (it loads shortly
        // after enable). A failure must not abort load — fall back to whatever is on local disk.
        runCatching {
            val db by lazy { GlobalContext.get().get<MongoDatabase>() }
            if (databaseConfig.persistPages) {
                pageSync = MongoPageSync(db, databaseConfig, pagesDir, logger).also { sync ->
                    runBlocking { sync.restore() }
                }
            }
            if (databaseConfig.persistSnippets) {
                fileSync = MongoFileSync(db, databaseConfig, logger).also { sync ->
                    runBlocking { sync.restore("snippets.yml", snippetsFile) }
                }
            }
        }.onFailure {
            logger.warning("MongoDB restore failed — Typewriter will use local files: ${it.message}")
        }
    }

    override fun onEnable() {
        // On a Typewriter publish: back up pages/snippets AND republish the fact catalog (content
        // changes may add/rename fact entries). Each leg is independently gated and no-ops if disabled.
        if (databaseConfig.persistPages || databaseConfig.persistSnippets || databaseConfig.persistFactCatalog) {
            server.pluginManager.registerEvents(
                StagingPublishListener {
                    backupAll()
                    catalogPublisher?.publish()
                },
                this,
            )
        }

        // Per-player fact sync: load a player's facts on connect, save them on quit (network-shared).
        if (databaseConfig.persistFacts) {
            val storage = GlobalContext.get().get<FactStorage>() as? MongoFactStorage
            if (storage != null) {
                factSync = FactSessionSync(storage, logger).also { sync ->
                    server.pluginManager.registerEvents(FactSessionListener(sync), this)
                    schedulePeriodicFactSync(sync)
                }
            } else {
                logger.warning("FactStorage is not MongoFactStorage — per-player fact sync disabled")
            }
        }

        if (databaseConfig.persistFactCatalog) startFactCatalog()

        logger.info("Inkwell enabled")
    }

    /**
     * Periodically reconciles online players' facts so command changes (/tw facts set|add|reset),
     * which don't fire the write-through trigger, still propagate. The main-thread tick only reads the
     * online player list; the Mongo I/O runs off-thread and unchanged players are skipped cheaply.
     */
    private fun schedulePeriodicFactSync(sync: FactSessionSync) {
        val ticks = databaseConfig.factSyncIntervalSeconds * 20L
        if (ticks <= 0) return
        server.scheduler.runTaskTimer(this, Runnable {
            val uuids = server.onlinePlayers.map { it.uniqueId }
            if (uuids.isEmpty()) return@Runnable
            server.scheduler.runTaskAsynchronously(this, Runnable { uuids.forEach { sync.flush(it) } })
        }, ticks, ticks)
    }

    /**
     * Brings up the cross-server fact catalog: publishes this server's persistable fact entries (id->name)
     * to Mongo on a timer + on publish, keeps a local name->id map refreshed, and registers the
     * %inkwell_fact_<name>% placeholder if PlaceholderAPI is installed. The placeholder reads values from
     * Typewriter's already-loaded fact cache, so it needs no Mongo I/O per render.
     */
    private fun startFactCatalog() {
        val db = GlobalContext.get().get<MongoDatabase>()
        val catalog = MongoFactCatalog(db, databaseConfig, logger)
        val publisher = FactCatalogPublisher(catalog, logger)
        catalogPublisher = publisher

        val refreshTicks = (databaseConfig.catalogRefreshSeconds * 20L).coerceAtLeast(1L)
        // Publish our entries (delayed start lets Typewriter finish loading content; an early empty scan
        // simply no-ops and the next tick succeeds), then on the refresh cadence.
        server.scheduler.runTaskTimerAsynchronously(this, Runnable { publisher.publish() }, 100L, refreshTicks)
        // Keep the consumer-side name->id map fresh; on Mongo failure loadAll() returns empty, so guard it.
        server.scheduler.runTaskTimerAsynchronously(this, Runnable {
            runBlocking { catalog.loadAll() }.takeIf { it.isNotEmpty() }?.let { catalogMap = it }
        }, 20L, refreshTicks)

        if (server.pluginManager.getPlugin("PlaceholderAPI") != null) {
            val resolver = FactPlaceholderResolver({ catalogMap }, { factCache }, databaseConfig.factPlaceholderDefault)
            InkwellPlaceholderExpansion(resolver, description.version).register()
            logger.info("Registered PlaceholderAPI expansion 'inkwell' (%inkwell_fact_<name>%)")
        } else {
            logger.info("PlaceholderAPI not found — %inkwell_fact_<name>% placeholder disabled")
        }
    }

    override fun onDisable() {
        // Reconcile still-online players so deletions (e.g. /tw facts reset) reach the DB even when
        // their quit doesn't fire before disable — Typewriter's shutdown flush is upsert-only. This
        // runs on both a server stop and a runtime reload (PlugMan / /reload), so facts are never lost.
        factSync?.let { sync ->
            server.onlinePlayers.forEach { sync.flushAndEvict(it.uniqueId) }
        }

        backupAll()

        // Do NOT close the MongoClient or unload the Koin module here — on a *reload* as well as a stop.
        // Typewriter resolves our FactStorage once via `by lazy` and caches it (FactDatabase.storage),
        // and on shutdown it disables AFTER us and still calls that FactStorage. Closing the client on a
        // runtime reload would leave Typewriter's cached binding pointing at a dead connection
        // ("state should be: open"). Leaving it open keeps Typewriter working; the JVM reclaims it on stop.
        logger.info("Inkwell disabled")
    }

    private fun backupAll() {
        runCatching {
            runBlocking {
                pageSync?.backup()
                fileSync?.backup("snippets.yml", snippetsFile)
            }
        }.onFailure { logger.warning("MongoDB backup failed: ${it.message}") }
    }
}
