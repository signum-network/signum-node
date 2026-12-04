package brs;

import static brs.Constants.FEE_QUANT_SIP3;
import static brs.Constants.ONE_SIGNA;

import brs.at.*;
import brs.crypto.Crypto;
import brs.db.BlockDb;
import brs.db.DerivedTable;
import brs.db.TransactionDb;
import brs.db.cache.DBCacheManagerImpl;
import brs.db.store.BlockchainStore;
import brs.db.store.DerivedTableManager;
import brs.db.store.Stores;
import brs.fluxcapacitor.FluxValues;
import brs.peer.Peer;
import brs.peer.Peers;
import brs.props.PropertyService;
import brs.props.Props;
import brs.services.AccountService;
import brs.services.AliasService;
import brs.services.BlockService;
import brs.services.ClockDriftMonitor;
import brs.services.EscrowService;
import brs.services.IndirectIncomingService;
import brs.services.SubscriptionService;
import brs.services.TimeService;
import brs.services.TransactionService;
import brs.statistics.StatisticsManagerImpl;
import brs.transactionduplicates.TransactionDuplicatesCheckerImpl;
import brs.unconfirmedtransactions.UnconfirmedTransactionStore;
import brs.util.Convert;
import brs.util.DownloadCacheImpl;
import brs.util.JSON;
import brs.util.Listener;
import brs.util.DurationFormatter;
import brs.util.Listeners;
import brs.util.ThreadPool;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import java.io.BufferedReader;
import java.io.File;
import java.io.FileWriter;
import java.io.IOException;
import java.io.PrintWriter;
import java.lang.management.ManagementFactory;
import java.nio.file.Path;
import java.math.BigInteger;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.nio.file.Files;
import java.util.Date;
import java.nio.file.Paths;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Arrays;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.SortedSet;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.function.Function;
import java.util.function.LongSupplier;
import java.util.function.ToLongFunction;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import com.sun.management.OperatingSystemMXBean;
import org.bouncycastle.util.encoders.Hex;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import signumj.entity.SignumID;

//TODO: Create JavaDocs and remove this
@SuppressWarnings({
        "checkstyle:MissingJavadocTypeCheck",
        "checkstyle:MissingJavadocMethodCheck",
        "checkstyle:LineLengthCheck" })

public final class BlockchainProcessorImpl implements BlockchainProcessor {

    private final Logger logger = LoggerFactory.getLogger(BlockchainProcessorImpl.class);
    private final Stores stores;
    private final BlockchainImpl blockchain;
    private final BlockService blockService;
    private final AccountService accountService;
    private final SubscriptionService subscriptionService;
    private final EscrowService escrowService;
    private final TimeService timeService;
    private final ClockDriftMonitor clockDriftMonitor;
    private final TransactionService transactionService;
    private final PropertyService propertyService;
    private final TransactionProcessorImpl transactionProcessor;
    private final EconomicClustering economicClustering;
    private final BlockchainStore blockchainStore;
    private final BlockDb blockDb;
    private final TransactionDb transactionDb;
    private final DownloadCacheImpl downloadCache;
    private final BlockPushRecovery blockPushRecovery;
    private final ForkProcessor forkProcessor;
    private final DerivedTableManager derivedTableManager;
    private final StatisticsManagerImpl statisticsManager;
    private final Generator generator;
    private final SyncPreVerifier syncPreVerifier;
    private final DownloadedBlockAppender downloadedBlockAppender;
    private final ParallelBlockFetcher parallelBlockFetcher;
    private final ChainedRoundDownloader chainedRoundDownloader;
    // blocks per CPU pre-verification batch, 1 = one block at a time
    private final int verifyBatchSize;
    private final DBCacheManagerImpl dbCacheManager;
    private final IndirectIncomingService indirectIncomingService;
    private final long genesisBlockId;
    private final AtomicBoolean isShutdown = new AtomicBoolean(false);

    private final boolean logSyncProgressToCsv;
    private long lastSyncLogTimestamp;
    private long accumulatedSyncTimeMs;
    private long accumulatedSyncInProgressTimeMs;
    private final AtomicBoolean isSyncingForLog = new AtomicBoolean(false);

    private final boolean measurementActive;
    private final ExecutorService measurementLogExecutor;
    private final List<String> measurementData = Collections.synchronizedList(new ArrayList<>());
    private final String measurementDir;
    private final String syncProgressLogFilename;
    private final AtomicReference<String> syncMeasurementLogFilename = new AtomicReference<>();
    private final String dbTrimLogFilename;

    private String[] syncProgressColumnNames = {
            "Block_height", "Accumulated_sync_in_progress_time[s]", "Accumulated_sync_time[s]"
    };
    private String[] syncMeasurementColumnNames = {
            "Block_height", "Block_timestamp[s]", "Cumulative_difficulty", "Accumulated_sync_in_progress_time[ms]",
            "Accumulated_sync_time[ms]", "Push_block_time[ms]", "Validation_time[ms]", "Tx_loop_time[ms]",
            "Housekeeping_time[ms]", "Tx_apply_time[ms]", "AT_time[ms]", "Subscription_time[ms]",
            "Block_apply_time[ms]", "Commit_time[ms]", "Misc_time[ms]", "AT_count", "User_transaction_count",
            "All_transaction_count"
    };

    private static final int MAX_TIMESTAMP_DIFFERENCE = 15;
    private boolean oclVerify;
    private final int oclUnverifiedQueue;

    private final Semaphore gpuUsage = new Semaphore(2);

    private final boolean trimDerivedTables;
    // The intentional requested trim height calculated
    private final AtomicInteger lastTrimHeight = new AtomicInteger();
    // The current trim height requested from derived table datas
    private final AtomicInteger currentTrimHeight = new AtomicInteger();

    private final Listeners<Block, Event> blockListeners = new Listeners<>();
    private final AtomicReference<Peer> lastBlockchainFeeder = new AtomicReference<>();
    private final AtomicInteger lastBlockchainFeederHeight = new AtomicInteger();
    private final AtomicBoolean getMoreBlocks = new AtomicBoolean(true);
    // Manual pause for user interaction
    private final AtomicBoolean getMoreBlocksPause = new AtomicBoolean(false);
    private final AtomicBoolean blockImporterPause = new AtomicBoolean(false);
    // Automatic pause for functions when needed
    private final AtomicBoolean getMoreBlocksAutoPause = new AtomicBoolean(false);
    private final AtomicBoolean blockImporterAutoPause = new AtomicBoolean(false);
    // Consecutive failures to persist a block, drives importer retry backoff and auto pop off
    private final PersistenceFailureBackoff persistenceFailureBackoff;

    private final ReentrantReadWriteLock getMoreBlocksLock = new ReentrantReadWriteLock();
    private final ReentrantReadWriteLock blockImporterLock;
    // experimental decoupled sync pipeline, see Props.SYNC_DECOUPLED_PIPELINE
    private final boolean decoupledSync;

    private final AtomicBoolean isTrimming = new AtomicBoolean(false);
    private final AtomicBoolean isScanning = new AtomicBoolean(false);

    private final AtomicReference<ConsistencyState> consistencyState = new AtomicReference<>(
            ConsistencyState.UNDEFINED);

    private final AtomicReference<QueueStatus> queueStatus = new AtomicReference<>();
    private final AtomicReference<PerformanceStats> performanceStats = new AtomicReference<>();
    private final AtomicReference<String> currentlyTrimmingTable = new AtomicReference<>();
    private final AtomicLong uploadedVolume = new AtomicLong();
    private final AtomicLong downloadedVolume = new AtomicLong();
    private final AtomicLong lastCheckTotalMined = new AtomicLong(0);
    private final AtomicLong lastCheckTotalEffectiveBalance = new AtomicLong(0);
    private final AtomicInteger lastCheckHeight = new AtomicInteger(0);

    private int autoPopOffLastStuckHeight = 0;
    private int autoPopOffNumberOfBlocks = 0;
    private ATProcessorCache atProcessorCache = ATProcessorCache.getInstance();
    private long txApplyTimeNanos;
    private long atTimeNanos;
    private long subscriptionTimeNanos;
    private long blockApplyTimeNanos;
    private long atTimeMs;

    private final Listener<Peer> peerListener = peer -> blockListeners.notify(null, Event.PEERS_UPDATED);

    private final Listener<Peer> netVolumeListener = peer -> updateAndFireNetVolume();

    private final boolean autoPopOffEnabled;

    private int maxRollbackHeight = 0;
    private final AtomicInteger manualPopOffBlocksCount = new AtomicInteger(0);
    private final AtomicInteger autoPopOffBlocksCount = new AtomicInteger(0);
    private AtomicInteger manualLastPopOffHeight = new AtomicInteger(-1);
    private AtomicInteger autoLastPopOffHeight = new AtomicInteger(-1);
    private AtomicInteger beforeRollbackHeight = new AtomicInteger(0);

    @Override
    public void shutdown() {

        if (isShutdown.getAndSet(true)) {
            return; // Already shutdown
        }

        logger.info("Shutting down blockchain processor...");

        if (parallelBlockFetcher != null) {
            parallelBlockFetcher.shutdown();
        }

        if (isTrimming.get()) {
            logger.info("Waiting for database trim to finish before shutdown...");
        }

        if (manualPopOffBlocksCount.get() > 0 || autoPopOffBlocksCount.get() > 0) {
            logger.info("Waiting for pop-off to finish before shutdown...");
        }

        // Stop getMoreBlocks and blockImporter threads
        getMoreBlocksAutoPause.set(true);
        blockImporterAutoPause.set(true);
        getMoreBlocksLock.writeLock().lock();
        blockImporterLock.writeLock().lock();
        try {
            synchronized (transactionProcessor.getUnconfirmedTransactionsSyncObj()) {

                if (logSyncProgressToCsv) {
                    long currentTime = System.currentTimeMillis();
                    long deltaTime = currentTime - lastSyncLogTimestamp;
                    accumulatedSyncTimeMs += deltaTime;
                    if (isSyncingForLog.get()) {
                        accumulatedSyncInProgressTimeMs += deltaTime;
                    }
                    writeSyncProgressLog(accumulatedSyncTimeMs, blockchain.getHeight());
                }

                if (measurementActive) {
                    writeMeasurementLog();
                }

                if (measurementLogExecutor != null) {
                    logger.info("Shutting down measurement log executor...");
                    measurementLogExecutor.shutdown();
                    try {
                        if (!measurementLogExecutor.awaitTermination(10, TimeUnit.SECONDS)) {
                            logger.warn("Measurement log executor did not terminate in 10 seconds.");
                            measurementLogExecutor.shutdownNow();
                        }
                    } catch (InterruptedException e) {
                        logger.warn("Interrupted while waiting for measurement log executor to terminate.");
                        measurementLogExecutor.shutdownNow();
                        Thread.currentThread().interrupt();
                    }
                }

                blockListeners.clear();
                for (Peers.Event event : Peers.Event.values()) {
                    Peers.removeListener(peerListener, event);
                }

                if (getOclVerify()) {
                    logger.info("Destroying OCLPoC instance from BlockchainProcessor.");
                    OCLPoC.destroy();
                }
            }
        } finally {
            blockImporterLock.writeLock().unlock();
            getMoreBlocksLock.writeLock().unlock();
        }
    }

    /**
     * Decides whether the PoC verifier sends the next batch to the GPU. Falls back to the CPU when
     * OpenCL is not available ({@code oclMaxItems} returns 0), so a failed GPU setup does not keep the
     * verifier retrying. Holds a {@code gpuUsage} permit only when it returns true; the caller releases
     * it after the batch.
     */
    static boolean tryUseOcl(int unVerified, boolean oclVerify, int oclUnverifiedQueue, Semaphore gpuUsage,
            LongSupplier oclMaxItems) {
        if (!oclVerify || unVerified < oclUnverifiedQueue) {
            return false;
        }
        if (!gpuUsage.tryAcquire()) { // GPU busy with other batches
            return false;
        }
        if (oclMaxItems.getAsLong() <= 0) { // OpenCL setup failed: verify on the CPU
            gpuUsage.release();
            return false;
        }
        return true;
    }

    public final void setOclVerify(Boolean b) {
        oclVerify = b;
    }

    public Boolean getOclVerify() {
        return oclVerify;
    }

    // --- Firing events ---

    public QueueStatus getQueueStatus() {
        return queueStatus.get();
    }

    @Override
    public int getForkCacheSize() {
        return downloadCache.getForkList().size();
    }

    @Override
    public int getManualPopOffBlocksCount() {
        return manualPopOffBlocksCount.get();
    }

    @Override
    public int getManualLastPopOffHeight() {
        return manualLastPopOffHeight.get();
    }

    @Override
    public int getAutoPopOffBlocksCount() {
        return autoPopOffBlocksCount.get();
    }

    @Override
    public int getAutoLastPopOffHeight() {
        return autoLastPopOffHeight.get();
    }

    @Override
    public int getBeforeRollbackHeight() {
        return beforeRollbackHeight.get();
    }

    @Override
    public Collection<Peer> getAllPeers() {
        return Peers.getAllPeers();
    }

    @Override
    public PerformanceStats getPerformanceStats() {
        return performanceStats.get();
    }

    @Override
    public long getAccumulatedSyncTimeMs() {
        return this.accumulatedSyncTimeMs;
    }

    @Override
    public long getAccumulatedSyncInProgressTimeMs() {
        return this.accumulatedSyncInProgressTimeMs;
    }

    public long getUploadedVolume() {
        return uploadedVolume.get();
    }

    public long getDownloadedVolume() {
        return downloadedVolume.get();
    }

