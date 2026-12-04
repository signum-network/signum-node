package brs;

import brs.common.QuickMocker;
import brs.crypto.Crypto;
import brs.db.BlockDb;
import brs.db.TransactionDb;
import brs.db.cache.DBCacheManagerImpl;
import brs.db.store.BlockchainStore;
import brs.db.store.DerivedTableManager;
import brs.db.store.Stores;
import brs.fluxcapacitor.FluxCapacitor;
import brs.fluxcapacitor.FluxValues;
import brs.peer.Peer;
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
import brs.transactionduplicates.TransactionDuplicationKey;
import brs.util.DownloadCacheImpl;
import brs.util.ThreadPool;
import org.jooq.exception.DataAccessException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.mockito.MockedStatic;
import org.slf4j.Logger;
import com.google.gson.JsonObject;

import java.io.ByteArrayOutputStream;
import java.math.BigInteger;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Drives {@code pushBlock} through the block importer thread, with all collaborators mocked,
 * to cover how failed pushes are recovered from.
 */
class BlockchainProcessorImplTest {

    private static final long GENESIS_BLOCK_ID = 1L;
    private static final int TIP_HEIGHT = Constants.MAX_ROLLBACK - 1;
    private static final int EPOCH_TIME = 1_000_000;

    private MockedStatic<Signum> signumMock;
    private FluxCapacitor fluxCapacitor;

    private ThreadPool threadPool;
    private BlockService blockService;
    private TransactionProcessorImpl transactionProcessor;
    private BlockchainImpl blockchain;
    private PropertyService propertyService;
    private TransactionDb transactionDb;
    private BlockDb blockDb;
    private BlockchainStore blockchainStore;
    private Stores stores;
    private TransactionService transactionService;
    private DownloadCacheImpl downloadCache;
    private AccountService accountService;
    private ClockDriftMonitor clockDriftMonitor;

    private Block tip;
    private Block persistedTip;
    private Block block;
    private Transaction firstTransaction;
    private Transaction secondTransaction;

    @BeforeEach
    void setUp() throws Exception {
        ThreadPool.running.set(true);

        propertyService = mock(PropertyService.class);
        when(propertyService.getString(Props.GENESIS_BLOCK_ID)).thenReturn(Long.toUnsignedString(GENESIS_BLOCK_ID));
        when(propertyService.getBoolean(Props.AUTO_POP_OFF_ENABLED)).thenReturn(true);
        when(propertyService.getBoolean(Props.DB_TRIM_DERIVED_TABLES)).thenReturn(true);
        configureBackoff(60_000, 60_000, 5);

        fluxCapacitor = QuickMocker.fluxCapacitorEnabledFunctionalities();
        doReturn(1000).when(fluxCapacitor).getValue(eq(FluxValues.MAX_PAYLOAD_LENGTH), anyInt());
        signumMock = mockStatic(Signum.class);
        signumMock.when(Signum::getFluxCapacitor).thenReturn(fluxCapacitor);
        signumMock.when(Signum::getPropertyService).thenReturn(propertyService);

        threadPool = mock(ThreadPool.class);
        blockService = mock(BlockService.class);
        transactionProcessor = mock(TransactionProcessorImpl.class);
        blockchain = mock(BlockchainImpl.class);
        transactionDb = mock(TransactionDb.class);
        blockDb = mock(BlockDb.class);
        blockchainStore = mock(BlockchainStore.class);
        stores = mock(Stores.class);
        transactionService = mock(TransactionService.class);
        downloadCache = mock(DownloadCacheImpl.class);
        accountService = mock(AccountService.class);
        clockDriftMonitor = mock(ClockDriftMonitor.class);

        when(transactionProcessor.getUnconfirmedTransactionsSyncObj()).thenReturn(new Object());
        when(transactionService.verifyPublicKey(any())).thenReturn(true);
        when(transactionService.applyUnconfirmed(any())).thenReturn(true);
        when(blockService.verifyBlockSignature(any())).thenReturn(true);
        when(blockService.verifyGenerationSignature(any())).thenReturn(true);

        tip = block(10L, TIP_HEIGHT, 100);
        persistedTip = block(9L, TIP_HEIGHT - 1, 50);
        when(tip.getBytes()).thenReturn(new byte[] {1, 2, 3});
        when(blockchain.getLastBlock()).thenReturn(tip);
        when(blockchain.getHeight()).thenReturn(TIP_HEIGHT);
        when(blockDb.hasBlock(GENESIS_BLOCK_ID)).thenReturn(true);
        when(blockDb.findLastBlock()).thenReturn(tip);

        firstTransaction = transaction(101L);
        secondTransaction = transaction(102L);
        block = childOf(tip, 11L, List.of(firstTransaction, secondTransaction));
        when(downloadCache.size()).thenReturn(1);
        when(downloadCache.getNextBlock(tip.getId())).thenReturn(block);
    }