    public BlockchainProcessorImpl(ThreadPool threadPool,
            BlockService blockService,
            TransactionProcessorImpl transactionProcessor,
            BlockchainImpl blockchain,
            PropertyService propertyService,
            SubscriptionService subscriptionService,
            TimeService timeService,
            DerivedTableManager derivedTableManager,
            BlockDb blockDb,
            TransactionDb transactionDb,
            EconomicClustering economicClustering,
            BlockchainStore blockchainStore,
            Stores stores,
            EscrowService escrowService,
            TransactionService transactionService,
            DownloadCacheImpl downloadCache,
            Generator generator,
            StatisticsManagerImpl statisticsManager,
            DBCacheManagerImpl dbCacheManager,
            AccountService accountService,
            IndirectIncomingService indirectIncomingService,
            AliasService aliasService,
            ClockDriftMonitor clockDriftMonitor) {
        this.blockService = blockService;
        this.transactionProcessor = transactionProcessor;
        this.timeService = timeService;
        this.clockDriftMonitor = clockDriftMonitor;
        this.derivedTableManager = derivedTableManager;
        this.blockDb = blockDb;
        this.transactionDb = transactionDb;
        this.blockchain = blockchain;
        this.subscriptionService = subscriptionService;
        this.blockchainStore = blockchainStore;
        this.stores = stores;
        this.downloadCache = downloadCache;
        this.blockPushRecovery = new BlockPushRecovery(stores, blockchain, blockDb, downloadCache, atProcessorCache,
                transactionProcessor);
        this.syncPreVerifier = new SyncPreVerifier(downloadCache, blockchain, blockService,
                new BatchPocVerifier(blockService, generator, propertyService.getInt(Props.BRS_CHECKPOINT_HEIGHT)));
        this.verifyBatchSize = checkedVerifyBatchSize(propertyService, generator);
        this.forkProcessor = new ForkProcessor(blockchain, blockService, downloadCache, transactionProcessor,
                new ForkChainOperations());
        this.generator = generator;
        this.economicClustering = economicClustering;
        this.escrowService = escrowService;
        this.transactionService = transactionService;
        this.statisticsManager = statisticsManager;
        this.dbCacheManager = dbCacheManager;
        this.accountService = accountService;
        this.indirectIncomingService = indirectIncomingService;
        this.propertyService = propertyService;
        this.measurementActive = propertyService.getBoolean(Props.MEASUREMENT_ACTIVE);
        this.logSyncProgressToCsv = propertyService.getBoolean(Props.EXPERIMENTAL);

        if (this.measurementActive || this.logSyncProgressToCsv) {
            // A single-threaded executor ensures that log entries are written in order.
            this.measurementLogExecutor = Executors.newSingleThreadExecutor();
        } else {
            this.measurementLogExecutor = null;
        }

        String finalMeasurementDir;
        if (logSyncProgressToCsv || measurementActive) {
            String configuredPath = propertyService.getString(Props.MEASUREMENT_DIR);
            Path measurementPath;
            try {
                Path configuredAsPath = Paths.get(configuredPath);
                if (configuredAsPath.isAbsolute()) {
                    measurementPath = configuredAsPath;
                } else {
                    // Resolve relative to the application's location
                    File codeSourceFile = new File(
                            BlockchainProcessorImpl.class.getProtectionDomain().getCodeSource().getLocation().toURI());
                    Path applicationBasePath;
                    if (codeSourceFile.isFile() && codeSourceFile.getName().toLowerCase().endsWith(".jar")) {
                        // Running from a JAR, base path is the JAR's containing directory
                        applicationBasePath = codeSourceFile.getParentFile().toPath();
                    } else {
                        // Running from IDE, use current working directory as base
                        applicationBasePath = Paths.get(".").toAbsolutePath().normalize();
                    }
                    measurementPath = applicationBasePath.resolve(configuredPath).normalize();
                }
                finalMeasurementDir = measurementPath.toString();
                Files.createDirectories(measurementPath);
            } catch (Exception e) {
                throw new RuntimeException("Failed to create or resolve measurement directory: " + configuredPath, e);
            }
        } else {
            finalMeasurementDir = null;
        }
        this.measurementDir = finalMeasurementDir;
        this.syncProgressLogFilename = this.measurementDir != null
                ? Paths.get(this.measurementDir, "sync_progress.csv").toString()
                : null;
        this.dbTrimLogFilename = this.measurementDir != null
                ? Paths.get(this.measurementDir, "db_trim_log.csv").toString()
                : null;

        for (Peers.Event event : Peers.Event.values()) {
            Peers.listeners.addListener(peerListener, event);
        }

        Peers.listeners.addListener(netVolumeListener, Peers.Event.UPLOADED_VOLUME);
        Peers.listeners.addListener(netVolumeListener, Peers.Event.DOWNLOADED_VOLUME);

        autoPopOffEnabled = propertyService.getBoolean(Props.AUTO_POP_OFF_ENABLED);
        persistenceFailureBackoff = new PersistenceFailureBackoff(
                Math.max(1, propertyService.getInt(Props.BLOCK_PROCESS_THREAD_DELAY)),
                Math.max(1, propertyService.getInt(Props.PERSISTENCE_FAILURE_MAX_RETRY_DELAY)),
                Math.max(1, propertyService.getInt(Props.PERSISTENCE_FAILURE_POP_OFF_THRESHOLD)),
                () -> TimeUnit.NANOSECONDS.toMillis(System.nanoTime()));

        decoupledSync = propertyService.getBoolean(Props.SYNC_DECOUPLED_PIPELINE);
        // A fair lock lets the download thread in between two block pushes. A non-fair one lets the
        // importer take it again right away, so the download thread can wait for many pushes.
        blockImporterLock = new ReentrantReadWriteLock(decoupledSync);
        if (decoupledSync) {
            logger.info("Experimental decoupled sync pipeline enabled");
        }
        downloadedBlockAppender = new DownloadedBlockAppender(downloadCache, blockchain, blockService,
                Signum::getFluxCapacitor, Block::parseBlock, blockImporterLock, decoupledSync, clockDriftMonitor);
        parallelBlockFetcher = createParallelBlockFetcher(propertyService);
        chainedRoundDownloader = parallelBlockFetcher == null ? null
                : new ChainedRoundDownloader(parallelBlockFetcher, downloadedBlockAppender, downloadCache,
                        cacheHeight -> ParallelBlockFetcher.maxBlocksAhead(
                                Signum.getFluxCapacitor().getValue(FluxValues.POC_PLUS, cacheHeight),
                                blockchain.getHeight(), cacheHeight),
                        this::isDownloadStopRequested);

        oclVerify = propertyService.getBoolean(Props.GPU_ACCELERATION); // use GPU acceleration ?
        oclUnverifiedQueue = propertyService.getInt(Props.GPU_UNVERIFIED_QUEUE);

        trimDerivedTables = propertyService.getBoolean(Props.DB_TRIM_DERIVED_TABLES);
        genesisBlockId = Convert.parseUnsignedLong(
                propertyService.getString(Props.GENESIS_BLOCK_ID));

        blockListeners.addListener(block -> {
            if (block.getHeight() % 5000 == 0) {
                logger.info("processed block {}", block.getHeight());
            }
        }, Event.BLOCK_SCANNED);

        blockListeners.addListener(block -> {
            if (logSyncProgressToCsv || measurementActive) {
                long currentTime = System.currentTimeMillis();
                long deltaTime = currentTime - lastSyncLogTimestamp;

                lastSyncLogTimestamp = currentTime;
                accumulatedSyncTimeMs += deltaTime;

                // Use time-based check for more reliable sync status detection, especially at
                // startup.
                Date now = new Date(currentTime);
                long blockTime = Signum.getFluxCapacitor().getValue(FluxValues.BLOCK_TIME);
                Date blockDate = Convert.fromEpochTime(block.getTimestamp());
                int missingBlocks = (int) ((now.getTime() - blockDate.getTime()) / (blockTime * 1000));

                if (!isSyncingForLog.get() && missingBlocks > 10) {
                    isSyncingForLog.set(true);
                } else if (isSyncingForLog.get() && missingBlocks <= 1) {
                    isSyncingForLog.set(false);
                }

                if (isSyncingForLog.get()) {
                    accumulatedSyncInProgressTimeMs += deltaTime;
                }

                if (measurementActive) {
                    PerformanceStats stats = performanceStats.get();
                    // The stats might be null if the block is the very first one (genesis)
                    if (stats != null) {

                        int userTransactionCount = block.getTransactions().size();
                        int atTransactionCount = block.getAtTransactions().size();
                        int subscriptionTransactionCount = block.getSubscriptionTransactions().size();
                        int escrowTransactionCount = block.getEscrowTransactions().size();
                        int systemTransactionCount = atTransactionCount + subscriptionTransactionCount
                                + escrowTransactionCount;
                        int allTransactionCount = userTransactionCount + systemTransactionCount;
                        int atCount = 0;

                        if (block.getBlockAts() != null) {
                            try {
                                atCount = AtController.getATsFromBlock(block.getBlockAts()).size();
                            } catch (Exception e) {
                                // ignore, as this is for measurement only
                            }
                        }

                        Map<String, String> values = new HashMap<>();
                        values.put("Block_height", String.valueOf(block.getHeight()));
                        values.put("Block_timestamp[s]", String.valueOf(block.getTimestamp()));
                        values.put("Cumulative_difficulty", block.getCumulativeDifficulty().toString());
                        values.put("Accumulated_sync_in_progress_time[ms]",
                                String.valueOf(accumulatedSyncInProgressTimeMs));
                        values.put("Accumulated_sync_time[ms]", String.valueOf(accumulatedSyncTimeMs));
                        values.put("Push_block_time[ms]", String.valueOf(stats.totalTimeMs));
                        values.put("Validation_time[ms]", String.valueOf(stats.validationTimeMs));
                        values.put("Tx_loop_time[ms]", String.valueOf(stats.txLoopTimeMs));
                        values.put("Housekeeping_time[ms]", String.valueOf(stats.housekeepingTimeMs));
                        values.put("Tx_apply_time[ms]", String.valueOf(stats.txApplyTimeMs));
                        values.put("AT_time[ms]", String.valueOf(stats.atTimeMs));
                        values.put("Subscription_time[ms]", String.valueOf(stats.subscriptionTimeMs));
                        values.put("Block_apply_time[ms]", String.valueOf(stats.blockApplyTimeMs));
                        values.put("Commit_time[ms]", String.valueOf(stats.commitTimeMs));
                        values.put("Misc_time[ms]", String.valueOf(stats.miscTimeMs));
                        values.put("AT_count", String.valueOf(atCount));
                        values.put("User_transaction_count", String.valueOf(userTransactionCount));
                        values.put("All_transaction_count", String.valueOf(allTransactionCount));

                        String line = getCsvLine(syncMeasurementColumnNames, values);
                        measurementData.add(line);
                    }
                }
            }
            if (block.getHeight() % 5000 == 0) {
                logger.info("processed block {}", block.getHeight());
                if (logSyncProgressToCsv) {
                    writeSyncProgressLog(accumulatedSyncTimeMs, block.getHeight());
                }
                if (measurementActive) {
                    writeMeasurementLog();
                }
                // Db.analyzeTables(); no-op
            }
        }, Event.BLOCK_PUSHED);

        blockListeners.addListener(
                block -> transactionProcessor.revalidateUnconfirmedTransactions(),
                Event.BLOCK_PUSHED);

        blockListeners.addListener(
                block -> clockDriftMonitor.onBlockPushed(block.getId(), block.getHeight(), block.getTimestamp()),
                Event.BLOCK_PUSHED);

        addGenesisBlock();

        if (logSyncProgressToCsv) {
            initSyncProgressLogging();
        }
        if (measurementActive) {
            initMeasurementLogging();
        }

        if (trimDerivedTables) {
            if (blockchain.getHeight() < Constants.MAX_ROLLBACK * 10) {
                currentTrimHeight.set(0);
            } else {
                // Undefined trim height
                currentTrimHeight.set(-1);
            }
            lastTrimHeight.set(0);
        }

        if (Boolean.FALSE.equals(propertyService.getBoolean(Props.DB_SKIP_CHECK))
                && checkDatabaseState() != 0) {
            logger.warn("Database is inconsistent,"
                    + "try to pop off to block height {} or sync from empty.",
                    getMinRollbackHeight());
        }

        Runnable getMoreBlocksThread = new Runnable() {
            private JsonElement getCumulativeDifficultyRequest;

            private boolean peerHasMore;

            // decoupled sync: the importer read lock is held for a whole batch of downloaded blocks
            private boolean holdsImporterBatchLock;

            private void lockImporterForBatch() {
                if (decoupledSync) {
                    blockImporterLock.readLock().lock();
                    holdsImporterBatchLock = true;
                }
            }

            private void releaseImporterBatchLock() {
                if (holdsImporterBatchLock) {
                    holdsImporterBatchLock = false;
                    blockImporterLock.readLock().unlock();
                }
            }

            @Override
            public void run() {
                if (propertyService.getBoolean(Props.DEV_OFFLINE)) {
                    return;
                }
                if (getCumulativeDifficultyRequest == null) {
                    JsonObject request = new JsonObject();
                    request.addProperty("requestType", "getCumulativeDifficulty");
                    getCumulativeDifficultyRequest = JSON.prepareRequest(request);
                }
                while (!Thread.currentThread().isInterrupted() && ThreadPool.running.get()) {
                    try {

                        if (getMoreBlocksPause.get() || getMoreBlocksAutoPause.get()) {
                            return;
                        }

                        if (!getMoreBlocks.get()) {
                            return;
                        }

                        if (downloadCache.isFull()) {
                            return;
                        }

                        getMoreBlocksLock.writeLock().lock();
                        try {

                            // Keep the download cache below the rollback limit
                            int cacheHeight = downloadCache.getLastBlock().getHeight();
                            if (Signum.getFluxCapacitor().getValue(FluxValues.POC_PLUS, cacheHeight)
                                    && cacheHeight - blockchain.getHeight() > Constants.MAX_ROLLBACK / 2) {
                                logger.debug("GetMoreBlocks, skip download, wait for other threads to catch up");
                                return;
                            }

                            peerHasMore = true;
                            BigInteger curCumulativeDifficulty = downloadCache.getCumulativeDifficulty();
                            BetterPeerSearch.Feeder feeder = betterPeerSearch(getCumulativeDifficultyRequest)
                                    .find(curCumulativeDifficulty);
                            if (feeder == null) {
                                return; // frees the download lock, the thread tries again on its next run
                            }
                            Peer peer = feeder.peer();
                            int feederHeight = feeder.height();

                            logger.trace("Got a better cumulative difficulty {} than current {}.",
                                    feeder.cumulativeDifficulty(), curCumulativeDifficulty);

                            long commonBlockId = genesisBlockId;
                            long cacheLastBlockId = downloadCache.getLastBlockId();

                            // Before query where to add blocks, ensure that the cache is not empty.
                            if (downloadCache.getLastBlock() == null) {
                                downloadCache.resetCache();
                                return;
                            }
                            // Now we will find the highest common block between ourself and our peer
                            if (cacheLastBlockId != genesisBlockId) {
                                commonBlockId = getCommonMilestoneBlockId(peer);
                                if (commonBlockId == 0 || !peerHasMore) {
                                    logger.debug("We could not get a common milestone block from peer.");
                                    return;
                                }
                            }

                            // unlocking cache for writing.
                            // This must be done before we query where to add blocks.
                            // We sync the cache in event of pop off
                            synchronized (BlockchainProcessorImpl.this.downloadCache) {
                                downloadCache.unlockCache();
                            }

                            /*
                             * if we did not get the last block in chain as common block we will be
                             * downloading a
                             * fork. however if it is to far off we cannot process it anyway. canBeFork will
                             * check
                             * where in chain this common block is fitting and return true if it is worth to
                             * continue.
                             */
                            boolean saveInCache = true;
                            if (commonBlockId != cacheLastBlockId) {
                                if (downloadCache.canBeFork(commonBlockId)) {
                                    // the fork is not that old. Lets see if we can get more precise.
                                    commonBlockId = getCommonBlockId(peer, commonBlockId);
                                    if (commonBlockId == 0 || !peerHasMore) {
                                        logger.debug("Trying to get a more precise common block resulted in an error.");
                                        return;
                                    }
                                    saveInCache = false;
                                    downloadCache.resetForkBlocks();
                                } else {
                                    if (logger.isDebugEnabled()) {
                                        logger.debug("A peer wants to feed us a fork that is more than "
                                                + Constants.MAX_ROLLBACK + " blocks old.");
                                    }
                                    peer.blacklist("feeding us a too old fork");
                                    return;
                                }
                            }

                            List<ParallelBlockFetcher.Segment> parallelSegments = fetchInParallel(peer, saveInCache,
                                    commonBlockId, curCumulativeDifficulty, feederHeight);
                            if (isShutdown.get()) {
                                return; // no fallback request while shutting down
                            }
                            JsonArray nextBlocks = null;
                            if (parallelSegments.isEmpty()) {
                                nextBlocks = getNextBlocks(peer, commonBlockId);
                                if (nextBlocks == null || nextBlocks.isEmpty()) {
                                    logger.debug("Peer did not feed us any blocks");
                                    return;
                                }
                            }

                            // download blocks from peer
                            Block lastBlock = downloadCache.getBlock(commonBlockId);
                            if (lastBlock == null) {
                                logger.info("Error: lastBlock is null, resetting cache.");
                                downloadCache.resetCache();
                                continue; // Re-evaluate state in the next loop
                            }
                            List<ParallelBlockFetcher.Segment> segments = parallelSegments.isEmpty()
                                    ? List.of(new ParallelBlockFetcher.Segment(peer, lastBlock.getHeight(), nextBlocks))
                                    : parallelSegments;

                            // Without the decoupled pipeline, the read lock is taken per block, and with
                            // a non-fair lock each block can wait for several block pushes.
                            lockImporterForBatch();
                            DownloadedBlockAppender.Result appended = downloadedBlockAppender.append(segments,
                                    lastBlock, saveInCache);
                            if (appended.unlinkedHelper() != null && parallelBlockFetcher != null) {
                                parallelBlockFetcher.skipHelper(appended.unlinkedHelper());
                            }
                            if (appended.stopped()) {
                                return;
                            }
                            // the fork processor below pushes blocks, keep the importer free for that
                            releaseImporterBatchLock();
                            if (chainedRoundDownloader != null
                                    && ChainedRoundDownloader.appliesTo(saveInCache, !parallelSegments.isEmpty())) {
                                // follow-up rounds from the new tip without the handshake
                                appended = chainedRoundDownloader.continueAfter(peer, feederHeight, segments,
                                        appended, () -> lockImporterForBatch(), () -> releaseImporterBatchLock());
                                if (appended.stopped()) {
                                    return;
                                }
                            }
                            lastBlock = appended.lastBlock();

                            if (logger.isTraceEnabled()) {
                                logger.trace("Unverified blocks: {}", downloadCache.getUnverifiedSize());
                                logger.trace("Blocks in cache: {}", downloadCache.size());
                                logger.trace("Bytes in cache: {}", downloadCache.getBlockCacheSize());
                            }
                            if (!saveInCache) {
                                /*
                                 * Since we cannot rely on peers reported cumulative difficulty we do
                                 * a final check to see that the CumulativeDifficulty actually is bigger
                                 * before we do a popOff and switch chain.
                                 */
                                if (lastBlock.getCumulativeDifficulty().compareTo(curCumulativeDifficulty) < 0) {
                                    peer.blacklist(
                                            "peer claimed to have bigger cumulative difficulty but in reality it did not.");
                                    downloadCache.resetForkBlocks();
                                    break;
                                }
                                forkProcessor.process(peer, downloadCache.getForkList(), commonBlockId);
                                blockListeners.notify(null, Event.FORK_CACHE_CHANGED);
                            }

                        } catch (SignumException.StopException e) {
                            logger.info("Blockchain download stopped: {}", e.getMessage());
                        } catch (InterruptedException ignored) {
                            // shutting down
                        } catch (Exception e) {
                            logger.info("Error in blockchain download thread", e);
                        } finally {
                            releaseImporterBatchLock();
                            getMoreBlocksLock.writeLock().unlock();
                        } // end second try
                    } catch (Exception t) {
                        logger.info("CRITICAL ERROR. PLEASE REPORT TO THE DEVELOPERS.\n" + t.toString(), t);
                        System.exit(1);
                    } // end first try
                } // end while
            }

            private long getCommonMilestoneBlockId(Peer peer) throws InterruptedException {

                String lastMilestoneBlockId = null;

                while (!Thread.currentThread().isInterrupted() && ThreadPool.running.get()) {
                    JsonObject milestoneBlockIdsRequest = new JsonObject();
                    milestoneBlockIdsRequest.addProperty("requestType", "getMilestoneBlockIds");
                    if (lastMilestoneBlockId == null) {
                        milestoneBlockIdsRequest.addProperty("lastBlockId",
                                Convert.toUnsignedLong(downloadCache.getLastBlockId()));
                    } else {
                        milestoneBlockIdsRequest.addProperty("lastMilestoneBlockId", lastMilestoneBlockId);
                    }

                    JsonObject response = peer.send(JSON.prepareRequest(milestoneBlockIdsRequest));
                    if (response == null) {
                        logger.debug("Got null response in getCommonMilestoneBlockId");
                        return 0;
                    }
                    JsonArray milestoneBlockIds = JSON.getAsJsonArray(response.get("milestoneBlockIds"));
                    if (milestoneBlockIds == null) {
                        logger.debug("MilestoneArray is null");
                        return 0;
                    }
                    if (milestoneBlockIds.size() == 0) {
                        return genesisBlockId;
                    }
                    // prevent overloading with blockIds
                    if (milestoneBlockIds.size() > 20) {
                        peer.blacklist("obsolete or rogue peer sends too many milestoneBlockIds");
                        return 0;
                    }
                    if (Boolean.TRUE.equals(JSON.getAsBoolean(response.get("last")))) {
                        peerHasMore = false;
                    }

                    for (JsonElement milestoneBlockId : milestoneBlockIds) {
                        long blockId = Convert.parseUnsignedLong(JSON.getAsString(milestoneBlockId));

                        if (downloadCache.hasBlock(blockId)) {
                            if (lastMilestoneBlockId == null && milestoneBlockIds.size() > 1) {
                                peerHasMore = false;
                                logger.debug("Peer dont have more (cache)");
                            }
                            return blockId;
                        }
                        lastMilestoneBlockId = JSON.getAsString(milestoneBlockId);
                    }
                }
                throw new InterruptedException("interrupted");
            }

            private long getCommonBlockId(Peer peer, long commonBlockId) throws InterruptedException {

                while (!Thread.currentThread().isInterrupted() && ThreadPool.running.get()) {
                    JsonObject request = new JsonObject();
                    request.addProperty("requestType", "getNextBlockIds");
                    request.addProperty("blockId", Convert.toUnsignedLong(commonBlockId));
                    JsonObject response = peer.send(JSON.prepareRequest(request));
                    if (response == null) {
                        return 0;
                    }
                    JsonArray nextBlockIds = JSON.getAsJsonArray(response.get("nextBlockIds"));
                    if (nextBlockIds == null || nextBlockIds.size() == 0) {
                        return 0;
                    }
                    // prevent overloading with blockIds
                    if (nextBlockIds.size() > 1440) {
                        peer.blacklist("obsolete or rogue peer sends too many nextBlocks");
                        return 0;
                    }

                    for (JsonElement nextBlockId : nextBlockIds) {
                        long blockId = Convert.parseUnsignedLong(JSON.getAsString(nextBlockId));
                        if (!downloadCache.hasBlock(blockId)) {
                            return commonBlockId;
                        }
                        commonBlockId = blockId;
                    }
                }

                throw new InterruptedException("interrupted");
            }

            private JsonArray getNextBlocks(Peer peer, long curBlockId) {

                JsonObject request = new JsonObject();
                request.addProperty("requestType", "getNextBlocks");
                request.addProperty("blockId", Convert.toUnsignedLong(curBlockId));
                if (logger.isDebugEnabled()) {
                    logger.debug("Getting next Blocks after {} from {}", Convert.toUnsignedLong(curBlockId),
                            peer.getPeerAddress());
                }
                JsonObject response = peer.send(JSON.prepareRequest(request));
                if (response == null) {
                    return null;
                }

                JsonArray nextBlocks = JSON.getAsJsonArray(response.get("nextBlocks"));
                if (nextBlocks == null) {
                    return null;
                }
                // prevent overloading with blocks
                if (nextBlocks.size() > 1440) {
                    peer.blacklist("obsolete or rogue peer sends too many nextBlocks");
                    return null;
                }
                logger.debug("Got {} blocks after {} from {}", nextBlocks.size(), curBlockId, peer.getPeerAddress());
                return nextBlocks;

            }
        };
        threadPool.scheduleThread("GetMoreBlocks", getMoreBlocksThread,
                propertyService.getInt(Props.BLOCK_PROCESS_THREAD_DELAY),
                TimeUnit.MILLISECONDS);
        /* this should fetch first block in cache */
        // resetting cache because we have blocks that cannot be processed.
        // pushblock removes the block from cache.
        Runnable blockImporterThread = () -> {
            while (!Thread.interrupted() && ThreadPool.running.get() && downloadCache.size() > 0) {
                if (blockImporterPause.get() || blockImporterAutoPause.get()
                        || !persistenceFailureBackoff.isRetryDue()) {
                    return;
                }
                if (decoupledSync) {
                    syncPreVerifier.preVerifyNextBlock();
                }
                blockImporterLock.writeLock().lock();
                try {

                    Block lastBlock = blockchain.getLastBlock();
                    Long lastId = lastBlock.getId();
                    Block currentBlock = downloadCache.getNextBlock(lastId); /*
                                                                              * this should fetch first block in
                                                                              * cache
                                                                              */
                    if (currentBlock == null || currentBlock.getHeight() != (lastBlock.getHeight() + 1)) {
                        if (logger.isDebugEnabled()) {
                            logger.debug("cache is reset due to orphaned block(s). CacheSize: {}",
                                    downloadCache.size());
                        }
                        // resetting cache because we have blocks that cannot be processed.
                        downloadCache.resetCache();
                        break;
                    }
                    try {
                        if (!currentBlock.isVerified()) {
                            downloadCache.removeUnverified(currentBlock.getId());
                            blockService.preVerify(currentBlock, lastBlock);
                            logger.debug("block was not preverified");
                        }
                        pushBlock(currentBlock); // pushblock removes the block from cache.
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    } catch (BlockNotAcceptedException e) {
                        logBlockNotAccepted(logger, e);
                        blacklistClean(currentBlock, e, "found invalid pull/push data during importing the block");
                        if (isPopOffReason(e)) {
                            autoPopOff(currentBlock.getHeight());
                        }
                        break;
                    }
                } catch (BlockNotPersistedException exception) {
                    // pushBlock already restored the chain state and logged the failure
                    if (!exception.isTransient() && persistenceFailureBackoff.isPopOffDue()) {
                        autoPopOff(exception.getHeight());
                    }
                    break;
                } catch (Exception exception) {
                    if (BlockPushRecovery.isSqliteBusy(exception)) {
                        logger.warn("SQLite busy, trying again later...");
                        break;
                    } else if (BlockPushRecovery.isDatabaseError(exception)) {
                        logger.error("Database error in blockImporterThread", exception);
                        break;
                    } else {
                        exception.printStackTrace();
                        logger.error("Uncaught exception in blockImporterThread", exception);
                    }
                } finally {
                    blockImporterLock.writeLock().unlock();
                }
            }
        };
        threadPool.scheduleThread("ImportBlocks", blockImporterThread,
                propertyService.getInt(Props.BLOCK_PROCESS_THREAD_DELAY),
                TimeUnit.MILLISECONDS);

        // Is there anything to verify
        // should we use Ocl?
        // is Ocl ready ?
        // verify using java
        Runnable pocVerificationThread = () -> {
            boolean verifyWithOcl;
            int queueThreshold = oclVerify ? oclUnverifiedQueue : 0;

            while (!Thread.interrupted() && ThreadPool.running.get()) {
                int unVerified = downloadCache.getUnverifiedSize();
                if (unVerified > queueThreshold) { // Is there anything to verify
                    verifyWithOcl = tryUseOcl(unVerified, oclVerify, oclUnverifiedQueue, gpuUsage,
                            OCLPoC::getMaxItems);
                    if (verifyWithOcl) {
                        int pocVersion;
                        int pos = 0;
                        HashMap<Block, Block> blocks = new HashMap<>();
                        pocVersion = downloadCache.getPocVersion(downloadCache.getUnverifiedBlockIdFromPos(0));
                        while (!Thread.interrupted() && ThreadPool.running.get()
                                && (downloadCache.getUnverifiedSize() - 1) > pos
                                && blocks.size() < OCLPoC.getMaxItems()) {
                            long blockId = downloadCache.getUnverifiedBlockIdFromPos(pos);
                            if (downloadCache.getPocVersion(blockId) != pocVersion) {
                                break;
                            }
                            Block block = downloadCache.getBlock(blockId);
                            Block prevBlock = downloadCache.getBlock(block.getPreviousBlockId());
                            if (prevBlock == null) {
                                prevBlock = blockchain.getBlock(block.getPreviousBlockId());
                            }
                            blocks.put(block, prevBlock);
                            pos += 1;
                        }
                        try {
                            OCLPoC.validatePoC(blocks, pocVersion, blockService);
                            downloadCache.removeUnverifiedBatch(blocks.keySet());
                        } catch (OCLPoC.PreValidateFailException e) {
                            logger.info(e.toString(), e);
                            blacklistClean(e.getBlock(), e,
                                    "found invalid pull/push data during processing the pocVerification");
                        } catch (OCLPoC.OCLCheckerException e) {
                            logger.info("Open CL error. slow verify will occur for the next " + oclUnverifiedQueue
                                    + " Blocks", e);
                        } catch (Exception e) {
                            logger.info("Unspecified Open CL error: ", e);
                        } finally {
                            gpuUsage.release();
                        }
                    } else if (verifyBatchSize > 1) { // verify using java, scoops in one batch
                        try {
                            syncPreVerifier.preVerifyBatch(verifyBatchSize);
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                        }
                    } else { // verify using java
                        try {
                            Block block = downloadCache.getFirstUnverifiedBlock();
                            Block prevBlock = downloadCache.getBlock(block.getPreviousBlockId());
                            if (prevBlock == null) {
                                prevBlock = blockchain.getBlock(block.getPreviousBlockId());
                            }
                            blockService.preVerify(block, prevBlock);
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                        } catch (BlockNotAcceptedException e) {
                            logger.error("Block failed to preverify: ", e);
                        }
                    }
                } else {
                    // nothing to verify right now
                    return;
                }
            }
        };
        if (propertyService.getBoolean(Props.GPU_ACCELERATION)) {
            logger.debug("Starting preverifier thread in Open CL mode.");
            threadPool.scheduleThread("VerifyPoc", pocVerificationThread,
                    propertyService.getInt(Props.BLOCK_PROCESS_THREAD_DELAY),
                    TimeUnit.MILLISECONDS);
        } else {
            logger.debug("Starting preverifier thread in CPU mode.");
            threadPool.scheduleThreadCores(pocVerificationThread,
                    propertyService.getInt(Props.BLOCK_PROCESS_THREAD_DELAY),
                    TimeUnit.MILLISECONDS);
        }
    }