    @AfterEach
    void tearDown() {
        if (signumMock != null) {
            signumMock.close();
        }
    }

    @Test
    void testImportBlock_GivenPersistenceFailure_ReloadsTipFromDatabaseAfterRollback() {
        Runnable importer = createImporter();
        doThrow(new DataAccessException("foreign key constraint fails")).when(accountService).flushAccountTable();
        when(blockDb.findLastBlock()).thenReturn(persistedTip);

        assertDoesNotThrow(importer::run);

        InOrder order = inOrder(stores, blockDb, blockchain, downloadCache);
        order.verify(stores).rollbackTransaction();
        order.verify(stores).endTransaction();
        order.verify(blockDb).findLastBlock();
        order.verify(blockchain).setLastBlock(persistedTip);
        order.verify(downloadCache).resetCache();
        verify(stores, never()).commitTransaction();
    }

    @Test
    void testImportBlock_GivenPreVerifiedBlockBelowHardening_SkipsGenerationSignature() throws Exception {
        Runnable importer = createImporter();
        when(downloadCache.size()).thenReturn(1, 0);

        assertDoesNotThrow(importer::run);

        // below the activation height the existing chain stays valid
        verify(blockService, never()).verifyGenerationSignature(block);
        verify(stores).commitTransaction();
    }

    @Test
    void testImportBlock_GivenPreVerifiedBlock_ChecksGenerationSignature() throws Exception {
        Runnable importer = createImporter();
        when(downloadCache.size()).thenReturn(1, 0);
        QuickMocker.enableFrom(fluxCapacitor, FluxValues.HARDENING, block.getHeight());

        assertDoesNotThrow(importer::run);

        // pre-verification only computes the PoC time; the generation signature and the
        // deadline are checked when the block is pushed
        verify(blockService).verifyGenerationSignature(block);
        verify(stores).commitTransaction();
    }

    @Test
    void testImportBlock_GivenPreVerifiedBlockWithInvalidGenerationSignature_RejectsBlock() throws Exception {
        Runnable importer = createImporter();
        when(downloadCache.size()).thenReturn(1, 0);
        when(blockService.verifyGenerationSignature(block)).thenReturn(false);
        QuickMocker.enableFrom(fluxCapacitor, FluxValues.HARDENING, block.getHeight());

        assertDoesNotThrow(importer::run);

        verify(blockService).verifyGenerationSignature(block);
        verify(blockService, never()).verifyBlockSignature(block);
        verify(stores, never()).commitTransaction();
        verify(blockchain, never()).setLastBlock(block);
    }

    @Test
    void testImportBlock_GivenPersistenceFailure_ReturnsTransactionsToPool() {
        Runnable importer = createImporter();
        doThrow(new DataAccessException("connection lost")).when(accountService).flushAccountTable();

        importer.run();

        verify(transactionProcessor).removeForgedTransactions(block.getTransactions());
        verify(transactionProcessor).processLater(block.getTransactions());
    }

    @Test
    void testImportBlock_GivenFailureBeforeTransactionsRemoved_DoesNotTouchPool() {
        Runnable importer = createImporter();
        doThrow(new DataAccessException("connection lost")).when(blockService).setPrevious(any(), any());

        importer.run();

        verify(transactionProcessor, never()).removeForgedTransactions(any());
        verify(transactionProcessor, never()).processLater(any());
        verify(stores).rollbackTransaction();
    }

    @Test
    void testImportBlock_GivenSqliteBusy_KeepsDownloadCache() {
        Runnable importer = createImporter();
        doThrow(new DataAccessException("SQL [update]", new SQLException("[SQLITE_BUSY] The database file is locked")))
                .when(accountService).flushAccountTable();

        assertDoesNotThrow(importer::run);

        verify(stores).rollbackTransaction();
        verify(downloadCache, never()).resetCache();
    }

    @Test
    void testImportBlock_GivenPersistenceFailure_DelaysNextImport() {
        Runnable importer = createImporter();
        doThrow(new DataAccessException("connection lost")).when(accountService).flushAccountTable();

        importer.run();
        importer.run();

        verify(downloadCache, times(1)).getNextBlock(anyLong());
    }

    @Test
    void testImportBlock_GivenRepeatedFailuresAtThreshold_TriggersAutoPopOff() throws InterruptedException {
        configureBackoff(1, 1, 1);
        Runnable importer = createImporter();
        doThrow(new DataAccessException("connection lost")).when(accountService).flushAccountTable();
        IllegalStateException popOffReached = new IllegalStateException("pop off reached");
        when(blockchain.getBlockAtHeight(anyInt())).thenThrow(popOffReached);

        // autoPopOff doesn't pop anything on the first failure at a height
        importer.run();
        verify(blockchain, never()).getBlockAtHeight(anyInt());
        TimeUnit.MILLISECONDS.sleep(20);

        IllegalStateException thrown = assertThrows(IllegalStateException.class, importer::run);

        verify(blockchain).getBlockAtHeight(TIP_HEIGHT - 1);
        assertSame(popOffReached, thrown);
    }

    @Test
    void testImportBlock_GivenRepeatedlyRejectedTransaction_TriggersAutoPopOff() throws Exception {
        Runnable importer = createImporter();
        // the block passed the signature checks: a rejected transaction may come from this node's state
        when(transactionService.applyUnconfirmed(secondTransaction)).thenReturn(false);
        // the importer catches the failing pop off and goes on, so the cache is empty after it
        when(downloadCache.size()).thenReturn(1, 1, 0);
        when(blockchain.getBlockAtHeight(anyInt())).thenThrow(new IllegalStateException("pop off reached"));

        // autoPopOff doesn't pop anything on the first failure at a height
        importer.run();
        verify(blockchain, never()).getBlockAtHeight(anyInt());

        importer.run();

        verify(blockchain).getBlockAtHeight(TIP_HEIGHT - 1);
    }

    @Test
    void testImportBlock_GivenRepeatedlyInvalidBlockSignature_BlacklistsPeerWithoutPopOff() throws Exception {
        Runnable importer = createImporter();
        Peer peer = peerOf(block);
        // e.g. a block announced with an existing generator's key but signed without its passphrase
        when(blockService.verifyBlockSignature(block)).thenReturn(false);
        when(downloadCache.size()).thenReturn(1, 1, 1, 0);

        for (int i = 0; i < 3; i++) {
            importer.run();
        }

        verify(downloadCache, times(3)).getNextBlock(anyLong());
        verify(blockchain, never()).getBlockAtHeight(anyInt());
        assertBlacklistedFor(peer, BlockchainProcessor.UnauthenticatedBlockException.class);
    }

    @Test
    void testImportBlock_GivenRepeatedlyInvalidGenerationSignature_BlacklistsPeerWithoutPopOff() throws Exception {
        Runnable importer = createImporter();
        Peer peer = peerOf(block);
        // a block that anyone can sign with a fresh key, but without a nonce that meets the deadline
        when(blockService.verifyGenerationSignature(block)).thenReturn(false);
        QuickMocker.enableFrom(fluxCapacitor, FluxValues.HARDENING, block.getHeight());
        when(downloadCache.size()).thenReturn(1, 1, 1, 0);

        for (int i = 0; i < 3; i++) {
            importer.run();
        }

        verify(blockchain, never()).getBlockAtHeight(anyInt());
        assertBlacklistedFor(peer, BlockchainProcessor.UnauthenticatedBlockException.class);
    }

    @Test
    void testImportBlock_GivenTimestampNotAfterThePreviousBlock_BlacklistsPeerWithoutPopOff() {
        Runnable importer = createImporter();
        Peer peer = peerOf(block);
        // invalid with every clock, so not out of order
        int tipTimestamp = tip.getTimestamp();
        when(block.getTimestamp()).thenReturn(tipTimestamp);
        when(downloadCache.size()).thenReturn(1, 1, 1, 0);

        for (int i = 0; i < 3; i++) {
            importer.run();
        }

        verify(blockchain, never()).getBlockAtHeight(anyInt());
        verify(stores, never()).commitTransaction();
        assertBlacklistedFor(peer, BlockchainProcessor.UnauthenticatedBlockException.class);
    }

    @Test
    void testImportBlock_GivenUnsignedBlockAheadOfTheClock_RejectsItForTheSignature() throws Exception {
        Runnable importer = createImporter();
        Peer peer = peerOf(block);
        when(block.getTimestamp()).thenReturn(EPOCH_TIME + 16);
        when(blockService.verifyBlockSignature(block)).thenReturn(false);
        when(downloadCache.size()).thenReturn(1, 0);

        importer.run();

        // as an out-of-order block, the peer would not be blacklisted and could send it again and again
        assertBlacklistedFor(peer, BlockchainProcessor.UnauthenticatedBlockException.class);
    }

    @Test
    void testImportBlock_GivenSignedBlockAheadOfTheClock_RejectsItAsOutOfOrder() {
        Runnable importer = createImporter();
        Peer peer = peerOf(block);
        when(block.getTimestamp()).thenReturn(EPOCH_TIME + 16);
        when(downloadCache.size()).thenReturn(1, 0);

        importer.run();

        verify(stores, never()).commitTransaction();
        assertBlacklistedFor(peer, BlockchainProcessor.BlockOutOfOrderException.class);
    }