    @Override
    public void onQueueStatusUpdated(QueueStatus newStatus) {
        queueStatus.set(newStatus);
        blockListeners.notify(null, Event.QUEUE_STATUS_CHANGED);
    }

    private void updateAndFireNetVolume() {
        List<Peer> peersList = Peers.getActivePeers();
        long sumUploadedVolume = 0;
        long sumDownloadedVolume = 0;
        for (Peer peer : peersList) {
            sumUploadedVolume += peer.getUploadedVolume();
            sumDownloadedVolume += peer.getDownloadedVolume();
        }
        this.uploadedVolume.set(sumUploadedVolume);
        this.downloadedVolume.set(sumDownloadedVolume);
        blockListeners.notify(null, Event.NET_VOLUME_CHANGED);
    }

    /**
     * @return true if block downloads must stop: shutdown, a manual pause, an automatic pause (trim,
     *     pop-off, database checks) or downloads switched off. The download loop checks the same
     *     conditions between rounds; chained rounds check them before each round.
     */
    boolean isDownloadStopRequested() {
        return isShutdown.get() || getMoreBlocksPause.get() || getMoreBlocksAutoPause.get() || !getMoreBlocks.get();
    }

    private ParallelBlockFetcher createParallelBlockFetcher(PropertyService propertyService) {
        int peers = propertyService.getInt(Props.SYNC_PARALLEL_DOWNLOAD_PEERS);
        if (!propertyService.getBoolean(Props.SYNC_PARALLEL_DOWNLOAD) || peers <= 1) {
            return null;
        }
        int blocksPerPeer = propertyService.getInt(Props.SYNC_PARALLEL_DOWNLOAD_BLOCKS_PER_PEER);
        long timeoutMs = 2L * (propertyService.getInt(Props.P2P_TIMEOUT_CONNECT_MS)
                + propertyService.getInt(Props.P2P_TIMEOUT_READ_MS));
        logger.info("Parallel block download enabled: {} peers, {} blocks per peer", peers, blocksPerPeer);
        return new ParallelBlockFetcher(new ConnectedDownloadPeers(propertyService, Signum::getFluxCapacitor),
                peers, blocksPerPeer, timeoutMs);
    }

    /**
     * Downloads the next blocks from several peers at the same time, if the round qualifies.
     *
     * @return the segments in height order, or an empty list to use the single-peer download
     */
    private List<ParallelBlockFetcher.Segment> fetchInParallel(Peer feeder, boolean saveInCache, long commonBlockId,
            BigInteger ourCumulativeDifficulty, int feederHeight) throws InterruptedException {
        if (parallelBlockFetcher == null) {
            return List.of();
        }
        // the height of the block the segments must link to; the cache tip may have moved since
        Block commonBlock = downloadCache.getBlock(commonBlockId);
        if (commonBlock == null) {
            return List.of();
        }
        int cacheHeight = commonBlock.getHeight();
        if (!parallelBlockFetcher.isApplicable(saveInCache, cacheHeight, feederHeight)) {
            return List.of();
        }
        boolean pocPlus = Signum.getFluxCapacitor().getValue(FluxValues.POC_PLUS, cacheHeight);
        return parallelBlockFetcher.fetch(feeder, ourCumulativeDifficulty, cacheHeight, feederHeight,
                ParallelBlockFetcher.maxBlocksAhead(pocPlus, blockchain.getHeight(), cacheHeight));
    }

    private void blacklistClean(Block block, Exception e, String description) {
        logger.debug("Blacklisting peer and cleaning cache queue");
        if (block == null) {
            return;
        }
        Peer peer = block.getPeer();
        if (peer != null) {
            peer.blacklist(e, description);
        }
        downloadCache.resetCache();
        logger.debug("Blacklisted peer and cleaned queue");
    }

    /**
     * Only a block that passed the signature checks and then failed may point to a problem with the
     * blocks this node already has, for example a transaction that does not fit the node's state.
     * <ul>
     * <li>An out-of-order block, for example one with a timestamp ahead of this node's clock, says
     * nothing about them: popping them off does not help, and with a clock that runs behind it would
     * happen for every new block.</li>
     * <li>Anyone can make an unauthenticated block without mining: it would let any peer pop off the
     * node's blocks.</li>
     * </ul>
     */
    static boolean isPopOffReason(BlockNotAcceptedException e) {
        return !(e instanceof BlockOutOfOrderException || e instanceof UnauthenticatedBlockException);
    }

    private void autoPopOff(int height) {
        if (!autoPopOffEnabled) {
            logger.warn(
                    "Not automatically popping off as it is disabled via properties. If your node becomes stuck you will need to manually pop off.");
            return;
        }
        synchronized (transactionProcessor.getUnconfirmedTransactionsSyncObj()) {
            logger.warn("Auto popping off as failed to push block");
            if (height != autoPopOffLastStuckHeight) {
                autoPopOffLastStuckHeight = height;
                autoPopOffNumberOfBlocks = 0;
            }
            if (autoPopOffNumberOfBlocks == 0) {
                logger.warn("Not popping anything off as this was the first failure at this height");
            } else {
                logger.warn("Popping off {} blocks due to previous failures to push this block",
                        autoPopOffNumberOfBlocks);
                popOffTo(blockchain.getHeight() - autoPopOffNumberOfBlocks);
            }
            autoPopOffNumberOfBlocks++;
        }
    }

    private void writeSystemInfo(PrintWriter writer) {
        try {
            writer.println("Property;Value");
            writer.println("Signum Version;" + Signum.VERSION);
            try {
                writer.println("Hostname;" + java.net.InetAddress.getLocalHost().getHostName());
            } catch (java.net.UnknownHostException e) {
                writer.println("Hostname;Unknown");
            }
            writer.println("OS Name;" + System.getProperty("os.name"));
            writer.println("OS Version;" + System.getProperty("os.version"));
            writer.println("OS Architecture;" + System.getProperty("os.arch"));
            writer.println("Java Version;" + System.getProperty("java.version"));
            writer.println("Available Processors;" + Runtime.getRuntime().availableProcessors());
            long maxMemoryMb = Runtime.getRuntime().maxMemory() / (1024 * 1024);
            writer.println("Max Memory (MB);" + maxMemoryMb);
            try {
                OperatingSystemMXBean osBean = (OperatingSystemMXBean) ManagementFactory.getOperatingSystemMXBean();
                long totalMemoryBytes = osBean.getTotalMemorySize();
                writer.println("Total RAM (MB);" + (totalMemoryBytes / (1024 * 1024)));
            } catch (Exception e) {
                writer.println("Total RAM (MB);N/A");
            }

            String dbUrl = propertyService.getString(Props.DB_URL);
            String dbType = "unknown";
            if (dbUrl != null) {
                if (dbUrl.contains(":sqlite:")) {
                    dbType = "SQLite";
                } else if (dbUrl.contains(":mariadb:")) {
                    dbType = "MariaDB";
                } else if (dbUrl.contains(":postgresql:")) {
                    dbType = "PostgreSQL";
                }
            }
            writer.println("Database Type;" + dbType);

            String dbUsername = propertyService.getString(Props.DB_USERNAME);
            String dbPassword = propertyService.getString(Props.DB_PASSWORD);
            try (Connection con = DriverManager.getConnection(dbUrl, dbUsername, dbPassword)) {
                DatabaseMetaData metaData = con.getMetaData();
                writer.println("Database Version;" + metaData.getDatabaseProductVersion());
            } catch (SQLException e) {
                writer.println("Database Version;N/A");
                logger.warn("Could not get database version", e);
            }
            writer.println(";;"); // Separator line
        } catch (Exception e) {
            logger.error("Failed to write system info to log", e);
        }
    }