    @Test
    void testIsPopOffReason_GivenOutOfOrderBlock_ReturnsFalse() {
        assertFalse(BlockchainProcessorImpl.isPopOffReason(
                new BlockchainProcessor.BlockOutOfOrderException("ahead of the clock")));
    }

    @Test
    void testIsPopOffReason_GivenUnauthenticatedBlock_ReturnsFalse() {
        assertFalse(BlockchainProcessorImpl.isPopOffReason(
                new BlockchainProcessor.UnauthenticatedBlockException("invalid block signature")));
    }

    @Test
    void testIsPopOffReason_GivenRejectedTransaction_ReturnsTrue() {
        assertTrue(BlockchainProcessorImpl.isPopOffReason(
                new BlockchainProcessor.TransactionNotAcceptedException("not accepted", firstTransaction)));
    }

    @Test
    void testIsPopOffReason_GivenOtherRejectionAfterTheSignatureChecks_ReturnsTrue() {
        assertTrue(BlockchainProcessorImpl.isPopOffReason(
                new BlockchainProcessor.BlockNotAcceptedException("remaining amount doesn't add up")));
    }

    @Test
    void testAheadOfClockMessage_GivenBlockAheadOfTheClock_NamesBlockAndSecondsAhead() {
        Block ahead = block(-2L, 0, EPOCH_TIME + 17);

        String message = BlockchainProcessorImpl.aheadOfClockMessage(ahead, 42, EPOCH_TIME);

        assertEquals("Block 18446744073709551614 at height 42 is 17 s ahead of this node's clock (at most 15 s): "
                + "timestamp " + (EPOCH_TIME + 17) + ", current time " + EPOCH_TIME
                + ". If this happens for every new block, check the system clock", message);
    }

    @Test
    void testLogBlockNotAccepted_GivenOutOfOrderBlock_WarnsWithoutStackTrace() {
        Logger log = mock(Logger.class);

        BlockchainProcessorImpl.logBlockNotAccepted(log,
                new BlockchainProcessor.BlockOutOfOrderException("17 s ahead of this node's clock"));

        verify(log).warn("Block not accepted yet, trying again: {}", "17 s ahead of this node's clock");
        verify(log, never()).error(anyString(), any(Throwable.class));
    }

    @Test
    void testLogBlockNotAccepted_GivenRejectedBlock_LogsErrorWithStackTrace() {
        Logger log = mock(Logger.class);
        BlockchainProcessor.BlockNotAcceptedException rejection =
                new BlockchainProcessor.UnauthenticatedBlockException("invalid block signature");

        BlockchainProcessorImpl.logBlockNotAccepted(log, rejection);

        verify(log).error("Block not accepted", rejection);
        verify(log, never()).warn(anyString(), any(Object.class));
    }

    @Test
    void testImportBlock_GivenBlockRepeatedlyAheadOfTheClock_DoesNotPopOff() {
        Runnable importer = createImporter();
        // more than the 15 s a block may be ahead, as for every new block when the clock runs behind
        when(block.getTimestamp()).thenReturn(EPOCH_TIME + 16);
        // one block per run; empty afterwards, so that a failing pop off cannot keep the importer going
        when(downloadCache.size()).thenReturn(1, 1, 1, 0);

        for (int i = 0; i < 3; i++) {
            importer.run();
        }

        verify(downloadCache, times(3)).getNextBlock(anyLong());
        verify(blockchain, never()).getBlockAtHeight(anyInt());
    }

    @Test
    void testImportBlock_GivenFailuresBelowThreshold_DoesNotPopOff() throws InterruptedException {
        configureBackoff(1, 1, 5);
        Runnable importer = createImporter();
        doThrow(new DataAccessException("connection lost")).when(accountService).flushAccountTable();

        for (int i = 0; i < 4; i++) {
            importer.run();
            TimeUnit.MILLISECONDS.sleep(10);
        }

        verify(downloadCache, times(4)).getNextBlock(anyLong());
        verify(blockchain, never()).getBlockAtHeight(anyInt());
    }

    @Test
    void testImportBlock_GivenRejectedTransaction_ReturnsOtherTransactionsToPool() {
        Runnable importer = createImporter();
        when(transactionService.applyUnconfirmed(secondTransaction)).thenReturn(false);

        assertDoesNotThrow(importer::run);

        verify(transactionProcessor).processLater(List.of(firstTransaction));
        verify(blockchain).setLastBlock(tip);
        verify(blockDb, never()).findLastBlock();
    }

    @Test
    void testImportBlock_GivenSuccessfulPush_CommitsAndRemovesBlockFromCache() {
        Runnable importer = createImporter();
        when(downloadCache.size()).thenReturn(1, 0);

        assertDoesNotThrow(importer::run);

        verify(stores).commitTransaction();
        verify(downloadCache).removeBlock(block);
        verify(stores, never()).rollbackTransaction();
        verify(transactionProcessor, never()).processLater(any());
    }

    @Test
    void testImportBlock_GivenMaintenanceFailureAfterCommit_KeepsBlockAndContinuesImporting() {
        Block maintenanceBlock = childOf(tip, 12L, List.of());
        when(maintenanceBlock.getHeight()).thenReturn(Constants.MAX_ROLLBACK);
        when(downloadCache.getNextBlock(tip.getId())).thenReturn(maintenanceBlock);
        // a second block is waiting: the importer must not stop after the maintenance failure
        when(downloadCache.size()).thenReturn(1, 1, 0);
        Runnable importer = createImporter();
        // after construction, which checks the database state as well
        when(blockchain.getTotalMined()).thenThrow(new DataAccessException("lock wait timeout exceeded"));

        assertDoesNotThrow(importer::run);

        verify(blockchain, times(2)).getTotalMined();
        verify(stores, times(2)).commitTransaction();
        verify(downloadCache, times(2)).removeBlock(maintenanceBlock);
        verify(stores, never()).rollbackTransaction();
        verify(downloadCache, never()).resetCache();
        verify(blockchain, never()).setLastBlock(tip);
    }

    @Test
    void mustVerifyGenerationSignature_GivenBlockFromHardening_ReturnsTrue() {
        QuickMocker.enableFrom(fluxCapacitor, FluxValues.HARDENING, 100);

        assertTrue(BlockchainProcessorImpl.mustVerifyGenerationSignature(block, 100, false));
    }

    @Test
    void mustVerifyGenerationSignature_GivenRestoredBlockFromHardening_ReturnsFalse() {
        QuickMocker.enableFrom(fluxCapacitor, FluxValues.HARDENING, 100);

        assertFalse(BlockchainProcessorImpl.mustVerifyGenerationSignature(block, 100, true));
    }

    @Test
    void mustVerifyGenerationSignature_GivenPreVerifiedBlockBelowHardening_ReturnsFalse() {
        QuickMocker.enableFrom(fluxCapacitor, FluxValues.HARDENING, 100);

        assertFalse(BlockchainProcessorImpl.mustVerifyGenerationSignature(block, 99, false));
    }

    @Test
    void mustVerifyGenerationSignature_GivenUnverifiedBlockBelowHardening_ReturnsTrueEvenWhenRestored() {
        // Arrange: below the activation height a block whose pre-verification failed is checked, as before
        QuickMocker.enableFrom(fluxCapacitor, FluxValues.HARDENING, 100);
        when(block.isVerified()).thenReturn(false);

        // Act + Assert
        assertTrue(BlockchainProcessorImpl.mustVerifyGenerationSignature(block, 99, false));
        assertTrue(BlockchainProcessorImpl.mustVerifyGenerationSignature(block, 99, true));
    }

    @Test
    void generateBlock_GivenLastBlockChangedSinceTheNonce_GeneratesNothing() throws Exception {
        // Arrange
        doReturn(255).when(fluxCapacitor).getValue(FluxValues.MAX_NUMBER_TRANSACTIONS);
        doReturn(1000).when(fluxCapacitor).getValue(FluxValues.MAX_PAYLOAD_LENGTH);
        BlockchainProcessorImpl processor = createProcessor();

        // Act: the nonce was submitted for another block than the tip
        processor.generateBlock("secret", new byte[32], 7L, tip.getId() + 1, BigInteger.ZERO);

        // Assert
        verify(downloadCache).unlockCache();
        verify(stores, never()).beginTransaction();
        verify(blockService, never()).preVerify(any(), any());
    }

    @Test
    void testGenerateBlock_GivenDeadlineNotPassedAtTheBlockTimestamp_GeneratesNothing() throws Exception {
        // Arrange
        doReturn(255).when(fluxCapacitor).getValue(FluxValues.MAX_NUMBER_TRANSACTIONS);
        doReturn(1000).when(fluxCapacitor).getValue(FluxValues.MAX_PAYLOAD_LENGTH);
        BlockchainProcessorImpl processor = createProcessor();
        // e.g. the clock was set back after the generator checked the deadline
        BigInteger deadline = BigInteger.valueOf(EPOCH_TIME - tip.getTimestamp());

        // Act
        processor.generateBlock("secret", new byte[32], 7L, tip.getId(), deadline);

        // Assert
        verify(downloadCache).unlockCache();
        verify(stores, never()).beginTransaction();
        verify(blockService, never()).preVerify(any(), any());
    }