    // Init shutdown flags in case of restart node
    public void initShudown() {
        isShutdown.set(false);
        getMoreBlocksAutoPause.set(false);
        blockImporterAutoPause.set(false);
        getMoreBlocksLock.writeLock().unlock();
        blockImporterLock.writeLock().unlock();
    }

    private boolean isHeaderValidAndOrdered(String[] fileColumns, String[] requiredColumns) {
        if (fileColumns == null || requiredColumns == null) {
            return false;
        }
        if (fileColumns.length != requiredColumns.length) {
            logger.warn("Header column count mismatch. Expected: {}, Found: {}", requiredColumns.length,
                    fileColumns.length);
            return false;
        }
        for (int i = 0; i < requiredColumns.length; i++) {
            if (!fileColumns[i].trim().equalsIgnoreCase(requiredColumns[i].trim())) {
                logger.warn("Header column mismatch at index {}. Expected: '{}', Found: '{}'", i, requiredColumns[i],
                        fileColumns[i]);
                return false; // Check for order and name (case-insensitive)
            }
        }
        return true;
    }

    private void initSyncProgressLogging() {
        Map<String, Integer> colMap = new HashMap<>();
        File file = new File(this.syncProgressLogFilename);
        boolean fileExistsAndHasContent = file.exists() && file.length() > 0;

        if (fileExistsAndHasContent) {
            try (BufferedReader reader = Files.newBufferedReader(Paths.get(this.syncProgressLogFilename))) {
                String line;
                String headerLine = null;
                String lastLine = null;
                int lineCounter = 0;
                String[] readColumnNames = null;
                final int maxHeaderSearchLines = 100;
                while ((line = reader.readLine()) != null) {
                    if (headerLine == null) {
                        lineCounter++;
                        if (line.contains("Block_height")) {
                            headerLine = line;
                            readColumnNames = headerLine.trim().split(";");
                            for (int i = 0; i < readColumnNames.length; i++) {
                                colMap.put(readColumnNames[i].trim().toLowerCase(), i);
                            }
                        } else if (lineCounter >= maxHeaderSearchLines) {
                            logger.warn("CSV header not found in {}. The file might be corrupt. Re-initializing.",
                                    this.syncProgressLogFilename);
                            fileExistsAndHasContent = false;
                            break;
                        }
                    } else {
                        lastLine = line;
                    }
                }

                boolean isHeaderValid = isHeaderValidAndOrdered(readColumnNames, this.syncProgressColumnNames);

                if (isHeaderValid) {
                    Integer syncInProgressIndex = colMap.get("accumulated_sync_in_progress_time[s]");
                    Integer syncTimeIndex = colMap.get("accumulated_sync_time[s]");
                    if (lastLine != null) {
                        String[] parts = lastLine.split(";");
                        if (parts.length > Math.max(syncInProgressIndex, syncTimeIndex)) {
                            this.accumulatedSyncInProgressTimeMs = Long.parseLong(parts[syncInProgressIndex].trim())
                                    * 1000;
                            this.accumulatedSyncTimeMs = Long.parseLong(parts[syncTimeIndex].trim()) * 1000;
                            logger.info("Reading sync progress from {}:", this.syncProgressLogFilename);
                            logger.info("Accumulated Sync In Progress Time: {}s ({})",
                                    this.accumulatedSyncInProgressTimeMs / 1000,
                                    DurationFormatter.format(this.accumulatedSyncInProgressTimeMs));
                            logger.info("Accumulated Sync Time: {}s ({})", this.accumulatedSyncTimeMs / 1000,
                                    DurationFormatter.format(this.accumulatedSyncTimeMs));
                            if (readColumnNames != null) {
                                this.syncProgressColumnNames = readColumnNames;
                            }
                        } else {
                            logger.warn(
                                    "CSV last line does not have expected number of columns in {}. The file might be corrupt. Re-initializing.",
                                    this.syncProgressLogFilename);
                            fileExistsAndHasContent = false;
                        }
                    } else {
                        this.accumulatedSyncInProgressTimeMs = 0;
                        this.accumulatedSyncTimeMs = 0;
                        if (readColumnNames != null) {
                            this.syncProgressColumnNames = readColumnNames;
                        }
                    }
                } else {
                    logger.warn(
                            "CSV header mismatch in {}. Re-initializing.",
                            this.syncProgressLogFilename);
                    fileExistsAndHasContent = false;
                }
            } catch (IOException | NumberFormatException e) {
                logger.error("Failed to read or parse log file: {}. Re-initializing.", this.syncProgressLogFilename, e);
                fileExistsAndHasContent = false;
            }
        }

        if (!fileExistsAndHasContent) {
            try (PrintWriter writer = new PrintWriter(new FileWriter(file, false))) {
                logger.info("Creating log file: {}", this.syncProgressLogFilename);
                try {
                    writeSystemInfo(writer);
                } catch (Exception e) {
                    logger.error("Failed to write system info to {}", this.syncProgressLogFilename, e);
                }
                /*
                 * The file starts with a block of system information (Property;Value).
                 * The file contains periodic sync progress updates.
                 *
                 * Header:
                 * Block_height;Accumulated_sync_in_progress_time[s];Accumulated_sync_time[s]
                 * Block_height - Current block height.
                 * Accumulated_sync_in_progress_time[s] - Time spent in sync mode.
                 * Accumulated_sync_time[s] - Total time since start of node.
                 */
                writer.println(String.join(";", syncProgressColumnNames));
                writer.println(blockchain.getHeight() + ";0;0");
                this.accumulatedSyncInProgressTimeMs = 0;
                this.accumulatedSyncTimeMs = 0;
            } catch (IOException e) {
                logger.error("Failed to create or re-initialize log file: {}", this.syncProgressLogFilename, e);
            }
        }
        this.lastSyncLogTimestamp = System.currentTimeMillis();
    }

    private void initMeasurementLogging() {
        if (this.measurementDir == null) {
            return;
        }

        int fileIndex = 1;
        File file;
        // Find the latest existing file
        while (true) {
            String filename = String.format("sync_measurement_%03d.csv", fileIndex);
            File nextFile = new File(Paths.get(this.measurementDir, filename).toString());
            if (!nextFile.exists()) {
                break;
            }
            fileIndex++;
        }

        // If we found at least one file, we'll use the last one found.
        // Otherwise, we'll create the first one.
        if (fileIndex > 1) {
            fileIndex--; // Use the last existing index
        }

        String currentFilename = String.format("sync_measurement_%03d.csv", fileIndex);
        this.syncMeasurementLogFilename.set(Paths.get(this.measurementDir, currentFilename).toString());
        file = new File(this.syncMeasurementLogFilename.get());

        boolean fileExistsAndHasContent = file.exists() && file.length() > 0;

        if (fileExistsAndHasContent) {
            try (BufferedReader reader = Files.newBufferedReader(file.toPath())) {
                String line;
                String headerLine = null;
                int lineCounter = 0;
                String[] readColumnNames = null;
                final int maxHeaderSearchLines = 100;
                while ((line = reader.readLine()) != null) {
                    lineCounter++;
                    if (line.contains("Block_height")) {
                        headerLine = line;
                        readColumnNames = headerLine.trim().split(";");
                        break;
                    } else if (lineCounter >= maxHeaderSearchLines) {
                        logger.warn("CSV header not found in {}. The file might be corrupt. Re-initializing.",
                                this.syncMeasurementLogFilename.get());
                        fileExistsAndHasContent = false;
                        break;
                    }
                }
                if (fileExistsAndHasContent) {
                    boolean isHeaderValid = isHeaderValidAndOrdered(readColumnNames, this.syncMeasurementColumnNames);
                    if (isHeaderValid) {
                        this.syncMeasurementColumnNames = readColumnNames;
                    } else {
                        logger.warn("CSV header mismatch in {}. Re-initializing.",
                                this.syncMeasurementLogFilename.get());
                        fileExistsAndHasContent = false;
                    }
                }
            } catch (IOException e) {
                logger.error("Failed to read or parse log file: {}. Re-initializing.",
                        this.syncMeasurementLogFilename.get(), e);
                fileExistsAndHasContent = false;
            }
        }

        if (!fileExistsAndHasContent) {
            try (PrintWriter writer = new PrintWriter(new FileWriter(file, false))) {
                logger.info("Creating log file: {}", this.syncMeasurementLogFilename.get());
                try {
                    writeSystemInfo(writer);
                } catch (Exception e) {
                    logger.error("Failed to write system info to {}", this.syncMeasurementLogFilename.get(), e);
                }
                /*
                 * The file starts with a block of system information (Property;Value).
                 * The file contains detailed timing measurements for each pushed block during
                 * synchronization.
                 *
                 * Header:
                 * Block_height;Block_timestamp[s];Cumulative_difficulty;
                 * Accumulated_sync_in_progress_time[ms];
                 * Accumulated_sync_time[ms];Push_block_time[ms];Db_time[ms];At_time[ms];
                 * Transaction_count
                 * Block_height - Height of the pushed block.
                 * Block_timestamp[s] - Block timestamp of the pushed block (UTC) in seconds
                 * since epoch (yyyy.mm.dd.) 2014.08.11. 02:00:00 (UTC).
                 * Cumulative_difficulty - Cumulative difficulty of the pushed block.
                 * Accumulated_sync_in_progress_time[ms] - Time spent in sync mode in
                 * milliseconds.
                 * Accumulated_sync_time[ms] - Total time since start of node in milliseconds
                 * Push_block_time[ms] - Time taken to push the block in milliseconds.
                 * Validation_time[ms] - Time for block and signature validation.
                 * Tx_loop_time[ms] - Time for transaction validation loop.
                 * Housekeeping_time[ms] - Time for intermediate tasks (re-queue, add block,
                 * etc.).
                 * Tx_apply_time[ms] - Time to apply transaction state changes in memory.
                 * AT_time[ms] - Time taken for Automated Transactions processing.
                 * Subscription_time[ms] - Time for subscription processing.
                 * Block_apply_time[ms] - Time for block-level changes (rewards, etc.).
                 * Commit_time[ms] - Time to commit changes to the database disk.
                 * Misc_time[ms] - The difference between total push time and
                 * the sum of timing components that are individually and explicitly measured
                 * in the push block process.
                 * AT_count - Number of Automated Transactions executed in the pushed block.
                 * User_transaction_count - Number of user-submitted transactions in the pushed
                 * block.
                 * All_transaction_count - Total number of all transactions (including
                 * system generated) in the pushed block.
                 */
                writer.println(String.join(";", syncMeasurementColumnNames));
            } catch (IOException e) {
                logger.error("Failed to create or re-initialize log file: {}", this.syncMeasurementLogFilename.get(),
                        e);
            }
        }

        File trimLogFile = new File(this.dbTrimLogFilename);
        if (!trimLogFile.exists()) {
            try (PrintWriter writer = new PrintWriter(new FileWriter(trimLogFile, false))) {
                logger.info("Creating log file: {}", trimLogFile.getAbsolutePath());
                try {
                    writeSystemInfo(writer);
                } catch (Exception e) {
                    logger.error("Failed to write system info to {}", this.dbTrimLogFilename, e);
                }
                /*
                 * The file starts with a block of system information (Property;Value).
                 * The file contains periodic database trim logs.
                 *
                 * Header: trim_height;trim_time[ms]
                 * trim_height - Height to which the database was trimmed.
                 * trim_time[ms] - Time taken to trim the database in milliseconds.
                 */
                writer.println("trim_height;trim_time[ms]");
            } catch (IOException e) {
                logger.error("Failed to create log file: {}", this.dbTrimLogFilename, e);
            }
        }
    }

    /*
     * Writes a new line to the sync progress log file with the accumulated sync
     * in-progress time,
     * total elapsed time, and current block height.
     * accumulatedSyncInProgressTimeMs is for the time when sync is in progress
     * totalTime is for the total time since start of node
     *
     * @param totalTime Total elapsed time in milliseconds
     *
     * @param height Current block height
     */
    private void writeSyncProgressLog(long totalTime, int height) {
        if (measurementLogExecutor == null) {
            return;
        }

        measurementLogExecutor.submit(() -> {
            try (PrintWriter writer = new PrintWriter(new FileWriter(this.syncProgressLogFilename, true))) {
                Map<String, String> values = new HashMap<>();
                values.put("Block_height", String.valueOf(height));
                values.put("Accumulated_sync_in_progress_time[s]",
                        String.valueOf(accumulatedSyncInProgressTimeMs / 1000));
                values.put("Accumulated_sync_time[s]", String.valueOf(totalTime / 1000));

                writer.println(getCsvLine(syncProgressColumnNames, values));
            } catch (IOException e) {
                logger.error("Failed to write log to {}", this.syncProgressLogFilename, e);
            }
        });
    }

    private void writeMeasurementLog() {
        if (!measurementActive || measurementLogExecutor == null) {
            return;
        }

        // Rotate the file based on block height if needed (1 million blocks per file)
        int currentHeight = blockchain.getHeight();
        String currentLogFile = this.syncMeasurementLogFilename.get();
        int fileIndexForHeight = (currentHeight / 1_000_000) + 1;
        String expectedFilename = String.format("sync_measurement_%03d.csv", fileIndexForHeight);
        Path expectedPath = Paths.get(this.measurementDir, expectedFilename);

        if (!currentLogFile.equals(expectedPath.toString())) {
            // Rotate file
            this.syncMeasurementLogFilename.set(expectedPath.toString());
            File newFile = new File(this.syncMeasurementLogFilename.get());
            if (!newFile.exists()) {
                try (PrintWriter writer = new PrintWriter(new FileWriter(newFile, false))) {
                    logger.info("Creating log file due to rotation: {}",
                            this.syncMeasurementLogFilename.get());
                    writeSystemInfo(writer);
                    writer.println(String.join(";", syncMeasurementColumnNames));
                } catch (IOException e) {
                    logger.error("Failed to create log file on rotation: {}", this.syncMeasurementLogFilename.get(), e);
                }
            }
        }
        if (measurementData.isEmpty()) {
            return;
        }
        // To avoid ConcurrentModificationException, we copy the list and clear the
        // original
        final List<String> dataToWrite;
        synchronized (measurementData) {
            if (measurementData.isEmpty()) {
                return;
            }
            dataToWrite = new ArrayList<>(measurementData);
            measurementData.clear();
        }

        measurementLogExecutor.submit(() -> {
            try (PrintWriter writer = new PrintWriter(new FileWriter(this.syncMeasurementLogFilename.get(), true))) {
                dataToWrite.forEach(writer::println);
            } catch (IOException e) {
                logger.error("Failed to write log to {}", this.syncMeasurementLogFilename.get(), e);
            }
        });
    }