    @Test
    void testIsDeadlinePassed_GivenElapsedTimeEqualToDeadline_ReturnsFalse() {
        assertFalse(BlockchainProcessorImpl.isDeadlinePassed(tip.getTimestamp() + 240, tip, BigInteger.valueOf(240)));
    }

    @Test
    void testIsDeadlinePassed_GivenElapsedTimeAboveDeadline_ReturnsTrue() {
        assertTrue(BlockchainProcessorImpl.isDeadlinePassed(tip.getTimestamp() + 241, tip, BigInteger.valueOf(240)));
    }

    @Test
    void testIsDeadlinePassed_GivenTimestampBeforeThePreviousBlock_ReturnsFalse() {
        assertFalse(BlockchainProcessorImpl.isDeadlinePassed(tip.getTimestamp() - 1, tip, BigInteger.ZERO));
    }

    @Test
    void constructor_GivenParallelDownloadEnabled_ShutdownStopsFetcherThreads() throws Exception {
        // Arrange
        when(propertyService.getBoolean(Props.SYNC_PARALLEL_DOWNLOAD)).thenReturn(true);
        when(propertyService.getInt(Props.SYNC_PARALLEL_DOWNLOAD_PEERS)).thenReturn(4);
        when(propertyService.getInt(Props.SYNC_PARALLEL_DOWNLOAD_BLOCKS_PER_PEER)).thenReturn(100);
        Set<Thread> before = fetcherThreads();
        BlockchainProcessorImpl processor = createProcessor();
        Set<Thread> started = fetcherThreads();
        started.removeAll(before);
        assertEquals(3, started.size()); // the feeder segment runs on the download thread

        // Act
        processor.shutdown();

        // Assert
        for (Thread thread : started) {
            thread.join(5_000);
            assertFalse(thread.isAlive(), thread.getName() + " still running");
        }
    }

    @Test
    void constructor_GivenParallelDownloadDisabled_CreatesNoFetcherThreads() {
        when(propertyService.getBoolean(Props.SYNC_PARALLEL_DOWNLOAD)).thenReturn(false);
        when(propertyService.getInt(Props.SYNC_PARALLEL_DOWNLOAD_PEERS)).thenReturn(4);
        Set<Thread> before = fetcherThreads();

        createProcessor();

        Set<Thread> after = fetcherThreads();
        after.removeAll(before);
        assertTrue(after.isEmpty());
    }

    @Test
    void isDownloadStopRequested_GivenManualPause_ReturnsTrue() {
        BlockchainProcessorImpl processor = createProcessor();
        assertFalse(processor.isDownloadStopRequested());

        processor.setGetMoreBlocksPause(true);

        assertTrue(processor.isDownloadStopRequested());
    }

    @Test
    void isDownloadStopRequested_GivenDownloadsSwitchedOff_ReturnsTrue() {
        BlockchainProcessorImpl processor = createProcessor();

        processor.setGetMoreBlocks(false);

        assertTrue(processor.isDownloadStopRequested());
    }

    @Test
    void testImportBlock_GivenBlockPushed_ReportsItToClockDriftMonitor() {
        Runnable importer = createImporter();
        // the mocked chain does not advance, so offer the block only once to end the import loop
        when(downloadCache.getNextBlock(tip.getId())).thenReturn(block, (Block) null);
        long id = block.getId();
        int height = block.getHeight();
        int timestamp = block.getTimestamp();

        importer.run();

        verify(clockDriftMonitor).onBlockPushed(id, height, timestamp);
    }

    @Test
    void testImportBlock_GivenPersistenceFailure_DoesNotReportBlockAsPushed() {
        Runnable importer = createImporter();
        doThrow(new DataAccessException("connection lost")).when(accountService).flushAccountTable();

        importer.run();

        verify(clockDriftMonitor, never()).onBlockPushed(anyLong(), anyInt(), anyInt());
    }

    @Test
    void processPeerBlock_GivenFollowUpBlock_RecordsArrivalBeforeAddingIt() throws Exception {
        BlockchainProcessorImpl processor = createProcessor();
        when(downloadCache.getLastBlock()).thenReturn(tip);
        Block announced = childOf(tip, 12L, List.of());
        when(downloadCache.addBlock(announced)).thenReturn(true);

        try (MockedStatic<Block> blockMock = mockStatic(Block.class)) {
            blockMock.when(() -> Block.parseBlock(any(JsonObject.class), anyInt())).thenReturn(announced);

            processor.processPeerBlock(new JsonObject(), mock(Peer.class));
        }

        InOrder order = inOrder(clockDriftMonitor, downloadCache);
        order.verify(clockDriftMonitor).onBlockReceived(12L);
        order.verify(downloadCache).addBlock(announced);
    }