    private String getCsvLine(String[] columns, Map<String, String> values) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < columns.length; i++) {
            if (i > 0)
                sb.append(";");
            sb.append(values.getOrDefault(columns[i].trim(), "0"));
        }
        return sb.toString();
    }

    private void writeTrimLog(int trimHeight, long trimTimeMs) {
        if (!measurementActive || measurementLogExecutor == null || dbTrimLogFilename == null) {
            return;
        }

        measurementLogExecutor.submit(() -> {
            try (PrintWriter writer = new PrintWriter(new FileWriter(this.dbTrimLogFilename, true))) {
                writer.println(trimHeight + ";" + trimTimeMs);
            } catch (IOException e) {
                logger.error("Failed to write log to {}", this.dbTrimLogFilename, e);
            }
        });
    }

    // Publicly available trim scheduling method
    @Override
    public void scheduleTrim(Block block) {
        if (isTrimming.get()) {
            logger.debug("Trim already in progress, skipping schedule for block {}", block.getHeight());
            return;
        }
        new Thread(() -> scheduleTrimDatabase(block), "TrimDatabaseThread").start();
    }

    // This now runs on its own thread using separate transaction management to
    // calcel trim if needed in case of error
    private void scheduleTrimDatabase(Block block) { // This now runs on its own thread
        if (!isTrimming.compareAndSet(false, true)) {
            logger.info("Database trim already running, another request is ignored.");
            return;
        }

        // Pause block synchronization
        getMoreBlocksAutoPause.set(true);
        blockImporterAutoPause.set(true);
        logger.info("Block processing threads paused for database trim.");
        getMoreBlocksLock.writeLock().lock();
        blockImporterLock.writeLock().lock();
        if (isShutdown.get()) {
            logger.info("Node is shutting down, database trim aborted.");
            isTrimming.set(false);
            blockImporterLock.writeLock().unlock();
            getMoreBlocksLock.writeLock().unlock();
            return;
        }
        try {
            synchronized (transactionProcessor.getUnconfirmedTransactionsSyncObj()) {
                lastTrimHeight.set(Math.max(block.getHeight() - Constants.MAX_ROLLBACK, 0));
                if (lastTrimHeight.get() > 0) {
                    stores.beginTransaction();
                    try {
                        long totalStartTime = System.currentTimeMillis();
                        blockListeners.notify(block, Event.TRIM_START);
                        logger.info("Trimming derived tables to height {}...", lastTrimHeight.get());
                        List<DerivedTable> tablesToTrim = derivedTableManager.getDerivedTables();
                        logger.info("Trimming {} derived tables...", tablesToTrim.size());
                        int tableIndex = 1;
                        for (DerivedTable table : tablesToTrim) {
                            long tableStartTime = System.currentTimeMillis();
                            currentlyTrimmingTable.set(table.getTable());
                            table.trim(lastTrimHeight.get());
                            long tableEndTime = System.currentTimeMillis();
                            logger.info("#{} Table '{}' trimmed in {}", String.format("%02d", tableIndex++),
                                    table.getTable(),
                                    DurationFormatter.format(tableEndTime - tableStartTime));
                        }
                        long totalEndTime = System.currentTimeMillis();
                        if (checkDatabaseState() == 0) {
                            logger.info("Automatic database trim completed successfully in {}",
                                    DurationFormatter.format(totalEndTime - totalStartTime));
                            if (measurementActive) {
                                writeTrimLog(lastTrimHeight.get(), totalEndTime - totalStartTime);
                            }
                            if (lastTrimHeight.get() > currentTrimHeight.get()) {
                                if (currentTrimHeight.get() < 0) {
                                    logger.info("Trim height from - to {}", lastTrimHeight);
                                } else {
                                    logger.info("Trim height from {} to {}", currentTrimHeight, lastTrimHeight);
                                }
                            } else {
                                logger.info("Trim height: {}", currentTrimHeight);
                            }
                            currentTrimHeight.set(lastTrimHeight.get());
                            stores.commitTransaction();
                        } else {
                            logger.error(
                                    "Database became corrupted during trim. Rolling back changes. Min rollback height is {}",
                                    getMinRollbackHeight());
                            blockListeners.notify(null, Event.DATABASE_CONSISTENCY_UPDATE);
                            throw new RuntimeException("Database corruption detected after trim.");
                        }
                    } catch (Exception e) {
                        logger.error("Error during automatic database trim, rolling back changes.", e);
                        stores.rollbackTransaction();
                    } finally {
                        currentlyTrimmingTable.set(null);
                        isTrimming.set(false);
                        blockListeners.notify(block, Event.TRIM_END);
                        stores.endTransaction();
                    }
                }
            }
        } finally {
            // Resume block synchronization
            blockImporterLock.writeLock().unlock();
            getMoreBlocksLock.writeLock().unlock();
            getMoreBlocksAutoPause.set(false);
            blockImporterAutoPause.set(false);
            logger.info("Block processing threads resumed after database trim.");
        }
    }

    // This now runs on its own thread using separate transaction management to
    // calcel trim if needed in case of error
    private void trimDatabase(Block block) { // This now runs on its own thread
        if (!isTrimming.compareAndSet(false, true)) {
            logger.info("Database trim already running, another request is ignored.");
            return;
        }
        lastTrimHeight.set(Math.max(block.getHeight() - Constants.MAX_ROLLBACK, 0));
        if (lastTrimHeight.get() > 0) {
            try {
                stores.beginTransaction();
            } catch (RuntimeException e) {
                // otherwise isTrimming stays set and no trim would ever run again
                isTrimming.set(false);
                throw e;
            }
            try {
                long totalStartTime = System.currentTimeMillis();
                blockListeners.notify(block, Event.TRIM_START);
                logger.info("Trimming derived tables to height {}...", lastTrimHeight.get());
                List<DerivedTable> tablesToTrim = derivedTableManager.getDerivedTables();
                logger.info("Trimming {} derived tables...", tablesToTrim.size());
                int tableIndex = 1;
                for (DerivedTable table : tablesToTrim) {
                    long tableStartTime = System.currentTimeMillis();
                    currentlyTrimmingTable.set(table.getTable());
                    table.trim(lastTrimHeight.get());
                    long tableEndTime = System.currentTimeMillis();
                    logger.info("#{} Table '{}' trimmed in {}", String.format("%02d", tableIndex++),
                            table.getTable(),
                            DurationFormatter.format(tableEndTime - tableStartTime));
                }
                long totalEndTime = System.currentTimeMillis();
                if (checkDatabaseState() == 0) {
                    logger.info("Automatic database trim completed successfully in {}",
                            DurationFormatter.format(totalEndTime - totalStartTime));
                    if (measurementActive) {
                        writeTrimLog(lastTrimHeight.get(), totalEndTime - totalStartTime);
                    }
                    if (lastTrimHeight.get() > currentTrimHeight.get()) {
                        if (currentTrimHeight.get() < 0) {
                            logger.info("Trim height from - to {}", lastTrimHeight);
                        } else {
                            logger.info("Trim height from {} to {}", currentTrimHeight, lastTrimHeight);
                        }
                    } else {
                        logger.info("Trim height: {}", currentTrimHeight);
                    }
                    currentTrimHeight.set(lastTrimHeight.get());
                    stores.commitTransaction();
                } else {
                    logger.error(
                            "Database became corrupted during trim. Rolling back changes. Min rollback height is {}",
                            getMinRollbackHeight());
                    blockListeners.notify(null, Event.DATABASE_CONSISTENCY_UPDATE);
                    throw new RuntimeException("Database corruption detected after trim.");
                }
            } catch (Exception e) {
                logger.error("Error during automatic database trim, rolling back changes.", e);
                stores.rollbackTransaction();
            } finally {
                currentlyTrimmingTable.set(null);
                isTrimming.set(false);
                blockListeners.notify(block, Event.TRIM_END);
                stores.endTransaction();
            }
        }
    }

    @Override
    public boolean addListener(Listener<Block> listener, BlockchainProcessor.Event eventType) {
        return blockListeners.addListener(listener, eventType);
    }

    @Override
    public boolean removeListener(Listener<Block> listener, Event eventType) {
        return blockListeners.removeListener(listener, eventType);
    }

    /**
     * One search polls at most as many random connected peers as the node may connect to, and stops
     * when the download thread is paused, for example for a pop-off or the shutdown, which wait for
     * the download lock.
     */
    private BetterPeerSearch betterPeerSearch(JsonElement getCumulativeDifficultyRequest) {
        return new BetterPeerSearch(
                () -> Peers.getAnyPeer(Peer.State.CONNECTED),
                this::isUsableFeeder,
                getCumulativeDifficultyRequest,
                (peer, height) -> {
                    lastBlockchainFeeder.set(peer);
                    lastBlockchainFeederHeight.set(height);
                },
                () -> !Thread.currentThread().isInterrupted() && ThreadPool.running.get()
                        && !getMoreBlocksPause.get() && !getMoreBlocksAutoPause.get() && !isShutdown.get(),
                propertyService.getInt(Props.P2P_MAX_CONNECTIONS));
    }

    private boolean isUsableFeeder(Peer peer) {
        return peer.isHigherOrEqualVersionThan(Signum.getFluxCapacitor().getValue(FluxValues.MIN_PEER_VERSION))
                && (peer.getNetworkName() == null
                        || peer.getNetworkName().equals(propertyService.getString(Props.NETWORK_NAME)));
    }

    @Override
    public Peer getLastBlockchainFeeder() {
        return lastBlockchainFeeder.get();
    }

    @Override
    public int getLastBlockchainFeederHeight() {
        return lastBlockchainFeederHeight.get();
    }

    @Override
    public boolean isScanning() {
        return isScanning.get();
    }

    @Override
    public int getMinRollbackHeight() {
        int trimHeight = (lastTrimHeight.get() > 0
                ? lastTrimHeight.get()
                : Math.max(blockchain.getHeight() - Constants.MAX_ROLLBACK, 0));
        return trimDerivedTables ? trimHeight : 0;
    }

    @Override
    public AtomicInteger getCurrentTrimHeight() {
        return currentTrimHeight;
    }

    @Override
    public AtomicInteger getLastTrimHeight() {
        return lastTrimHeight;
    }

    @Override
    public String getCurrentlyTrimmingTable() {
        return currentlyTrimmingTable.get();
    }

    @Override
    public void processPeerBlock(JsonObject request, Peer peer) throws SignumException {
        Block newBlock = Block.parseBlock(request, blockchain.getHeight());
        clockDriftMonitor.onBlockReceived(newBlock.getId());
        // * This process takes care of the blocks that is announced by peers We do not
        // want to be fed forks.
        Block chainblock = downloadCache.getLastBlock();
        if (chainblock != null && chainblock.getId() == newBlock.getPreviousBlockId()) {
            newBlock.setHeight(chainblock.getHeight() + 1);
            newBlock.setByteLength(newBlock.toString().length());
            blockService.calculateBaseTarget(newBlock, chainblock);
            downloadCache.addBlock(newBlock);
            logger.debug(
                    "Peer {} added block from Announce: Id: {} Height: {}",
                    peer.getPeerAddress(),
                    newBlock.getId(), newBlock.getHeight());
        } else {
            logger.debug(
                    "Peer {} sent us block: {} which is not the follow-up block for {}",
                    peer.getPeerAddress(),
                    newBlock.getPreviousBlockId(), chainblock == null ? null : chainblock.getId());
        }
    }

    @Override
    public void fullReset() {
        dbCacheManager.flushCache();
        downloadCache.resetCache();
        blockDb.deleteAll(false);
        addGenesisBlock();
        dbCacheManager.flushCache();
        downloadCache.resetCache();
    }

    @Override
    public void setGetMoreBlocksPause(boolean getMoreBlocksPause) {
        this.getMoreBlocksPause.set(getMoreBlocksPause);
    }

    @Override
    public void setBlockImporterPause(boolean blockImporterPause) {
        this.blockImporterPause.set(blockImporterPause);
    }

    void setGetMoreBlocks(boolean getMoreBlocks) {
        this.getMoreBlocks.set(getMoreBlocks);
    }

    private void addBlock(Block block) {
        blockchainStore.addBlock(block);
        blockchain.setLastBlock(block);
    }

    private void logPersistenceFailure(Block block, BlockPushRecovery.Failure failure, RuntimeException exception) {
        if (failure == BlockPushRecovery.Failure.TRANSIENT) {
            logger.warn("SQLite busy while pushing block {} at height {}, rolled back, trying again later...",
                    block.getStringId(), block.getHeight());
            return;
        }
        int failures = persistenceFailureBackoff.recordFailure();
        long retryDelayMs = persistenceFailureBackoff.retryDelayMs();
        if (failures == 1) {
            logger.error("Failed to persist block {} at height {} (previous block {}), rolled back, next import attempt in {} ms",
                    block.getStringId(), block.getHeight(), Convert.toUnsignedLong(block.getPreviousBlockId()),
                    retryDelayMs, exception);
        } else {
            logger.error("Failed to persist block {} at height {} ({} consecutive failures), rolled back, next import attempt in {} ms: {}",
                    block.getStringId(), block.getHeight(), failures, retryDelayMs, exception.toString());
        }
    }

    private int checkDatabaseState() {
        logger.debug("Block height {}, checking database state...", blockchain.getHeight());
        long totalMined = blockchain.getTotalMined();

        long totalEffectiveBalance = accountService.getAllAccountsBalance();
        for (Escrow escrow : escrowService.getAllEscrowTransactions()) {
            totalEffectiveBalance += escrow.getAmountNQT();
        }

        int comparison = Long.compare(totalMined, totalEffectiveBalance);
        if (comparison != 0) {
            // Log detailed components of totalEffectiveBalance
            long accountBalances = accountService.getAllAccountsBalance();
            long escrowBalances = 0;
            for (Escrow escrow : escrowService.getAllEscrowTransactions()) {
                escrowBalances += escrow.getAmountNQT();
            }

            long diff = totalMined - totalEffectiveBalance;

            logger.error("  DATABASE INCONSISTENCY DETECTED at height {}", blockchain.getHeight());
            logger.error("  Total Mined (Supply)         : {}", totalMined);
            logger.error("  Total Effective Balance      : {}", totalEffectiveBalance);
            logger.error("  Difference (Mined - Effective) : {}", diff);
            logger.error("  --------------------------------------------------");
            logger.error("  Component - Account Balances   : {}", accountBalances);
            logger.error("  Component - Escrow Balances    : {}", escrowBalances);
            logger.error("  Calculated Sum (Acc + Escrow): {}", (accountBalances + escrowBalances));
            logger.error("----------------------------------------------------");

            logger.warn(
                    "Block height {}, total mined {}, total effective+burnt {}",
                    blockchain.getHeight(),
                    totalMined,
                    totalEffectiveBalance);
        }

        lastCheckTotalMined.set(totalMined);
        lastCheckTotalEffectiveBalance.set(totalEffectiveBalance);
        lastCheckHeight.set(blockchain.getHeight());

        consistencyState.set(totalMined == totalEffectiveBalance ? ConsistencyState.CONSISTENT
                : ConsistencyState.INCONSISTENT);

        blockListeners.notify(null, Event.DATABASE_CONSISTENCY_UPDATE);

        if (logger.isDebugEnabled()) {
            logger.debug("Total mined {}, total effective {}", totalMined, totalEffectiveBalance);
            logger.debug("Database consistency state: {}", consistencyState.get());
        }

        return comparison;
    }

    private int checkDatabaseStateWithLog() {
        logger.debug("Block height {}, checking database state...", blockchain.getHeight());
        long totalMined = blockchain.getTotalMined();

        long totalEffectiveBalance = accountService.getAllAccountsBalance();
        for (Escrow escrow : escrowService.getAllEscrowTransactions()) {
            totalEffectiveBalance += escrow.getAmountNQT();
        }

        int comparison = Long.compare(totalMined, totalEffectiveBalance);
        if (comparison != 0) {
            // Log detailed components of totalEffectiveBalance
            long accountBalances = accountService.getAllAccountsBalance();
            long escrowBalances = 0;
            for (Escrow escrow : escrowService.getAllEscrowTransactions()) {
                escrowBalances += escrow.getAmountNQT();
            }

            long diff = totalMined - totalEffectiveBalance;

            logger.error("  DATABASE INCONSISTENCY DETECTED at height {}", blockchain.getHeight());
            logger.error("  Total Mined (Supply)         : {}", totalMined);
            logger.error("  Total Effective Balance      : {}", totalEffectiveBalance);
            logger.error("  Difference (Mined - Effective) : {}", diff);
            logger.error("  --------------------------------------------------");
            logger.error("  Component - Account Balances   : {}", accountBalances);
            logger.error("  Component - Escrow Balances    : {}", escrowBalances);
            logger.error("  Calculated Sum (Acc + Escrow): {}", (accountBalances + escrowBalances));
            logger.error("----------------------------------------------------");

            logger.warn(
                    "Block height {}, total mined {}, total effective+burnt {}",
                    blockchain.getHeight(),
                    totalMined,
                    totalEffectiveBalance);
        }

        lastCheckTotalMined.set(totalMined);
        lastCheckTotalEffectiveBalance.set(totalEffectiveBalance);
        lastCheckHeight.set(blockchain.getHeight());

        consistencyState.set(totalMined == totalEffectiveBalance ? ConsistencyState.CONSISTENT
                : ConsistencyState.INCONSISTENT);

        logger.info("Database state checked at height {}: total mined = {}, total effective+burnt = {}. State: {}",
                blockchain.getHeight(), totalMined, totalEffectiveBalance,
                consistencyState.get() == ConsistencyState.CONSISTENT ? "CONSISTENT" : "INCONSISTENT");

        blockListeners.notify(null, Event.DATABASE_CONSISTENCY_UPDATE);

        if (logger.isDebugEnabled()) {
            logger.debug("Total mined {}, total effective {}", totalMined, totalEffectiveBalance);
            logger.debug("Database consistency state: {}", consistencyState.get());
        }

        return comparison;
    }

    public int checkDatabaseStateRequest() {
        // Pop-off is ongoing database state chack will perform after pop-off is
        // complete
        if (isTrimming.get()) {
            logger.info("Trim is in progress. Database state check will give results after trim finished.");
        }
        if (manualPopOffBlocksCount.get() > 0 || autoPopOffBlocksCount.get() > 0) {
            logger.info("Pop-off is in progress. Database state check will give results after pop-off finished.");
        }

        // Pause other operations
        getMoreBlocksAutoPause.set(true);
        blockImporterAutoPause.set(true);
        getMoreBlocksLock.writeLock().lock();
        blockImporterLock.writeLock().lock();
        try {
            synchronized (transactionProcessor.getUnconfirmedTransactionsSyncObj()) {
                return checkDatabaseStateWithLog();
            }
        } finally {
            // Resume other operations
            blockImporterLock.writeLock().unlock();
            getMoreBlocksLock.writeLock().unlock();
            getMoreBlocksAutoPause.set(false);
            blockImporterAutoPause.set(false);
        }
    }

    @Override
    public ConsistencyState getConsistencyState() {
        return consistencyState.get();
    }

    @Override
    public long getTotalMined() {
        return blockchain.getTotalMined();
    }

    @Override
    public long getTotalEffectiveBalance() {
        long totalEffectiveBalance = accountService.getAllAccountsBalance();
        for (Escrow escrow : escrowService.getAllEscrowTransactions()) {
            totalEffectiveBalance += escrow.getAmountNQT();
        }
        return totalEffectiveBalance;
    }

    @Override
    public long getLastCheckTotalMined() {
        return lastCheckTotalMined.get();
    }

    @Override
    public long getLastCheckTotalEffectiveBalance() {
        return lastCheckTotalEffectiveBalance.get();
    }

    @Override
    public int getLastCheckHeight() {
        return lastCheckHeight.get();
    }

    private void addGenesisBlock() {
        if (blockDb.hasBlock(genesisBlockId)) {
            logger.info("Genesis block already in database");
            Block lastBlock = blockDb.findLastBlock();
            blockchain.setLastBlock(lastBlock);
            logger.info("Last block height: {}, baseTarget: {}{}", lastBlock.getHeight(),
                    lastBlock.getCapacityBaseTarget(),
                    Signum.getFluxCapacitor().getValue(FluxValues.POC_PLUS)
                            ? ", averageCommitmentNQT " + lastBlock.getAverageCommitment()
                            : "");
            return;
        }
        logger.info("Genesis block not in database, starting from scratch");
        try {
            List<Transaction> transactions = new ArrayList<>();
            MessageDigest digest = Crypto.sha256();
            transactions.forEach(transaction -> digest.update(transaction.getBytes()));
            ByteBuffer bf = ByteBuffer.allocate(0);
            bf.order(ByteOrder.LITTLE_ENDIAN);
            byte[] byteAts = bf.array();
            int genesisTimestamp = Signum.getPropertyService().getInt(Props.GENESIS_TIMESTAMP);
            Block genesisBlock = new Block(
                    -1,
                    genesisTimestamp,
                    0,
                    0,
                    0,
                    0,
                    0,
                    transactions.size() * 128,
                    digest.digest(),
                    Genesis.getCreatorPublicKey(),
                    new byte[32],
                    Genesis.getGenesisBlockSignature(),
                    null,
                    transactions,
                    0, byteAts,
                    -1,
                    Constants.INITIAL_BASE_TARGET);
            blockService.setPrevious(genesisBlock, null);
            addBlock(genesisBlock);
        } catch (SignumException.ValidationException e) {
            logger.info(e.getMessage());
            throw new RuntimeException(e.toString(), e);
        }
    }

    /**
     * Pre-verification does not check the generation signature or the deadline. From
     * {@link FluxValues#HARDENING} on, every block except a restored one is checked; below it, as before,
     * only blocks that were not pre-verified.
     */
    static boolean mustVerifyGenerationSignature(Block block, int height, boolean restoring) {
        if (!Signum.getFluxCapacitor().getValue(FluxValues.HARDENING, height)) {
            return !block.isVerified();
        }
        return !restoring;
    }

    private void pushBlock(final Block block) throws BlockNotAcceptedException {
        pushBlock(block, false);
    }

    /** The same condition as the deadline check of {@link BlockService#verifyGenerationSignature(Block)}. */
    static boolean isDeadlinePassed(int blockTimestamp, Block previousBlock, BigInteger deadline) {
        long elapsedTime = (long) blockTimestamp - previousBlock.getTimestamp();
        return BigInteger.valueOf(elapsedTime).compareTo(deadline) > 0;
    }

    /**
     * A block ahead of this node's clock is valid, only too early for it: the importer downloads it
     * again and accepts it once the clock caught up. For every new block this means the clock runs behind.
     */
    static String aheadOfClockMessage(Block block, int height, int curTime) {
        return "Block " + Convert.toUnsignedLong(block.getId()) + " at height " + height + " is "
                + (block.getTimestamp() - curTime) + " s ahead of this node's clock (at most "
                + MAX_TIMESTAMP_DIFFERENCE + " s): timestamp " + block.getTimestamp() + ", current time " + curTime
                + ". If this happens for every new block, check the system clock";
    }

    /**
     * An out-of-order block, for example one ahead of this node's clock, is downloaded and tried
     * again, so it is logged as one line: a stack trace reads as if the node stopped.
     */
    static void logBlockNotAccepted(Logger log, BlockNotAcceptedException e) {
        if (e instanceof BlockOutOfOrderException) {
            log.warn("Block not accepted yet, trying again: {}", e.getMessage());
            return;
        }
        log.error("Block not accepted", e);
    }

    private static String invalidTimestampMessage(Block block, int curTime, Block previousBlock) {
        return "Invalid timestamp: " + block.getTimestamp() + " current time is " + curTime
                + ", previous block timestamp is " + previousBlock.getTimestamp() + ", peer is "
                + (block.getPeer() != null ? block.getPeer().getAnnouncedAddress() : " null");
    }

    /**
     * @param restoring true only for our own popped off blocks being restored
     *                  (see {@link ForkProcessor.ChainOperations#restoreBlock(Block)}), which skip the
     *                  generation signature and deadline check
     */
    private void pushBlock(final Block block, boolean restoring) throws BlockNotAcceptedException {
        long totalStartTime = System.nanoTime();
        long validationTime = 0;
        long txLoopTime = 0;
        long housekeepingTime = 0;
        long commitTime = 0;

        final Map<String, Boolean> referencedTransactionValidityCache = new HashMap<>();

        synchronized (transactionProcessor.getUnconfirmedTransactionsSyncObj()) {
            stores.beginTransaction();
            int curTime = timeService.getEpochTime();
            Block previousLastBlock = null;
            boolean committed = false;
            BlockPushRecovery.Failure failure = null;
            List<Transaction> removedFromPool = Collections.emptyList();
            try {
                long stepStart = System.nanoTime();

                previousLastBlock = blockchain.getLastBlock();

                if (previousLastBlock.getId() != block.getPreviousBlockId()) {
                    throw new BlockOutOfOrderException(
                            "Previous block id doesn't match for block " + block.getHeight()
                                    + ((previousLastBlock.getHeight() + 1) == block.getHeight() ? ""
                                            : " invalid previous height " + previousLastBlock.getHeight()));
                }

                // Up to the signature checks a failure says nothing about this node's chain (see
                // UnauthenticatedBlockException). The order of the checks does not decide whether a
                // block is accepted, only which exception a rejected one gets.
                if (block.getVersion() != getBlockVersion()) {
                    throw new UnauthenticatedBlockException(
                            "Invalid version " + block.getVersion() + " for block " + block.getHeight());
                }

                if (block.getVersion() != 1
                        && !Arrays.equals(Crypto.sha256().digest(previousLastBlock.getBytes()),
                                block.getPreviousBlockHash())) {
                    throw new UnauthenticatedBlockException(
                            "Previous block hash doesn't match for block " + block.getHeight());
                }
                if (block.getTimestamp() <= previousLastBlock.getTimestamp()) {
                    // invalid on every chain and with every clock, unlike a timestamp ahead of the clock
                    throw new UnauthenticatedBlockException(invalidTimestampMessage(block, curTime, previousLastBlock));
                }
                if (block.getId() == 0L || blockDb.hasBlock(block.getId())) {
                    throw new UnauthenticatedBlockException(
                            "Duplicate block or invalid id for block " + block.getHeight());
                }
                if (mustVerifyGenerationSignature(block, previousLastBlock.getHeight() + 1, restoring)
                        && !blockService.verifyGenerationSignature(block)) {
                    throw new UnauthenticatedBlockException(
                            "Generation signature verification failed for block " + block.getHeight());
                }
                if (!blockService.verifyBlockSignature(block)) {
                    throw new UnauthenticatedBlockException(
                            "Block signature verification failed for block " + block.getHeight());
                }
                // only after the signature checks: a peer is not blacklisted for an out-of-order block,
                // so an unsigned block ahead of the clock must be rejected for its signature
                if (block.getTimestamp() > curTime + MAX_TIMESTAMP_DIFFERENCE) {
                    throw new BlockOutOfOrderException(
                            aheadOfClockMessage(block, previousLastBlock.getHeight() + 1, curTime));
                }

                validationTime = (System.nanoTime() - stepStart);
                stepStart = System.nanoTime();

                final TransactionDuplicatesCheckerImpl transactionDuplicatesChecker = new TransactionDuplicatesCheckerImpl();
                long calculatedTotalAmount = 0;
                long calculatedTotalFee = 0;
                MessageDigest digest = Crypto.sha256();
                List<Transaction> transactions = block.getTransactions();
                long[] feeArray = new long[transactions.size()];
                int slotIdx = 0;

                int maxIndirects = Signum.getPropertyService().getInt(Props.MAX_INDIRECTS_PER_BLOCK);
                int indirectsCount = 0;

                for (Transaction transaction : transactions) {
                    if (transaction.getTimestamp() > curTime + MAX_TIMESTAMP_DIFFERENCE) {
                        throw new BlockOutOfOrderException("Invalid transaction timestamp: "
                                + transaction.getTimestamp() + ", current time is " + curTime);
                    }
                    if (transaction.getTimestamp() > block.getTimestamp() + MAX_TIMESTAMP_DIFFERENCE
                            || transaction.getExpiration() < block.getTimestamp()) {
                        throw new TransactionNotAcceptedException("Invalid transaction timestamp "
                                + transaction.getTimestamp() + " for transaction " + transaction.getStringId()
                                + ", current time is " + curTime + ", block timestamp is " + block.getTimestamp(),
                                transaction);
                    }
                    if (transactionDb.hasTransaction(transaction.getId())) {
                        throw new TransactionNotAcceptedException(
                                "Transaction " + transaction.getStringId() + " is already in the blockchain",
                                transaction);
                    }
                    if (transaction.getReferencedTransactionFullHash() != null && ((!transactionDb.hasTransaction(
                            Convert.fullHashToId(transaction.getReferencedTransactionFullHash())))
                            || (!hasAllReferencedTransactions(transaction, transaction.getTimestamp(), 0)))) {
                        throw new TransactionNotAcceptedException("Missing or invalid referenced transaction "
                                + transaction.getReferencedTransactionFullHash() + " for transaction "
                                + transaction.getStringId(), transaction);
                    }
                    if (transaction.getVersion() != transactionProcessor
                            .getTransactionVersion(previousLastBlock.getHeight())) {
                        throw new TransactionNotAcceptedException("Invalid transaction version "
                                + transaction.getVersion() + " at height " + previousLastBlock.getHeight(),
                                transaction);
                    }

                    if (!transactionService.verifyPublicKey(transaction)) {
                        throw new TransactionNotAcceptedException("Wrong public key in transaction "
                                + transaction.getStringId() + " at height " + previousLastBlock.getHeight(),
                                transaction);
                    }
                    if (Signum.getFluxCapacitor().getValue(FluxValues.AUTOMATED_TRANSACTION_BLOCK)
                            && !economicClustering.verifyFork(transaction)) {
                        if (logger.isDebugEnabled()) {
                            logger.debug(
                                    "Block {} height {} contains transaction that was generated on a fork: {} ecBlockId {} ecBlockHeight {}",
                                    block.getStringId(), previousLastBlock.getHeight() + 1, transaction.getStringId(),
                                    transaction.getEcBlockHeight(), Convert.toUnsignedLong(transaction.getEcBlockId()));
                        }
                        throw new TransactionNotAcceptedException("Transaction belongs to a different fork",
                                transaction);
                    }
                    if (transaction.getId() == 0L) {
                        throw new TransactionNotAcceptedException("Invalid transaction id", transaction);
                    }

                    if (transactionDuplicatesChecker.hasAnyDuplicate(transaction)) {
                        throw new TransactionNotAcceptedException(
                                "Transaction is a duplicate: " + transaction.getStringId(), transaction);
                    }

                    int txIndirects = transaction.getType().getIndirectIncomings(transaction).size();
                    if (indirectsCount + txIndirects > maxIndirects) {
                        throw new TransactionNotAcceptedException(
                                "Maximum indirects limit of " + maxIndirects + " reached: " + transaction.getStringId(),
                                transaction);
                    }
                    indirectsCount += txIndirects;

                    try {
                        transactionService.validate(transaction);
                    } catch (SignumException.ValidationException e) {
                        throw new TransactionNotAcceptedException(e.getMessage(), transaction);
                    }

                    calculatedTotalAmount = Convert.safeAdd(calculatedTotalAmount, transaction.getAmountNqt());
                    calculatedTotalFee = Convert.safeAdd(calculatedTotalFee, transaction.getFeeNqt());
                    digest.update(transaction.getBytes());
                    indirectIncomingService.processTransaction(transaction);
                    feeArray[slotIdx] = transaction.getFeeNqt();
                    slotIdx += 1;
                }

                txLoopTime = System.nanoTime() - stepStart;
                stepStart = System.nanoTime();

                if (calculatedTotalAmount > block.getTotalAmountNqt()
                        || calculatedTotalFee > block.getTotalFeeNqt()) {
                    throw new BlockNotAcceptedException(
                            "Total amount or fee don't match transaction totals for block " + block.getHeight());
                }

                if (Signum.getFluxCapacitor().getValue(FluxValues.SMART_FEES, block.getHeight())) {
                    long calculatedTotalFeeCashBackNqt = 0;
                    for (Transaction transaction : transactions) {
                        calculatedTotalFeeCashBackNqt = Convert.safeAdd(calculatedTotalFeeCashBackNqt,
                                transaction.getFeeNqt() / propertyService.getInt(Props.CASH_BACK_FACTOR));
                    }
                    if (calculatedTotalFeeCashBackNqt != block.getTotalFeeCashBackNqt()) {
                        throw new BlockNotAcceptedException(
                                "Total fee cash back doesn't match transaction totals for block " + block.getHeight());
                    }
                }

                if (Signum.getFluxCapacitor().getValue(FluxValues.SODIUM)
                        && !Signum.getFluxCapacitor().getValue(FluxValues.SPEEDWAY)) {
                    Arrays.sort(feeArray);
                    for (int i = 0; i < feeArray.length; i++) {
                        if (feeArray[i] < Constants.FEE_QUANT_SIP3 * (i + 1)) {
                            throw new BlockNotAcceptedException(
                                    "Transaction fee is not enough to be included in this block " + block.getHeight());
                        }
                    }
                }

                if (!Arrays.equals(digest.digest(), block.getPayloadHash())) {
                    throw new BlockNotAcceptedException("Payload hash doesn't match for block " + block.getHeight());
                }

                validationTime += (System.nanoTime() - stepStart);

                stepStart = System.nanoTime();
                blockService.setPrevious(block, previousLastBlock);
                blockListeners.notify(block, Event.BEFORE_BLOCK_ACCEPT);
                transactionProcessor.removeForgedTransactions(transactions);
                removedFromPool = transactions;
                transactionProcessor.requeueAllUnconfirmedTransactions();
                accountService.flushAccountTable();
                addBlock(block);

                housekeepingTime = System.nanoTime() - stepStart;

                long remainingAmount = Convert.safeSubtract(block.getTotalAmountNqt(), calculatedTotalAmount);
                long remainingFee = Convert.safeSubtract(block.getTotalFeeNqt(), calculatedTotalFee);
                accept(block, remainingAmount, remainingFee);

                long commitStart = System.nanoTime();
                derivedTableManager.getDerivedTables().forEach(DerivedTable::finish);
                stores.commitTransaction();
                committed = true;
                persistenceFailureBackoff.recordSuccess();
                commitTime = System.nanoTime() - commitStart;

                // We make sure downloadCache do not have this block anymore, but only after all
                // DBs have it
                downloadCache.removeBlock(block);
            } catch (BlockNotAcceptedException | ArithmeticException e) {
                blockPushRecovery.rollback();
                failure = BlockPushRecovery.Failure.REJECTED;
                if (e instanceof TransactionNotAcceptedException) {
                    // don't put the offending transaction back into the pool
                    removedFromPool = BlockPushRecovery.without(removedFromPool, ((TransactionNotAcceptedException) e).getTransaction());
                }
                throw e;
            } catch (RuntimeException e) {
                // e.g. a database error: the block was not persisted, so undo the in-memory side effects.
                // Once committed the block is in the database and the in-memory tip is correct.
                if (!committed) {
                    failure = BlockPushRecovery.classify(e);
                    blockPushRecovery.rollback();
                    logPersistenceFailure(block, failure, e);
                    throw new BlockNotPersistedException(block.getHeight(), failure, e);
                }
                throw e;
            } finally {
                stores.endTransaction();
                if (failure != null) {
                    // after endTransaction, so a persisted tip is reloaded through a fresh connection
                    blockPushRecovery.restore(previousLastBlock, failure, removedFromPool);
                }
            }

            long totalEndTime = System.nanoTime();
            long totalTimeMs = TimeUnit.NANOSECONDS.toMillis(totalEndTime - totalStartTime);
            long validationTimeMs = TimeUnit.NANOSECONDS.toMillis(validationTime);
            long txLoopTimeMs = TimeUnit.NANOSECONDS.toMillis(txLoopTime);
            long housekeepingTimeMs = TimeUnit.NANOSECONDS.toMillis(housekeepingTime);
            long commitTimeMs = TimeUnit.NANOSECONDS.toMillis(commitTime);
            long txApplyTimeMs = TimeUnit.NANOSECONDS.toMillis(txApplyTimeNanos);
            atTimeMs = TimeUnit.NANOSECONDS.toMillis(atTimeNanos);
            long subscriptionTimeMs = TimeUnit.NANOSECONDS.toMillis(subscriptionTimeNanos);
            long blockApplyTimeMs = TimeUnit.NANOSECONDS.toMillis(blockApplyTimeNanos);
            long sumTimeMs = validationTimeMs + txLoopTimeMs + housekeepingTimeMs + txApplyTimeMs + atTimeMs
                    + subscriptionTimeMs + blockApplyTimeMs + commitTimeMs;
            long miscTimeMs = totalTimeMs - sumTimeMs;

            int userTransactionCount = block.getTransactions().size();
            int atTransactionCount = block.getAtTransactions().size();
            int subscriptionTransactionCount = block.getSubscriptionTransactions().size();
            int escrowTransactionCount = block.getEscrowTransactions().size();
            int systemTransactionCount = atTransactionCount + subscriptionTransactionCount
                    + escrowTransactionCount;
            int allTransactionCount = userTransactionCount + systemTransactionCount;
            int atCount = 0;

            if (block.getBlockAts() != null) {
                try {
                    atCount = AtController.getATsFromBlock(block.getBlockAts()).size();
                } catch (Exception e) {
                    // ignore, as this is for measurement only
                }
            }

            int maxPayloadSize = Signum.getFluxCapacitor().getValue(FluxValues.MAX_PAYLOAD_LENGTH, block.getHeight());

            performanceStats.set(new BlockchainProcessor.PerformanceStats(totalTimeMs, validationTimeMs, txLoopTimeMs,
                    housekeepingTimeMs, txApplyTimeMs, atTimeMs, subscriptionTimeMs, blockApplyTimeMs, commitTimeMs,
                    miscTimeMs, block.getHeight(), allTransactionCount, systemTransactionCount, atCount,
                    block.getPayloadLength(), maxPayloadSize));
            blockListeners.notify(null, Event.PERFORMANCE_STATS_UPDATED);

            logger.debug("Successfully pushed {} (height {})", block.getId(), block.getHeight());
            statisticsManager.blockAdded();
            blockListeners.notify(block, Event.BLOCK_PUSHED);
            if (block.getTimestamp() >= timeService.getEpochTime() - MAX_TIMESTAMP_DIFFERENCE) {
                Peers.sendToSomePeers(block);
            }
            if (block.getHeight() >= autoPopOffLastStuckHeight) {
                autoPopOffNumberOfBlocks = 0;
            }

            maintainDatabaseAfterPush(block);
        }
    }

    /**
     * Checks the database state and trims derived tables if due. Runs after the block was
     * committed, so a failure here is logged instead of thrown: callers must not mistake it for a
     * failed push and discard or re-download a block that is already persisted.
     */
    private void maintainDatabaseAfterPush(Block block) {
        if (!trimDerivedTables || (block.getHeight() % Constants.MAX_ROLLBACK) != 0) {
            return;
        }
        try {
            if (checkDatabaseState() == 0) {
                // Only trim a consistent database, otherwise it would be impossible to fix it
                // by roll back
                if (block.getHeight() % (Constants.MAX_ROLLBACK * 10) == 0) {
                    // Trim within its own transaction
                    trimDatabase(block);
                }
            } else {
                lastTrimHeight.set(0);
                logger.error("Balance mismatch on the database, please try popping off to block {}",
                        getMinRollbackHeight());
            }
        } catch (RuntimeException e) {
            logger.error("Database maintenance after block {} at height {} failed, the block itself was persisted",
                    block.getStringId(), block.getHeight(), e);
        }
    }

    private void accept(Block block, Long remainingAmount, Long remainingFee)
            throws BlockNotAcceptedException {
        long start;

        // Reset timers
        txApplyTimeNanos = 0L;
        subscriptionTimeNanos = 0L;
        blockApplyTimeNanos = 0L;
        atTimeNanos = 0L;

        start = System.nanoTime();
        subscriptionService.clearRemovals();
        transactionService.startNewBlock();
        for (Transaction transaction : block.getTransactions()) {
            if (!transactionService.applyUnconfirmed(transaction)) {
                throw new TransactionNotAcceptedException(
                        "Transaction not accepted: " + transaction.getStringId(), transaction);
            }
        }
        txApplyTimeNanos = (System.nanoTime() - start);

        // ATs
        AtBlock atBlock;
        AT.clearPending(block.getHeight(), block.getGeneratorId());
        long atStartTime = 0;
        long atEndTime = 0;
        try {
            atStartTime = System.nanoTime();
            atBlock = AtController.validateATs(block.getBlockAts(), blockchain.getHeight(), block.getGeneratorId());
            atEndTime = System.nanoTime();
        } catch (AtException e) {
            throw new BlockNotAcceptedException(
                    "ats are not matching at block height " + blockchain.getHeight() + " (" + e + ")");
        }
        atTimeNanos = atEndTime > 0 ? atEndTime - atStartTime : 0;

        long calculatedRemainingAmount = 0;
        long calculatedRemainingFee = 0;
        calculatedRemainingAmount = Convert.safeAdd(calculatedRemainingAmount, atBlock.getTotalAmount());
        calculatedRemainingFee = Convert.safeAdd(calculatedRemainingFee, atBlock.getTotalFees());

        start = System.nanoTime();
        if (subscriptionService.isEnabled()) {
            calculatedRemainingFee = Convert.safeAdd(calculatedRemainingFee,
                    subscriptionService.applyUnconfirmed(block.getTimestamp(), block.getHeight()));
        }
        subscriptionTimeNanos = (System.nanoTime() - start);

        if (remainingAmount != null && remainingAmount != calculatedRemainingAmount) {
            throw new BlockNotAcceptedException(
                    "Calculated remaining amount doesn't add up for block " + block.getHeight());
        }
        if (remainingFee != null && remainingFee != calculatedRemainingFee) {
            throw new BlockNotAcceptedException(
                    "Calculated remaining fee doesn't add up for block " + block.getHeight());
        }
        if (block.getVersion() >= 4 && Signum.getFluxCapacitor().getValue(FluxValues.SMART_FEES, block.getHeight())) {
            if (calculatedRemainingFee != block.getTotalFeeBurntNqt()) {
                throw new BlockNotAcceptedException(
                        "Total fee burnt doesn't match AT and subscription totals for block " + block.getHeight());
            }
        }

        start = System.nanoTime();
        blockListeners.notify(block, Event.BEFORE_BLOCK_APPLY);
        blockService.apply(block);
        blockApplyTimeNanos = (System.nanoTime() - start);

        start = System.nanoTime();
        subscriptionService.applyConfirmed(block, blockchain.getHeight());
        subscriptionTimeNanos += (System.nanoTime() - start);

        start = System.nanoTime();
        if (escrowService.isEnabled()) {
            escrowService.updateOnBlock(block, blockchain.getHeight());
        }
        blockListeners.notify(block, Event.AFTER_BLOCK_APPLY);
        if (!block.getTransactions().isEmpty()) {
            transactionProcessor.notifyListeners(block.getTransactions(),
                    TransactionProcessor.Event.ADDED_CONFIRMED_TRANSACTIONS);
        }
        blockApplyTimeNanos += (System.nanoTime() - start);
    }

    @Override
    public List<Block> popOffTo(int height) {
        List<Block> blocks = popOffTo(blockchain.getBlockAtHeight(height), null);
        if (Boolean.FALSE.equals(propertyService.getBoolean(Props.DB_SKIP_CHECK))
                && checkDatabaseState() != 0) {
            logger.warn(
                    "Database is inconsistent,"
                            + " try to pop off to block height {} or sync from empty.",
                    getMinRollbackHeight());
        }
        return blocks;
    }

    @Override
    public void popOff(int blockCount) {
        synchronized (this) {
            if (manualPopOffBlocksCount.getAndAdd(blockCount) > 0) {
                logger.info("Request adds {} blocks to pop off.", blockCount);
                if (manualLastPopOffHeight.get() > 0) {
                    manualLastPopOffHeight.set(Math.max(manualLastPopOffHeight.get() - blockCount, 0));
                    Block block = blockchain.getLastBlock();
                    blockListeners.notify(block, Event.BLOCK_MANUAL_POPPED);
                }
                return;
            }
        }
        if (manualPopOffBlocksCount.get() == 0) {
            logger.info("No blocks to pop off.");
            return;
        }
        logger.info("Request adds {} blocks to pop off.", blockCount);
        PopOffTimer total = PopOffTimer.start();
        getMoreBlocksAutoPause.set(true);
        blockImporterAutoPause.set(true);
        logger.info("Pausing block processing threads for pop-off...");
        if (isTrimming.get()) {
            logger.info("Trim is in progress. Pop off will start after database trim.");
        }
        if (autoPopOffBlocksCount.get() > 0) {
            logger.info("Auto pop off is in progress. Manual pop off will start after auto pop off.");
        }
        getMoreBlocksLock.writeLock().lock();
        blockImporterLock.writeLock().lock();
        logger.info("Block processing threads paused for pop-off after {}", total.elapsed());
        PopOffTimer popping = PopOffTimer.start();
        if (isShutdown.get()) {
            logger.info("Node is shutting down, pop-off aborted.");
            manualPopOffBlocksCount.set(0);
            manualLastPopOffHeight.set(-1);
            blockImporterLock.writeLock().unlock();
            getMoreBlocksLock.writeLock().unlock();
            return;
        }
        int poppedBlocks = 0;
        Block block = blockchain.getLastBlock();
        try {
            synchronized (transactionProcessor.getUnconfirmedTransactionsSyncObj()) {
                if (manualPopOffBlocksCount.get() == 0) {
                    logger.info("No blocks to pop off.");
                    return;
                }
                logger.info("Pop off in progress...");
                stores.beginTransaction();
                try {
                    int blockHeight = block.getHeight();
                    beforeRollbackHeight.set(blockHeight);
                    manualLastPopOffHeight.set(Math.max(beforeRollbackHeight.get() - manualPopOffBlocksCount.get(), 0));
                    blockListeners.notify(block, Event.BLOCK_MANUAL_POPPED);
                    if (currentTrimHeight.get() >= 0) {
                        maxRollbackHeight = currentTrimHeight.get() + 1;
                    } else if (maxRollbackHeight > 0) {
                        // Keep maxRollbackHeight value
                    } else {
                        maxRollbackHeight = Math.max(blockchain.getHeight() - Constants.MAX_ROLLBACK, 0);
                    }
                    while (manualPopOffBlocksCount.get() > 0) {
                        if (block == null || block.getId() == genesisBlockId) {
                            logger.info("Blockchain is empty or at genesis block, nothing more to pop off.");
                            manualPopOffBlocksCount.set(0);
                            break;
                        }
                        if (maxRollbackHeight < block.getHeight()) {
                            block = popLastBlock();
                            for (DerivedTable table : derivedTableManager.getDerivedTables()) {
                                table.rollback(block.getHeight());
                            }
                            indirectIncomingService.rollback(block.getHeight());
                            dbCacheManager.flushCache();
                            downloadCache.resetCache();
                            atProcessorCache.reset();
                            stores.commitTransaction();
                            poppedBlocks++;
                            manualPopOffBlocksCount.decrementAndGet();
                            blockListeners.notify(block, Event.BLOCK_MANUAL_POPPED);
                            if (popping.isProgressDue()) {
                                logger.info("Pop-off in progress: {} blocks popped off in {}, at height {}, {} to go",
                                        poppedBlocks, popping.elapsed(), block.getHeight(),
                                        manualPopOffBlocksCount.get());
                            }
                        } else {
                            logger.warn("Reached minimum rollback height {}, cannot pop off block at height {}.",
                                    maxRollbackHeight, block.getHeight());
                            logger.warn("Pop-off stopped to prevent exceeding rollback limit.");
                            logger.warn("Derived tables may not be available for rollback below height {}.",
                                    maxRollbackHeight);
                            break;
                        }
                    }
                    transactionProcessor.requeueAllUnconfirmedTransactions();
                } catch (Exception e) {
                    manualPopOffBlocksCount.set(0);
                    manualLastPopOffHeight.set(-1);
                    stores.rollbackTransaction();
                    // Get block height from database
                    block = blockDb.findLastBlock();
                    blockchain.setLastBlock(block);
                    logger.error("Error occurred during pop-off.", e);
                    logger.error("Cancelling pop-off process to prevent database inconsistency.");
                    logger.error("Setting blockchain height back to {}.", block.getHeight());
                } catch (Error e) {
                    manualPopOffBlocksCount.set(0);
                    manualLastPopOffHeight.set(-1);
                    stores.rollbackTransaction();
                    // Get block height from database
                    block = blockDb.findLastBlock();
                    blockchain.setLastBlock(block);
                    logger.error("Critical error during pop-off, transaction rolled back.", e);
                    logger.error("Cancelling pop-off process to prevent database inconsistency.");
                    logger.error("Setting blockchain height back to {}.", block.getHeight());
                } finally {
                    dbCacheManager.flushCache();
                    downloadCache.resetCache();
                    atProcessorCache.reset();
                    // Get block height from database
                    block = blockDb.findLastBlock();
                    blockchain.setLastBlock(block);
                    stores.endTransaction();
                }
            }
        } catch (Exception e) {
            manualPopOffBlocksCount.set(0);
            manualLastPopOffHeight.set(-1);
            stores.rollbackTransaction();
            // Get block height from database
            block = blockDb.findLastBlock();
            blockchain.setLastBlock(block);
            logger.error("Unhandled exception during pop-off", e);
            logger.error("Cancelling pop-off process to prevent database inconsistency.");
            logger.error("Setting blockchain height back to {}.", block.getHeight());
        } finally {
            logger.info("Blocks popped off: {} in {}", poppedBlocks, popping.elapsed());
            if (block.getHeight() < beforeRollbackHeight.get()) {
                logger.info("Pop-off height to {} from {}", block.getHeight(), beforeRollbackHeight.get());
            } else {
                logger.info("Pop-off height: {}", block.getHeight());
            }
            logger.info("Checking the database state after pop-off...");
            PopOffTimer check = PopOffTimer.start();
            int databaseState = checkDatabaseState();
            logger.info("Database state checked in {}", check.elapsed());
            if (databaseState != 0) {
                logger.warn("Pop-off failed.");
                logger.warn("Database is inconsistent after pop-off.");
                logger.warn("Please restore from backup, resync, or revalidate database.");
            } else {
                logger.info("Pop-off completed in {}.", total.elapsed());
                logger.info("Database is consistent after pop-off.");
            }
            manualPopOffBlocksCount.set(0);
            manualLastPopOffHeight.set(-1);
            // Get block height from database
            block = blockDb.findLastBlock();
            blockchain.setLastBlock(block);
            blockListeners.notify(block, Event.BLOCK_MANUAL_POPPED);
            blockImporterLock.writeLock().unlock();
            getMoreBlocksLock.writeLock().unlock();
            getMoreBlocksAutoPause.set(false);
            blockImporterAutoPause.set(false);
            logger.info("Block processing threads resumed after pop-off.");
        }
    }

    /** Gives {@link ForkProcessor} access to the chain operations without widening their visibility. */
    private final class ForkChainOperations implements ForkProcessor.ChainOperations {
        @Override
        public List<Block> popOffTo(Block commonBlock, List<Block> forkBlocks) {
            return BlockchainProcessorImpl.this.popOffTo(commonBlock, forkBlocks);
        }

        @Override
        public void pushBlock(Block block) throws BlockNotAcceptedException {
            BlockchainProcessorImpl.this.pushBlock(block);
        }

        @Override
        public void restoreBlock(Block block) throws BlockNotAcceptedException {
            BlockchainProcessorImpl.this.pushBlock(block, true);
        }
    }

    /**
     * CPU.VerifyBatchSize, or 1 if the batched scoop calculation does not match the Java plot
     * generation on this machine (see {@link BatchScoopSelfCheck}).
     */
    private int checkedVerifyBatchSize(PropertyService propertyService, Generator generator) {
        int batchSize = Math.max(1, propertyService.getInt(Props.CPU_VERIFY_BATCH_SIZE));
        if (batchSize == 1 || generator instanceof GeneratorImpl.MockGenerator) {
            return batchSize; // the mock generator returns no real scoops, its hits are mocked
        }
        long start = System.currentTimeMillis();
        if (!BatchScoopSelfCheck.matchesJavaPlots(generator, Signum.getFluxCapacitor())) {
            logger.error("Batched scoop calculation does not match the Java reference on this machine, "
                    + "verifying blocks one at a time (CPU.VerifyBatchSize = 1)");
            return 1;
        }
        logger.info("Batched scoop calculation self check passed in {} ms, CPU.VerifyBatchSize = {}",
                System.currentTimeMillis() - start, batchSize);
        return batchSize;
    }

    private List<Block> popOffTo(Block commonBlock, List<Block> forkBlocks) {

        int currentHeight = blockchain.getHeight();
        if (commonBlock.getHeight() < getMinRollbackHeight()) {
            autoPopOffBlocksCount.set(0);
            throw new IllegalArgumentException("Rollback to height " + commonBlock.getHeight() + " not supported, "
                    + "current height " + currentHeight);
        }
        if (!blockchain.hasBlock(commonBlock.getId())) {
            autoPopOffBlocksCount.set(0);
            logger.debug("Block {} not found in blockchain, nothing to pop off", commonBlock.getStringId());
            return Collections.emptyList();
        }
        if (commonBlock.getHeight() > currentHeight) {
            autoPopOffBlocksCount.set(0);
            logger.warn("Rollback to {} from {} is non-sense, ignoring pop off", commonBlock.getHeight(),
                    currentHeight);
            return Collections.emptyList();

        }
        List<Block> poppedOffBlocks = new ArrayList<>();
        synchronized (downloadCache) {
            synchronized (transactionProcessor.getUnconfirmedTransactionsSyncObj()) {
                Block block = blockchain.getLastBlock();
                isScanning.set(true);
                try {
                    stores.beginTransaction();
                    int blockHeight = block.getHeight();
                    beforeRollbackHeight.set(blockHeight);
                    autoPopOffBlocksCount.set(Math.max(beforeRollbackHeight.get() - commonBlock.getHeight(), 0));
                    int newRollbackHeight = commonBlock.getHeight();
                    autoLastPopOffHeight.set(newRollbackHeight);
                    blockListeners.notify(block, Event.BLOCK_AUTO_POPPED);
                    logger.info("Rollback to {} from {}", commonBlock.getHeight(), block.getHeight());
                    PopOffTimer rollback = PopOffTimer.start();
                    while (block.getId() != commonBlock.getId() && block.getId() != genesisBlockId) {
                        if (forkBlocks != null) {
                            for (Block fb : forkBlocks) {
                                if (fb.getHeight() == block.getHeight()
                                        && fb.getGeneratorId() == block.getGeneratorId()) {
                                    logger.info("Possible rewrite fork, ID {} block being monitored {}",
                                            block.getGeneratorId(), block.getHeight());
                                    blockService.watchBlock(block);
                                }
                            }
                        }
                        logger.debug("Popping block {} generator {} sig {}", block.getHeight(),
                                SignumID.fromLong(block.getGeneratorId()).getID(),
                                Hex.toHexString(block.getBlockSignature()));
                        logger.debug("Block timestamp {} base target {} difficulty {} commitment {}",
                                block.getTimestamp(), block.getBaseTarget(),
                                block.getCumulativeDifficulty(), block.getCommitment());
                        poppedOffBlocks.add(block);
                        block = popLastBlock();
                        logger.debug("Rolling back derived tables...");
                        for (DerivedTable table : derivedTableManager.getDerivedTables()) {
                            logger.debug("Rolling back {}", table.getTable());
                            table.rollback(block.getHeight());
                        }
                        indirectIncomingService.rollback(block.getHeight());
                        dbCacheManager.flushCache();
                        downloadCache.resetCache();
                        atProcessorCache.reset();
                        stores.commitTransaction();
                        autoPopOffBlocksCount.decrementAndGet();
                        blockListeners.notify(block, Event.BLOCK_AUTO_POPPED);
                        if (rollback.isProgressDue()) {
                            logger.info("Rollback in progress: {} blocks rolled back in {}, at height {}, {} to go",
                                    poppedOffBlocks.size(), rollback.elapsed(), block.getHeight(),
                                    autoPopOffBlocksCount.get());
                        }
                    }
                    logger.info("Rollback to {} done: {} blocks in {}", block.getHeight(), poppedOffBlocks.size(),
                            rollback.elapsed());
                } catch (RuntimeException e) {
                    stores.rollbackTransaction();
                    // Get block height from database
                    block = blockDb.findLastBlock();
                    blockchain.setLastBlock(block);
                    logger.error("Error popping off to {}", commonBlock.getHeight(), e);
                    logger.error("Setting blockchain height back to {}.", block.getHeight());
                    blockListeners.notify(block, Event.BLOCK_AUTO_POPPED);
                    throw e;
                } finally {
                    isScanning.set(false);
                    dbCacheManager.flushCache();
                    downloadCache.resetCache();
                    atProcessorCache.reset();
                    autoPopOffBlocksCount.set(0);
                    autoLastPopOffHeight.set(-1);
                    // Get block height from database
                    block = blockDb.findLastBlock();
                    blockchain.setLastBlock(block);
                    blockListeners.notify(block, Event.BLOCK_AUTO_POPPED);
                    stores.endTransaction();
                }
            }
        }
        return poppedOffBlocks;
    }

    private Block popLastBlock() {
        Block block = blockchain.getLastBlock();
        if (block.getId() == genesisBlockId) {
            throw new RuntimeException("Cannot pop off genesis block");
        }
        Block previousBlock = blockDb.findBlock(block.getPreviousBlockId());
        List<Transaction> txs = block.getTransactions();
        blockchain.setLastBlock(block, previousBlock);
        txs.forEach(Transaction::unsetBlock);
        blockDb.deleteBlocksFrom(block.getId());
        return previousBlock;
    }

    private int getBlockVersion() {
        return Signum.getFluxCapacitor().getValue(FluxValues.SMART_FEES) ? 4 : 3;
    }

    private boolean preCheckUnconfirmedTransaction(TransactionDuplicatesCheckerImpl transactionDuplicatesChecker,
            UnconfirmedTransactionStore unconfirmedTransactionStore, Transaction transaction) {
        boolean ok = !transactionDuplicatesChecker.hasAnyDuplicate(transaction)
                && !transactionDb.hasTransaction(transaction.getId());
        if (!ok) {
            unconfirmedTransactionStore.remove(transaction);
        } else {
            ok = hasAllReferencedTransactions(transaction, transaction.getTimestamp(), 0);
        }
        return ok;
    }

    @Override
    public void generateBlock(String secretPhrase, byte[] publicKey, Long nonce, long previousBlockId,
            BigInteger deadline) throws BlockNotAcceptedException {
        synchronized (downloadCache) {
            if (consistencyState.get() == ConsistencyState.INCONSISTENT) {
                logger.warn("block generation with an inconsistent database, might make you to mine alone in a fork");
            }
            downloadCache.lockCache(); // stop all incoming blocks.
            UnconfirmedTransactionStore unconfirmedTransactionStore = stores.getUnconfirmedTransactionStore();
            SortedSet<Transaction> orderedBlockTransactions = new TreeSet<>();

            int blockSize = Signum.getFluxCapacitor().getValue(FluxValues.MAX_NUMBER_TRANSACTIONS);
            int payloadSize = Signum.getFluxCapacitor().getValue(FluxValues.MAX_PAYLOAD_LENGTH);

            long totalAmountNqt = 0;
            long totalFeeNqt = 0;
            long totalFeeCashBackNqt = 0;
            long totalFeeBurntNqt = 0;
            int indirectsCount = 0;

            final Block previousBlock = blockchain.getLastBlock();
            if (previousBlock.getId() != previousBlockId) {
                logger.debug("Not generating a block: the last block changed since the nonce was submitted");
                downloadCache.unlockCache();
                return;
            }
            final int blockTimestamp = timeService.getEpochTime();
            if (!isDeadlinePassed(blockTimestamp, previousBlock, deadline)) {
                // e.g. the clock was set back since the generator checked the deadline: pushBlock would
                // reject the block, so try again on the generator's next run
                logger.debug("Not generating a block: the deadline has not passed at the block timestamp");
                downloadCache.unlockCache();
                return;
            }
            final int blockHeight = previousBlock.getHeight() + 1;

            // this is just an validation. which collects all valid transactions, which fit
            // into the block
            // finally all stuff is reverted so nothing is written to the db
            // the block itself with all transactions we found is pushed using pushBlock
            // which calls
            // accept (so it's going the same way like a received/synced block)
            try {
                stores.beginTransaction();

                final TransactionDuplicatesCheckerImpl transactionDuplicatesChecker = new TransactionDuplicatesCheckerImpl();

                ToLongFunction<Transaction> priorityCalculator = transaction -> {
                    int age = blockTimestamp + 1 - transaction.getTimestamp();
                    if (age < 0) {
                        age = 1;
                    }

                    long feePriority = transaction.getFeeNqt()
                            * (transaction.getSize() / Constants.ORDINARY_TRANSACTION_BYTES);
                    // So the age has less priority (60 minutes to increase the priority to the next
                    // level)
                    // TODO: consider giving priority based on the last sent transaction and not
                    // transaction age to improve spam protection
                    long priority = (feePriority * 60) + Signum.getFluxCapacitor().getValue(FluxValues.FEE_QUANT) * age;

                    return priority;
                };

                // Map of slot number -> transaction
                Map<Long, Transaction> transactionsToBeIncluded;
                Stream<Transaction> inclusionCandidates = unconfirmedTransactionStore.getAll().stream()
                        .filter(transaction -> // Normal filtering
                        transaction.getVersion() == transactionProcessor
                                .getTransactionVersion(previousBlock.getHeight())
                                && transaction.getExpiration() >= blockTimestamp
                                && transaction.getTimestamp() <= blockTimestamp + MAX_TIMESTAMP_DIFFERENCE
                                && (!Signum.getFluxCapacitor().getValue(FluxValues.AUTOMATED_TRANSACTION_BLOCK)
                                        || economicClustering.verifyFork(transaction)))
                        // ↓ Extra check for transactions that are to be considered
                        .filter(transaction -> preCheckUnconfirmedTransaction(transactionDuplicatesChecker,
                                unconfirmedTransactionStore, transaction));

                if (Signum.getFluxCapacitor().getValue(FluxValues.PRE_POC2)
                        && !Signum.getFluxCapacitor().getValue(FluxValues.SPEEDWAY)) {
                    // In this step we get all unconfirmed transactions and then sort them by slot,
                    // followed by priority
                    Map<Long, TreeMap<Long, Transaction>> unconfirmedTransactionsOrderedBySlotThenPriority = new HashMap<>();
                    inclusionCandidates.collect(Collectors.toMap(Function.identity(), priorityCalculator::applyAsLong))
                            .forEach((transaction, priority) -> {
                                long slot = (transaction.getFeeNqt() - (transaction.getFeeNqt() % FEE_QUANT_SIP3))
                                        / FEE_QUANT_SIP3;
                                slot = Math.min(Signum.getFluxCapacitor().getValue(FluxValues.MAX_NUMBER_TRANSACTIONS),
                                        slot);
                                TreeMap<Long, Transaction> utxInSlot = unconfirmedTransactionsOrderedBySlotThenPriority
                                        .get(slot);
                                if (utxInSlot == null) {
                                    // Use a tree map in reverse order so we automatically get a descending priority
                                    // list
                                    utxInSlot = new TreeMap<>(Collections.reverseOrder());
                                    unconfirmedTransactionsOrderedBySlotThenPriority.put(slot, utxInSlot);
                                }
                                // if we already have this identical priority, make sure they are unique
                                while (utxInSlot.get(priority) != null) {
                                    priority--;
                                }
                                utxInSlot.put(priority, transaction);
                            });

                    // Fill the unconfirmed transactions to be included from top to bottom
                    Map<Long, Transaction> slotTransactionsToBeincluded = new HashMap<>();
                    int maxSlot = Signum.getFluxCapacitor().getValue(FluxValues.MAX_NUMBER_TRANSACTIONS);
                    for (long slot = maxSlot; slot >= 1; slot--) {
                        boolean slotFilled = false;
                        for (long slotUnconfirmed = maxSlot; slotUnconfirmed >= slot; slotUnconfirmed--) {
                            // using a tree map we already have it naturally sorted by priority
                            TreeMap<Long, Transaction> candidateTxs = unconfirmedTransactionsOrderedBySlotThenPriority
                                    .get(slotUnconfirmed);
                            if (candidateTxs != null) {
                                Iterator<Transaction> itTx = candidateTxs.values().iterator();
                                while (itTx.hasNext()) {
                                    Transaction tx = itTx.next();

                                    slotTransactionsToBeincluded.put(slot, tx);
                                    itTx.remove();
                                    slotFilled = true;
                                    break;
                                }
                                if (slotFilled) {
                                    break;
                                }
                            }
                        }
                    }
                    transactionsToBeIncluded = slotTransactionsToBeincluded;
                } else {
                    // Just confirm transactions by the highest priority
                    Stream<Transaction> transactionsOrderedByPriority = inclusionCandidates
                            .sorted(new Comparator<Transaction>() {
                                @Override
                                public int compare(Transaction t1, Transaction t2) {
                                    return Long.compare(priorityCalculator.applyAsLong(t2),
                                            priorityCalculator.applyAsLong(t1));
                                }
                            });
                    Map<Long, Transaction> transactionsOrderedBySlot = new HashMap<>();
                    AtomicLong currentSlot = new AtomicLong(1);
                    transactionsOrderedByPriority
                            .forEach(tx -> { // This should do highest priority to lowest priority
                                transactionsOrderedBySlot.put(currentSlot.get(), tx);
                                currentSlot.incrementAndGet();
                            });
                    transactionsToBeIncluded = transactionsOrderedBySlot;
                }

                int maxIndirects = Signum.getPropertyService().getInt(Props.MAX_INDIRECTS_PER_BLOCK);
                long feeQuant = Signum.getFluxCapacitor().getValue(FluxValues.FEE_QUANT);
                transactionService.startNewBlock();
                for (Map.Entry<Long, Transaction> entry : transactionsToBeIncluded.entrySet()) {
                    Transaction transaction = entry.getValue();

                    if (blockSize <= 0 || payloadSize <= 0) {
                        break;
                    } else if (transaction.getSize() > payloadSize) {
                        continue;
                    }

                    int txIndirects = transaction.getType().getIndirectIncomings(transaction).size();
                    if (indirectsCount + txIndirects > maxIndirects) {
                        // skip this transaction, max indirects per block reached
                        continue;
                    }
                    indirectsCount += txIndirects;

                    long slot = entry.getKey();
                    long slotFee = Signum.getFluxCapacitor().getValue(FluxValues.PRE_POC2) ? slot * FEE_QUANT_SIP3
                            : ONE_SIGNA;
                    if (Signum.getFluxCapacitor().getValue(FluxValues.SPEEDWAY)) {
                        // we already got the list by priority, no need to check the fees again
                        slotFee = feeQuant;
                    }
                    if (transaction.getFeeNqt() >= slotFee) {
                        if (transactionService.applyUnconfirmed(transaction)) {
                            try {
                                transactionService.validate(transaction);
                                payloadSize -= transaction.getSize();
                                totalAmountNqt = Convert.safeAdd(totalAmountNqt, transaction.getAmountNqt());
                                totalFeeNqt = Convert.safeAdd(totalFeeNqt, transaction.getFeeNqt());
                                if (Signum.getFluxCapacitor().getValue(FluxValues.SMART_FEES, blockHeight)) {
                                    totalFeeCashBackNqt = Convert.safeAdd(totalFeeCashBackNqt, transaction.getFeeNqt()
                                            / propertyService.getInt(Props.CASH_BACK_FACTOR));
                                }
                                orderedBlockTransactions.add(transaction);
                                blockSize--;
                            } catch (SignumException.NotCurrentlyValidException e) {
                                transactionService.undoUnconfirmed(transaction);
                            } catch (SignumException.ValidationException e) {
                                unconfirmedTransactionStore.remove(transaction);
                                transactionService.undoUnconfirmed(transaction);
                            }
                        } else {
                            // Drop duplicates and transactions that cannot be applied
                            unconfirmedTransactionStore.remove(transaction);
                        }
                    }
                }

                if (subscriptionService.isEnabled()) {
                    subscriptionService.clearRemovals();
                    long subscriptionFeeNqt = subscriptionService.calculateFees(blockTimestamp, blockHeight);
                    totalFeeNqt = Convert.safeAdd(totalFeeNqt, subscriptionFeeNqt);
                    if (Signum.getFluxCapacitor().getValue(FluxValues.SMART_FEES, blockHeight)) {
                        totalFeeBurntNqt = Convert.safeAdd(totalFeeBurntNqt, subscriptionFeeNqt);
                    }
                }
            } catch (Exception e) {
                stores.rollbackTransaction();
                throw e;
            } finally {
                stores.rollbackTransaction();
                stores.endTransaction();
            }

            // ATs for block
            long generatorId = Account.getId(publicKey);
            AT.clearPending(blockHeight, generatorId);
            AtBlock atBlock = AtController.getCurrentBlockATs(payloadSize, blockHeight, generatorId, indirectsCount);
            byte[] byteAts = atBlock.getBytesForBlock();

            // digesting AT Bytes
            if (byteAts != null) {
                payloadSize -= byteAts.length;
                totalFeeNqt = Convert.safeAdd(totalFeeNqt, atBlock.getTotalFees());
                if (Signum.getFluxCapacitor().getValue(FluxValues.SMART_FEES, blockHeight)) {
                    totalFeeBurntNqt = Convert.safeAdd(totalFeeBurntNqt, atBlock.getTotalFees());
                }
                totalAmountNqt = Convert.safeAdd(totalAmountNqt, atBlock.getTotalAmount());
            }

            // ATs for block

            MessageDigest digest = Crypto.sha256();
            orderedBlockTransactions.forEach(transaction -> digest.update(transaction.getBytes()));
            byte[] payloadHash = digest.digest();
            byte[] generationSignature = generator.calculateGenerationSignature(
                    previousBlock.getGenerationSignature(), previousBlock.getGeneratorId());
            Block block;
            byte[] previousBlockHash = Crypto.sha256().digest(previousBlock.getBytes());
            try {
                block = new Block(getBlockVersion(), blockTimestamp,
                        previousBlock.getId(), totalAmountNqt, totalFeeNqt, totalFeeCashBackNqt, totalFeeBurntNqt,
                        Signum.getFluxCapacitor().getValue(FluxValues.MAX_PAYLOAD_LENGTH) - payloadSize, payloadHash,
                        publicKey,
                        generationSignature, null, previousBlockHash, new ArrayList<>(orderedBlockTransactions), nonce,
                        byteAts, previousBlock.getHeight(), Constants.INITIAL_BASE_TARGET);
            } catch (SignumException.ValidationException e) {
                // shouldn't happen because all transactions are already validated
                logger.info("Error generating block", e);
                return;
            }
            block.sign(secretPhrase);
            blockService.setPrevious(block, previousBlock);
            try {
                blockService.preVerify(block, previousBlock);
                pushBlock(block);
                blockListeners.notify(block, Event.BLOCK_GENERATED);
                if (logger.isDebugEnabled()) {
                    logger.debug("Account {} generated block {} at height {}",
                            Convert.toUnsignedLong(block.getGeneratorId()), block.getStringId(), block.getHeight());
                }
                downloadCache.resetCache();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } catch (TransactionNotAcceptedException e) {
                logger.debug("Generate block failed: {}", e.getMessage());
                Transaction transaction = e.getTransaction();
                logger.debug("Removing invalid transaction: {}", transaction.getStringId());
                unconfirmedTransactionStore.remove(transaction);
                throw e;
            } catch (BlockNotAcceptedException e) {
                logger.debug("Generate block failed: {}", e.getMessage());
                throw e;
            }
        } // end synchronized cache
    }

    private boolean hasAllReferencedTransactions(Transaction transaction, int timestamp, int count) {
        // TODO: consider cleaning this method after the upgrade.
        if (transaction.getReferencedTransactionFullHash() == null) {
            if (Signum.getFluxCapacitor().getValue(FluxValues.SPEEDWAY)) {
                return true;
            }
            return timestamp - transaction.getTimestamp() < 60 * 1440 * 60 && count < 10;
        }
        transaction = transactionDb.findTransactionByFullHash(transaction.getReferencedTransactionFullHash());
        if (!subscriptionService.isEnabled() && transaction != null && transaction.getSignature() == null) {
            transaction = null;
        }
        if (Signum.getFluxCapacitor().getValue(FluxValues.SPEEDWAY)) {
            // No need to go deeper checking, if it is on the DB and confirmed already
            return transaction != null;
        }
        return transaction != null && hasAllReferencedTransactions(transaction, timestamp, count + 1);
    }
}