    @Test
    void processPeerBlock_GivenBlockNotFollowingCache_StillRecordsArrival() throws Exception {
        BlockchainProcessorImpl processor = createProcessor();
        when(downloadCache.getLastBlock()).thenReturn(tip);
        long forkParentId = persistedTip.getId();
        Block announced = block(12L, TIP_HEIGHT, 4321);
        when(announced.getPreviousBlockId()).thenReturn(forkParentId);

        try (MockedStatic<Block> blockMock = mockStatic(Block.class)) {
            blockMock.when(() -> Block.parseBlock(any(JsonObject.class), anyInt())).thenReturn(announced);

            processor.processPeerBlock(new JsonObject(), mock(Peer.class));
        }

        // e.g. the honest block while a fake child of the tip sits in the cache
        verify(clockDriftMonitor).onBlockReceived(12L);
        verify(downloadCache, never()).addBlock(announced);
    }

    @Test
    void processPeerBlock_GivenNoLastBlockInCache_IgnoresBlockWithoutThrowing() throws Exception {
        // Arrange
        BlockchainProcessorImpl processor = createProcessor();
        when(downloadCache.getLastBlock()).thenReturn(null);
        Block announced = block(12L, TIP_HEIGHT, 4321);

        try (MockedStatic<Block> blockMock = mockStatic(Block.class)) {
            blockMock.when(() -> Block.parseBlock(any(JsonObject.class), anyInt())).thenReturn(announced);

            // Act + Assert: an exception here makes ProcessBlock blacklist the sending peer
            assertDoesNotThrow(() -> processor.processPeerBlock(new JsonObject(), mock(Peer.class)));
        }

        verify(downloadCache, never()).addBlock(announced);
    }

    @Test
    void testIsScanning_GivenNoRollback_ReturnsFalse() {
        BlockchainProcessorImpl processor = createProcessor();

        assertFalse(processor.isScanning());
    }

    @Test
    void testPopOffTo_GivenRollback_IsScanningWhileRollingBackAndFalseAfterwards() {
        BlockchainProcessorImpl processor = createProcessorForRollback();
        List<Boolean> scanningDuringRollback = new ArrayList<>();
        processor.addListener(b -> scanningDuringRollback.add(processor.isScanning()),
                BlockchainProcessor.Event.BLOCK_AUTO_POPPED);

        processor.popOffTo(TIP_HEIGHT);

        assertTrue(scanningDuringRollback.get(0));
        assertFalse(processor.isScanning());
    }

    @Test
    void testPopOffTo_GivenRollbackFails_ResetsIsScanning() {
        BlockchainProcessorImpl processor = createProcessorForRollback();
        doThrow(new IllegalStateException("db down")).when(stores).beginTransaction();

        assertThrows(IllegalStateException.class, () -> processor.popOffTo(TIP_HEIGHT));

        assertFalse(processor.isScanning());
    }

    private static Set<Thread> fetcherThreads() {
        Set<Thread> threads = new HashSet<>();
        for (Thread thread : Thread.getAllStackTraces().keySet()) {
            if (thread.getName().startsWith("ParallelBlockFetcher-") && thread.isAlive()) {
                threads.add(thread);
            }
        }
        return threads;
    }

    private BlockchainProcessorImpl createProcessor() {
        BlockchainProcessorImpl processor = new BlockchainProcessorImpl(threadPool, blockService,
                transactionProcessor, blockchain, propertyService, mock(SubscriptionService.class), timeService(),
                mock(DerivedTableManager.class), blockDb, transactionDb, mock(EconomicClustering.class),
                blockchainStore, stores, mock(EscrowService.class), transactionService, downloadCache,
                mock(Generator.class), mock(StatisticsManagerImpl.class), mock(DBCacheManagerImpl.class),
                accountService, mock(IndirectIncomingService.class), mock(AliasService.class), clockDriftMonitor);
        // ignore what happened while loading the chain on construction
        clearInvocations(blockchain, blockDb, stores, downloadCache, transactionProcessor);
        return processor;
    }

    private BlockchainProcessorImpl createProcessorForRollback() {
        when(propertyService.getBoolean(Props.DB_SKIP_CHECK)).thenReturn(true);
        when(blockchain.getHeight()).thenReturn(TIP_HEIGHT);
        when(blockchain.getBlockAtHeight(TIP_HEIGHT)).thenReturn(tip);
        when(blockchain.hasBlock(tip.getId())).thenReturn(true);
        when(blockDb.findLastBlock()).thenReturn(tip);
        return createProcessor();
    }

    private Runnable createImporter() {
        createProcessor();
        ArgumentCaptor<Runnable> importer = ArgumentCaptor.forClass(Runnable.class);
        verify(threadPool).scheduleThread(eq("ImportBlocks"), importer.capture(), anyInt(), any());
        return importer.getValue();
    }

    private static Peer peerOf(Block block) {
        Peer peer = mock(Peer.class);
        when(block.getPeer()).thenReturn(peer);
        return peer;
    }

    private static void assertBlacklistedFor(Peer peer, Class<? extends Exception> expected) {
        ArgumentCaptor<Exception> cause = ArgumentCaptor.forClass(Exception.class);
        verify(peer, atLeastOnce()).blacklist(cause.capture(), any());
        cause.getAllValues().forEach(e -> assertEquals(expected, e.getClass()));
    }

    private void configureBackoff(int baseDelayMs, int maxDelayMs, int popOffThreshold) {
        when(propertyService.getInt(Props.BLOCK_PROCESS_THREAD_DELAY)).thenReturn(baseDelayMs);
        when(propertyService.getInt(Props.PERSISTENCE_FAILURE_MAX_RETRY_DELAY)).thenReturn(maxDelayMs);
        when(propertyService.getInt(Props.PERSISTENCE_FAILURE_POP_OFF_THRESHOLD)).thenReturn(popOffThreshold);
    }

    private static TimeService timeService() {
        TimeService timeService = mock(TimeService.class);
        when(timeService.getEpochTime()).thenReturn(EPOCH_TIME);
        return timeService;
    }

    private static Block block(long id, int height, int timestamp) {
        Block block = mock(Block.class);
        when(block.getId()).thenReturn(id);
        when(block.getStringId()).thenReturn(Long.toUnsignedString(id));
        when(block.getHeight()).thenReturn(height);
        when(block.getTimestamp()).thenReturn(timestamp);
        return block;
    }

    private static Block childOf(Block parent, long id, List<Transaction> transactions) {
        // read the parent first: calling a mock while stubbing another one breaks Mockito
        int height = parent.getHeight() + 1;
        int timestamp = parent.getTimestamp() + 1;
        long previousBlockId = parent.getId();
        byte[] previousBlockHash = Crypto.sha256().digest(parent.getBytes());
        byte[] payloadHash = payloadHash(transactions);

        Block child = block(id, height, timestamp);
        when(child.getPreviousBlockId()).thenReturn(previousBlockId);
        when(child.getPreviousBlockHash()).thenReturn(previousBlockHash);
        when(child.getVersion()).thenReturn(3);
        when(child.isVerified()).thenReturn(true);
        when(child.getTransactions()).thenReturn(transactions);
        when(child.getPayloadHash()).thenReturn(payloadHash);
        return child;
    }

    private static Transaction transaction(long id) {
        Transaction transaction = mock(Transaction.class);
        TransactionType type = mock(TransactionType.class);
        when(transaction.getId()).thenReturn(id);
        when(transaction.getStringId()).thenReturn(Long.toUnsignedString(id));
        when(transaction.getExpiration()).thenReturn(Integer.MAX_VALUE);
        when(transaction.getDuplicationKey()).thenReturn(TransactionDuplicationKey.IS_NEVER_DUPLICATE);
        when(transaction.getType()).thenReturn(type);
        when(transaction.getBytes()).thenReturn(new byte[] {(byte) id});
        return transaction;
    }

    private static byte[] payloadHash(List<Transaction> transactions) {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        transactions.forEach(transaction -> bytes.writeBytes(transaction.getBytes()));
        return Crypto.sha256().digest(bytes.toByteArray());
    }

    @Test
    void tryUseOcl_GivenOclUnavailable_ReturnsFalseAndKeepsPermits() {
        // Arrange
        Semaphore gpuUsage = new Semaphore(2);

        // Act
        boolean useOcl = BlockchainProcessorImpl.tryUseOcl(5000, true, 1000, gpuUsage, () -> 0L);

        // Assert
        assertFalse(useOcl);
        assertEquals(2, gpuUsage.availablePermits());
    }

    @Test
    void tryUseOcl_GivenOclAvailableAndQueueFull_ReturnsTrueAndHoldsPermit() {
        // Arrange
        Semaphore gpuUsage = new Semaphore(2);

        // Act
        boolean useOcl = BlockchainProcessorImpl.tryUseOcl(5000, true, 1000, gpuUsage, () -> 4096L);

        // Assert
        assertTrue(useOcl);
        assertEquals(1, gpuUsage.availablePermits());
    }

    @Test
    void tryUseOcl_GivenQueueBelowThreshold_ReturnsFalse() {
        // Arrange
        Semaphore gpuUsage = new Semaphore(2);

        // Act
        boolean useOcl = BlockchainProcessorImpl.tryUseOcl(999, true, 1000, gpuUsage, () -> 4096L);

        // Assert
        assertFalse(useOcl);
        assertEquals(2, gpuUsage.availablePermits());
    }
}
